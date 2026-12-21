package me.cortex.voxy.client.iris;

import io.github.douira.glsl_transformer.ast.node.expression.unary.FunctionCallExpression;
import io.github.douira.glsl_transformer.ast.print.PrintType;
import io.github.douira.glsl_transformer.ast.transform.ASTParser;
import io.github.douira.glsl_transformer.ast.transform.SingleASTTransformer;
import me.cortex.voxy.common.Logger;
import net.irisshaders.iris.pipeline.transform.transformer.DepthTransformer;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Keep the pack's forward depth convention on the compatibility and Vulkan paths. */
public final class PackDepthReads {
    private static final Set<String> DEPTH = Set.of("depthtex", "depthtex0", "depthtex1", "depthtex2",
            "gdepthtex", "vxDepthTexOpaque", "vxDepthTexTrans", "dhDepthTex", "dhDepthTex0", "dhDepthTex1");
    private static final Pattern SAMPLE = Pattern.compile(
            "\\b(texelFetch(?:2D)?(?:Offset)?|texture(?:2D)?(?:Proj)?(?:Lod|Grad)?(?:Offset)?|textureGather(?:Offsets?)?)"
                    + "\\s*\\(\\s*(?:" + String.join("|", DEPTH) + ")\\s*,");
    private static final Pattern COMMENTS = Pattern.compile("//[^\\n]*|/\\*[\\s\\S]*?\\*/");
    private static final Pattern DIRECTIVE = Pattern.compile("(?m)^\\h*#");
    private static final Pattern ALIAS = Pattern.compile(
            "(?m)^\\h*#\\h*define\\h+(\\w+)\\h+(\\w+)\\h*\\R");
    private static final Pattern LEGACY_2D = Pattern.compile("^(texture|texelFetch)2D");

    private PackDepthReads() {}

    public static String adapt(String source) {
        // Iris normally supplies preprocessed patch text. Do not let an AST printer
        // drop remaining directives or change which branch the driver compiles.
        if (DEPTH.stream().noneMatch(source::contains)) return source;
        String code = COMMENTS.matcher(source).replaceAll(" ");
        if (DEPTH.stream().noneMatch(code::contains)) return source;
        // An inline patch may still have simple depth aliases. Reattach the
        // definitions only when no earlier use would change their meaning.
        if (DIRECTIVE.matcher(code).find()) {
            var aliases = ALIAS.matcher(code);
            var samplers = new HashSet<>(DEPTH);
            var definitions = new StringBuilder();
            while (aliases.find()) {
                String alias = aliases.group(1);
                if (!samplers.contains(aliases.group(2)) || !samplers.add(alias)
                        || Pattern.compile("\\b" + alias + "\\b").matcher(code).region(0, aliases.start()).find())
                    return directReads(source);
                definitions.append(aliases.group());
            }
            code = aliases.replaceAll("");
            if (DIRECTIVE.matcher(code).find()) return directReads(source);
            return definitions + convert(code, samplers);
        }
        return convert(code, DEPTH);
    }

    private static String convert(String code, Set<String> samplers) {
        var parser = new ASTParser();
        var transform = new SingleASTTransformer<>((unit, root) -> {
            // Iris specializes helpers by sampler argument, including when a single
            // function is called with both a color sampler and a depth sampler.
            var reads = DepthTransformer.textureReads(unit, root, samplers, "vxDepthAlias_");
            root.process(reads, read -> {
                var name = read.getFunctionName();
                if (name.getName().contains("2D")) name.setName(modern(name.getName()));
                // Offsets have to remain compile-time constants at the native call.
                // Convert its result instead of passing offsets through a helper.
                String conversion = helper(name.getName()) + "()";
                var wrapper = (FunctionCallExpression) parser.parseExpression(root, conversion);
                read.replaceBy(wrapper);
                root.indexBuildSession(() -> wrapper.getParameters().add(read));
            });
        });
        transform.setPrintType(PrintType.SIMPLE);
        try {
            return transform.transform(code);
        } catch (RuntimeException | LinkageError unsupported) {
            // Older Iris versions or vendor-specific syntax can still use the
            // original direct texture path. Let the real driver compile the pack.
            Logger.warn("Iris could not specialize Voxy depth reads. Using direct depth sampling.", unsupported);
            return directReads(code);
        }
    }

    private static String modern(String name) {
        return LEGACY_2D.matcher(name).replaceFirst("$1");
    }

    private static String helper(String name) {
        return name.startsWith("textureGather") ? "vxForwardGather" : "vxForwardDepth";
    }

    // Preserve raw directives, comments and nested calls when the source cannot
    // be parsed as one translation unit. Only direct sampler names are safe here.
    private static String directReads(String source) {
        var code = COMMENTS.matcher(source).replaceAll(m -> " ".repeat(m.end() - m.start()));
        var reads = SAMPLE.matcher(code);
        var closes = new ArrayDeque<Integer>();
        var result = new StringBuilder();
        int cursor = 0;
        while (reads.find()) {
            while (!closes.isEmpty() && closes.peek() <= reads.start()) {
                int end = closes.pop();
                result.append(source, cursor, end).append(')');
                cursor = end;
            }
            int close = endOfCall(code, reads.end());
            if (close < 0) continue;
            String name = reads.group(1);
            result.append(source, cursor, reads.start()).append(helper(name)).append('(').append(modern(name));
            cursor = reads.end(1);
            closes.push(close + 1);
        }
        while (!closes.isEmpty()) {
            int end = closes.pop();
            result.append(source, cursor, end).append(')');
            cursor = end;
        }
        return result.append(source, cursor, source.length()).toString();
    }

    public static int endOfCall(String code, int start) {
        int depth = 1;
        for (int i = start; i < code.length(); i++) {
            switch (code.charAt(i)) {
                case '(' -> depth++;
                case ')' -> { if (--depth == 0) return i; }
                case ';', '{', '}' -> { return -1; }
            }
        }
        return -1;
    }
}
