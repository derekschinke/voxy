package me.cortex.voxy.client;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

public class CommandSuggestionsTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("voxy-completion");
        try {
            Files.createDirectories(root.resolve("World One/DIM_The_Nether/region"));
            Files.createDirectory(root.resolve("New_World"));
            Files.createDirectory(root.resolve("save.Realm"));
            check(root, "rea", "save.Realm/");
            Files.writeString(root.resolve("world.txt"), "ignored");
            check(root, "woR", "New_World/", "World One/");
            check(root, "New_World", "New_World/");
            check(root, "\"World One/ne", "World One/DIM_The_Nether/");
            check(root, "'World One/Dim'", "World One/DIM_The_Nether/");
            check(root, "\"World One\\\\DIM_The_Nether\\\\r", "World One/DIM_The_Nether/region/");
            check(root, "missing/");
            check(root, "../");
            check(root, "World One/../../");
            check(root, "world.txt/");
            for (int i = 0; i < 500; i++) check(root, "\"World One/DIM_The_Nether/r", "World One/DIM_The_Nether/region/");
        } finally {
            try (var tree = Files.walk(root)) {
                for (Path p : tree.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }

    private static void check(Path root, String typed, String... expected) throws Exception {
        for (String command : List.of("voxy import world ", "voxy import bobby ")) {
            String input = command + typed;
            var matches = VoxyCommands.fileDirectorySuggester(root, new SuggestionsBuilder(input, command.length())).get();
            var names = new java.util.TreeSet<String>();
            for (var match : matches.getList()) {
                String applied = match.apply(input);
                if (!applied.startsWith(command)) throw new AssertionError(applied);
                StringReader reader = new StringReader(applied.substring(command.length()));
                names.add(reader.readString());
                if (reader.canRead()) throw new AssertionError("Unescaped path " + applied);
            }
            if (!names.equals(java.util.Set.of(expected))) throw new AssertionError(typed + " produced " + names);
        }
    }
}
