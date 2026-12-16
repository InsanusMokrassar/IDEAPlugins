package dev.inmo.openidea.analysis;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class SemanticEnvironmentTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void onlyConfiguredSourceFilesAreConsumedAndGeneratedRootsCanBeExplicit() throws Exception {
        Path root = temporary.newFolder().toPath();
        for (String name : List.of("src/Main.kt", "src/build/Ignored.kt", "src/.hidden/Ignored.java",
                "src/.hidden.kt", "src/readme.txt", "build/generated/Generated.java", "other/Other.kt")) {
            Path file = root.resolve(name);
            Files.createDirectories(file.getParent());
            Files.writeString(file, name.endsWith(".java") ? "class Generated {}" : "fun example() {}");
        }
        var module = new SemanticEnvironment.Module("main", List.of(root.resolve("src"), root.resolve("build/generated")),
                List.of(), List.of(), false, Path.of(System.getProperty("java.home")));
        try (var environment = new SemanticEnvironment(root, List.of(module))) {
            Set<String> files = environment.getFiles().stream().map(file -> root.relativize(Path.of(file.getVirtualFile().getPath()))
                    .toString().replace('\\', '/')).collect(Collectors.toSet());
            assertEquals(Set.of("src/Main.kt", "build/generated/Generated.java"), files);
        }
    }

    @Test public void sourcesOutsideRootAndUnknownDependenciesAreRejected() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path outside = temporary.newFolder().toPath();
        var escaped = new SemanticEnvironment.Module("main", List.of(outside), List.of(), List.of(), false);
        assertThrows(IllegalArgumentException.class, () -> new SemanticEnvironment(root, List.of(escaped)));
        var missing = new SemanticEnvironment.Module("main", List.of(root), List.of(), List.of("missing"), false);
        assertThrows(IllegalArgumentException.class, () -> new SemanticEnvironment(root, List.of(missing)));
    }

    @Test public void invalidProjectJdkIsRejectedBeforeAnalysis() throws Exception {
        Path root = temporary.newFolder().toPath();
        var module = new SemanticEnvironment.Module("main", List.of(root), List.of(), List.of(), false, root);
        var failure = assertThrows(IllegalArgumentException.class, () -> new SemanticEnvironment(root, List.of(module)));
        assertTrue(failure.getMessage().contains("Invalid project JDK"));
    }

    @Test public void cyclicModuleScopesAreRejected() throws Exception {
        Path root = temporary.newFolder().toPath();
        var first = new SemanticEnvironment.Module("a", List.of(root), List.of(), List.of("b"), false);
        var second = new SemanticEnvironment.Module("b", List.of(root), List.of(), List.of("a"), false);
        var failure = assertThrows(IllegalArgumentException.class, () -> new SemanticEnvironment(root, List.of(first, second)));
        assertTrue(failure.getMessage().contains("Cyclic module dependency"));
    }
}
