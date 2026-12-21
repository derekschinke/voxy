package me.cortex.voxy.client.core.rendering.util;

import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;

/** Shared GLSL printf encoding and readback. No GL context or GPU allocation required. */
public final class ShaderPrintf {
    private final HashMap<String, Integer> printfStringMap = new HashMap<>();
    private final HashMap<Integer, String> idToPrintfStringMap = new HashMap<>();
    private final int bindingIndex;
    private final Consumer<String> callback;
    private final Runnable preRun;

    /** With a negative binding the shader supplies voxyPrintOutput in its existing storage buffer. */
    public ShaderPrintf(int bindingIndex, Consumer<String> callback, Runnable preRun) {
        this.bindingIndex = bindingIndex;
        this.callback = callback;
        this.preRun = preRun;
    }

    private static int findNextCall(String src, int after) {
        while (true) {
            int idx = src.indexOf("printf", after);
            if (idx == -1) {
                return -1;
            }

            boolean lineComment = false;
            boolean multiLineComment = false;
            //Check for comments
            for (int i = 0; i < idx; i++) {
                if (src.charAt(i) == '/' && src.charAt(i + 1) == '/') {
                    lineComment = true;
                }
                if (src.charAt(i) == '\n') {
                    lineComment = false;
                }
                if ((!lineComment) && src.charAt(i) == '/' && src.charAt(i + 1) == '*') {
                    multiLineComment = true;
                }
                if ((!lineComment) && src.charAt(i) == '*' && src.charAt(i + 1) == '/') {
                    multiLineComment = false;
                }
            }
            if (lineComment || multiLineComment) {
                after = idx+1;
                continue;
            }
            return idx;
        }
    }

    private static void parsePrintfTypes(String fmtStr, List<Character> types) {
        for (int i = 0; i < fmtStr.length()-1; i++) {
            if (fmtStr.charAt(i) == '%') {
                char type = fmtStr.charAt(++i);
                if (type != '%') types.add(type);
            }
        }
    }

    public String transformInject(String src) {
        String original = src;
        //Quick exit
        if (!src.contains("printf")) {
            return src;
        }

        int pos = 0;
        StringBuilder result = new StringBuilder();
        List<String> argVals = new ArrayList<>();
        List<Character> types = new ArrayList<>();

        if (bindingIndex >= 0) {
            int bufferInjection = Math.max(src.lastIndexOf("#version"), src.lastIndexOf("#extension"));
            bufferInjection = src.indexOf("\n", bufferInjection);

            result.append(src, 0, bufferInjection+1);

            result.append(String.format("""
                    layout(binding = %s, std430) restrict buffer PrintfOutputStream {
                        uint index;
                        uint stream[];
                    } voxyPrintOutput;
                    """, this.bindingIndex));

            src = src.substring(bufferInjection+1);
        }
        boolean usedPrintf = false;
        while (true) {
            int nextCall = findNextCall(src, pos);
            if (nextCall == -1) {
                result.append(src, pos, src.length());
                break;
            }
            result.append(src, pos, nextCall);


            //Parse the printf() call
            String sub = src.substring(nextCall);
            sub = sub.substring(sub.indexOf('"')+1);
            sub = sub.substring(0, sub.indexOf(';'));
            String fmtStr = sub.substring(0, sub.indexOf('"'));
            String args = sub.substring(sub.indexOf('"'));

            //Parse the commas in the args
            int prev = 0;
            int brace = 0;
            argVals.clear();
            for (int i = 0; i < args.length(); i++) {
                if (args.charAt(i) == '(' || args.charAt(i) == '[') brace++;
                if (args.charAt(i) == ')' || args.charAt(i) == ']') brace--;
                if ((args.charAt(i) == ',' && brace==0) || brace==-1) {
                    if (prev == 0) {
                        prev = i;
                        continue;
                    }
                    String arg = args.substring(prev+1, i);
                    prev = i;
                    argVals.add(arg);

                    if (brace==-1) {
                        break;
                    }
                }
            }

            //Parse the format string
            types.clear();
            parsePrintfTypes(fmtStr, types);

            if (types.size() != argVals.size()) {
                throw new IllegalStateException("Shader printf format does not match argument count");
            }

            //Inject the printf code
            StringBuilder subCode = new StringBuilder();
            subCode.append(String.format("{" +
                            "uint printfWriteIndex = atomicAdd(voxyPrintOutput.index,%su);" +
                            "if (printfWriteIndex < uint(voxyPrintOutput.stream.length()) && printfWriteIndex + %su <= uint(voxyPrintOutput.stream.length())) {" +
                            "voxyPrintOutput.stream[printfWriteIndex]=%s;", types.size()+1, types.size()+1,
                    this.printfStringMap.computeIfAbsent(fmtStr, a->{int id = this.printfStringMap.size();
                        this.idToPrintfStringMap.put(id, a);
                        return id;})));

            for (int i = 0; i < types.size(); i++) {
                subCode.append("voxyPrintOutput.stream[printfWriteIndex+").append(i+1).append("]=");
                if (types.get(i) == 'd') {
                    subCode.append("uint(").append(argVals.get(i)).append(")");
                } else if (types.get(i) == 'f') {
                    subCode.append("floatBitsToUint(").append(argVals.get(i)).append(")");
                } else {
                    throw new IllegalStateException("Unknown type " + types.get(i));
                }
                subCode.append(";");
            }
            subCode.append("}}");
            result.append(subCode);
            usedPrintf = true;
            pos = src.indexOf(';', nextCall)+1;
        }
        if (!usedPrintf) {
            return original;
        }
        return result.toString();
    }

    public void processResult(long ptr, long size) {
        if (size < 4) throw new IllegalArgumentException("Truncated shader printf header");
        int total = MemoryUtil.memGetInt(ptr); ptr += 4;
        // Reservations beyond capacity make the final record incomplete. Drop
        // this batch without touching the unwritten tail or reading past it.
        if (Integer.toUnsignedLong(total) > (size - 4) / 4) {
            callback.accept("Shader printf overflow, batch dropped");
            return;
        }
        if (total == 0) {
            return;
        }
        if (this.preRun != null) {
            this.preRun.run();
        }

        int cnt = 0;
        List<Character> types = new ArrayList<>();
        while (cnt < total) {
            int id = MemoryUtil.memGetInt(ptr);
            ptr += 4;
            cnt++;
            String fmt = this.idToPrintfStringMap.get(id);
            if (fmt == null) {
                throw new IllegalStateException("Unknown id: "+ id);
            }
            types.clear();
            parsePrintfTypes(fmt, types);
            if (types.size() > total - cnt) throw new IllegalArgumentException("Truncated shader printf record");
            Object[] args = new Object[types.size()];
            for (int i = 0; i < types.size(); i++) {
                if (types.get(i) == 'd') {
                    args[i] = MemoryUtil.memGetInt(ptr);
                    ptr += 4;
                    cnt++;
                }
                if (types.get(i) == 'f') {
                    args[i] = Float.intBitsToFloat(MemoryUtil.memGetInt(ptr));
                    ptr += 4;
                    cnt++;
                }
            }
            this.callback.accept(String.format(java.util.Locale.ROOT, fmt, args));
        }
    }
}
