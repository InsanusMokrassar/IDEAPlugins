package dev.inmo.openidea.cli

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class WorkspaceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val gson = Gson()

    private fun root(): Path = temporary.newFolder().toPath()
    private fun write(root: Path, path: String, text: String = ""): Path = root.resolve(path).also {
        Files.createDirectories(it.parent)
        Files.writeString(it, text)
    }
    private fun module(name: String, roots: List<String> = listOf("src/main"), classpath: List<String> = emptyList(),
        dependencies: List<String> = emptyList(), test: Boolean = false): Map<String, Any> =
        mapOf("name" to name, "sourceRoots" to roots, "classpath" to classpath, "dependencies" to dependencies, "test" to test)
    private fun model(root: Path, modules: List<Map<String, Any>>, inputs: Map<String, String>? = null): String {
        val value = linkedMapOf<String, Any>("formatVersion" to 1, "modules" to modules)
        if (inputs != null) value["buildInputs"] = inputs
        return gson.toJson(value).also { write(root, ".openidea/analysis.json", it) }
    }
    private fun failure(block: () -> Unit): String = assertThrows(IllegalArgumentException::class.java, block).message.orEmpty()

    @Test fun plainDirectoryExcludesTestsHiddenAndBuildTreesUnlessRequested() {
        val root = root()
        listOf("Main.kt", "src/main/java/Main.java", "src/test/kotlin/Test.kt", "src/commonTest/Test.kt", "tests/Test.java",
            "build/generated/Hidden.kt", "tmp/Temp.kt", "temp/Temp.java", ".cache/Hidden.kt", "src/.Hidden.kt", "node_modules/Module.java")
            .forEach { write(root, it) }
        fun paths(tests: Boolean) = Workspace.load(root, null, tests).modules.single().sourceRoots().map {
            root.relativize(it).toString().replace('\\', '/')
        }.toSet()
        assertEquals(setOf("Main.kt", "src/main/java/Main.java"), paths(false))
        assertEquals(setOf("Main.kt", "src/main/java/Main.java", "src/test/kotlin/Test.kt", "src/commonTest/Test.kt", "tests/Test.java"), paths(true))
    }

    @Test fun buildProjectsRequireTheirModelEvenWithAnExtraClasspath() {
        val root = root()
        write(root, "build.gradle.kts")
        val jar = write(root, "library.jar")
        assertTrue(failure { Workspace.load(root, null, false, listOf(jar)) }.contains("dependency model is missing"))
        assertTrue(failure { Workspace.load(root, "absent.json", false) }.contains("does not exist"))
    }

    @Test fun moduleScopesClasspathOrderGeneratedRootsAndTestSelectionArePreserved() {
        val root = root()
        val first = write(root, "libs/first.jar")
        val second = write(root, "libs/second.jar")
        val text = model(root, listOf(module("api"), module("app", listOf("src/main", "build/generated/missing"),
            listOf("libs/second.jar", "libs/first.jar", "libs/second.jar"), listOf("api")),
            module("test", classpath = listOf("not-present.jar"), dependencies = listOf("app"), test = true)))
        val workspace = Workspace.load(root, null, false)
        assertEquals(listOf("api", "app"), workspace.modules.map { it.name() })
        assertEquals(listOf(second, first), workspace.modules[1].classpath())
        assertEquals(listOf("api"), workspace.modules[1].dependencies())
        assertEquals(root.resolve("build/generated/missing"), workspace.modules[1].sourceRoots()[1])
        assertEquals(mapOf(".openidea/analysis.json" to sourceHash(text)), workspace.configurationHashes)
        assertTrue(failure { Workspace.load(root, null, true) }.contains("Classpath entry is missing"))
        write(root, "not-present.jar")
        assertEquals(3, Workspace.load(root, null, true).modules.size)
    }

    @Test fun malformedTypesDuplicatesUnknownDependenciesAndCyclesAreRejected() {
        val root = root()
        for (text in listOf("[]", "{", "{\"formatVersion\":\"1\",\"modules\":[]}",
            "{\"formatVersion\":1,\"modules\":[{\"name\":\"a\",\"sourceRoots\":\"src\"}]}",
            "{\"formatVersion\":1,\"modules\":[{\"name\":\"a\",\"sourceRoots\":[5]}]}",
            "{\"formatVersion\":1,\"modules\":[{\"name\":\"a\",\"sourceRoots\":[],\"test\":\"false\"}]}")) {
            write(root, ".openidea/analysis.json", text)
            failure { Workspace.load(root, null, false) }
        }
        model(root, listOf(module("same"), module("same")))
        assertTrue(failure { Workspace.load(root, null, false) }.contains("Duplicate"))
        model(root, listOf(module("a", dependencies = listOf("missing"))))
        assertTrue(failure { Workspace.load(root, null, false) }.contains("unknown dependency"))
        model(root, listOf(module("a", dependencies = listOf("b")), module("b", dependencies = listOf("a"))))
        assertTrue(failure { Workspace.load(root, null, false) }.contains("Cyclic"))
    }

    @Test fun productionCannotSilentlyUseExcludedTestModules() {
        val root = root()
        model(root, listOf(module("main", dependencies = listOf("tests")), module("tests", test = true)))
        assertTrue(failure { Workspace.load(root, null, false) }.contains("excluded test module"))
        assertEquals(2, Workspace.load(root, null, true).modules.size)
    }

    @Test fun escapingModelRootsAndSymlinkAncestorsAreRejected() {
        val root = root()
        assertTrue(failure { Workspace.load(root, "../analysis.json", false) }.contains("escapes"))
        assertTrue(failure { Workspace.load(root, root.resolve("model.json").toString(), false) }.contains("project-relative"))
        model(root, listOf(module("main", listOf("../outside"))))
        assertTrue(failure { Workspace.load(root, null, false) }.contains("escapes"))
        val outside = temporary.newFolder().toPath()
        Files.createSymbolicLink(root.resolve("linked"), outside)
        model(root, listOf(module("main", listOf("linked/not-created"))))
        assertTrue(failure { Workspace.load(root, null, false) }.contains("link outside"))
    }

    @Test fun buildInputsAreVerifiedAndIncludedInConsumedHashes() {
        val root = root()
        val build = "plugins { java }\n"
        write(root, "build.gradle.kts", "\uFEFF" + build.replace("\n", "\r\n"))
        val text = model(root, listOf(module("main")), mapOf("build.gradle.kts" to sourceHash(build)))
        write(root, ".openidea/analysis.json", "\uFEFF$text")
        val hashes = Workspace.load(root, null, false).configurationHashes
        assertEquals(sourceHash(build), hashes["build.gradle.kts"])
        assertEquals(sourceHash(text), hashes[".openidea/analysis.json"])
        write(root, "build.gradle.kts", "changed dependency")
        assertTrue(failure { Workspace.load(root, null, false) }.contains("Export model again"))
        Files.delete(root.resolve("build.gradle.kts"))
        assertTrue(failure { Workspace.load(root, null, false) }.contains("Build input is missing"))
        model(root, listOf(module("main")), mapOf("../outside" to sourceHash("")))
        assertTrue(failure { Workspace.load(root, null, false) }.contains("project-relative"))
    }
}
