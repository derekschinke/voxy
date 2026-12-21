import java.lang.classfile.AccessFlags;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.reflect.AccessFlag;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarFile;

import static java.lang.reflect.AccessFlag.*;

/**
 * Check public/protected Voxy class and member descriptors without initializing GL,
 * Fabric or Minecraft. Output is a TSV of exceptions. Generic contracts, constant
 * inlining and the availability of external dependencies need separate checks.
 */
public final class CheckClientAbi {
    record Symbol(String name, String descriptor) implements Comparable<Symbol> {
        public int compareTo(Symbol other) {
            int order = name.compareTo(other.name);
            return order == 0 ? descriptor.compareTo(other.descriptor) : order;
        }
    }
    record Type(AccessFlags access, Map<Symbol, AccessFlags> members, String parent, Set<String> interfaces) {
        Type(ClassModel model) {
            this(model.flags(), new TreeMap<>(), model.superclass().map(c -> c.asInternalName()).orElse(null), new TreeSet<>());
            model.interfaces().forEach(i -> interfaces.add(i.asInternalName()));
            model.fields().forEach(f -> members.put(new Symbol(f.fieldName().stringValue(), f.fieldType().stringValue()), f.flags()));
            model.methods().forEach(m -> members.put(new Symbol(m.methodName().stringValue(), m.methodType().stringValue()), m.flags()));
        }
    }

    static Map<String, Type> read(String name) throws Exception {
        var types = new TreeMap<String, Type>();
        try (var jar = new JarFile(Path.of(name).toFile())) {
            for (var file : jar.stream().toList()) {
                if (!file.getName().startsWith("me/cortex/voxy/") || !file.getName().endsWith(".class")) continue;
                try (var input = jar.getInputStream(file)) {
                    var model = ClassFile.of().parse(input.readAllBytes());
                    types.put(model.thisClass().asInternalName(), new Type(model));
                }
            }
        }
        if (types.isEmpty()) throw new IllegalArgumentException("No Voxy classes in " + name);
        return types;
    }

    static AccessFlags find(Map<String, Type> types, String owner, Symbol key) {
        var type = owner == null ? null : types.get(owner);
        if (type == null) return null;
        var match = type.members.get(key);
        if (match != null || key.name.equals("<init>")) return match;
        match = find(types, type.parent, key);
        if (match != null) return match;
        for (var parent : type.interfaces) {
            match = find(types, parent, key);
            if (match != null && !(key.descriptor.startsWith("(") && match.has(STATIC))) return match;
        }
        return null;
    }

    static String difference(AccessFlags old, AccessFlags now) {
        if (now == null) return "missing";
        if (old.has(PUBLIC) && !now.has(PUBLIC) || old.has(PROTECTED) && !now.has(PUBLIC) && !now.has(PROTECTED))
            return "visibility";
        if (old.has(STATIC) != now.has(STATIC)) return "static";
        if (old.has(INTERFACE) != now.has(INTERFACE)) return "interface";
        if (!old.has(FINAL) && now.has(FINAL)) return "final";
        if (!old.has(ABSTRACT) && now.has(ABSTRACT)) return "abstract";
        return null;
    }

    public static void main(String[] args) throws Exception {
        var upstream = read(args[0]);
        var candidate = read(args[1]);
        int types = 0, members = 0, issues = 0;
        System.out.println("owner\tname\tdescriptor\tchange");
        for (var entry : upstream.entrySet()) {
            String owner = entry.getKey();
            Type old = entry.getValue();
            if (!old.access.has(PUBLIC) || old.access.has(SYNTHETIC)) continue;
            Type now = candidate.get(owner);
            types++;
            var change = difference(old.access, now == null ? null : now.access);
            if (change != null) {
                issues++;
                System.out.println(owner + "\t<class>\t-\t" + change);
            }
            for (var member : old.members.entrySet()) {
                var access = member.getValue();
                if (!access.has(PUBLIC) && !access.has(PROTECTED)) continue;
                members++;
                var key = member.getKey();
                change = difference(access, find(candidate, owner, key));
                if (change != null) {
                    issues++;
                    System.out.println(owner + "\t" + key.name + "\t" + key.descriptor + "\t" + change);
                }
            }
        }
        System.err.printf("Inspected %d public types and %d public/protected members, %d exceptions%n", types, members, issues);
    }
}
