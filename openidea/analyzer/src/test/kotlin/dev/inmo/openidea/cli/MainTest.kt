package dev.inmo.openidea.cli

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

class MainTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun cliProducesSemanticCrossLanguageCallsAndHashesConsumedTexts() {
        val root = temporary.newFolder("project with spaces").toPath()
        val kotlin = "package sample\r\nfun entry() { Api.target() }\r\n"
        val java = "package sample; public class Api { public static void target() {} }\n"
        Files.writeString(root.resolve("Main.kt"), kotlin)
        Files.writeString(root.resolve("Api.java"), java)
        val result = run("calls", root.toString(), "--file", "Main.kt", "--line", "2", "--column", "5", "--depth", "2", "--source-hashes")
        assertEquals(result.error, 0, result.status)
        val graph = JsonParser.parseString(result.output).asJsonObject
        val nodes = graph.getAsJsonArray("nodes").map { it.asJsonObject }
        assertEquals(2, nodes.size)
        assertTrue(nodes.any { it["location"].asJsonObject["path"].asString == "Api.java" })
        assertEquals(1, graph.getAsJsonArray("edges").size())
        val hashes = graph.getAsJsonObject("sourceHashes")
        assertEquals(sourceHash(kotlin), hashes["Main.kt"].asString)
        assertEquals(sourceHash(java), hashes["Api.java"].asString)
        assertEquals(setOf("Api.java", "Main.kt"), hashes.keySet())
    }

    @Test fun koinModeWithoutDependencyContractsDoesNotInventMatches() {
        val root = temporary.newFolder().toPath()
        Files.writeString(root.resolve("Main.kt"), "fun single(block: () -> String) = block(); val x = single { \"value\" }")
        val result = run("koin", "--source-hashes", "--", root.toString())
        assertEquals(result.error, 0, result.status)
        val graph = JsonParser.parseString(result.output).asJsonObject
        assertEquals(0, graph.getAsJsonArray("sites").size())
        assertTrue(graph.getAsJsonObject("sourceHashes").has("Main.kt"))
    }

    @Test fun bomSourcesKeepEditorHashesAndFirstLineUtf16Coordinates() {
        val root = temporary.newFolder().toPath()
        val kotlin = "val marker = \"😀\"; fun entry() { Api.target() }\r\n"
        val java = "/*😀*/ public class Api { public static void target() {} }\r\n"
        Files.writeString(root.resolve("Main.kt"), "\uFEFF$kotlin")
        Files.writeString(root.resolve("Api.java"), "\uFEFF$java")
        val result = run("calls", root.toString(), "--file", "Main.kt", "--line", "1",
            "--column", (kotlin.indexOf("entry") + 1).toString(), "--source-hashes")
        assertEquals(result.error, 0, result.status)
        val graph = JsonParser.parseString(result.output).asJsonObject
        val hashes = graph.getAsJsonObject("sourceHashes")
        assertEquals(sourceHash(kotlin), hashes["Main.kt"].asString)
        assertEquals(sourceHash(java), hashes["Api.java"].asString)
        val nodes = graph.getAsJsonArray("nodes").map { it.asJsonObject }
        val entry = nodes.single { it["id"].asString == graph["rootId"].asString }["location"].asJsonObject
        assertEquals(kotlin.indexOf("fun"), entry["offset"].asInt)
        assertEquals(1, entry["line"].asInt)
        assertEquals(kotlin.indexOf("fun") + 1, entry["column"].asInt)
        val target = nodes.single { it["location"].asJsonObject["path"].asString == "Api.java" }["location"].asJsonObject
        assertEquals(java.indexOf("public static"), target["offset"].asInt)
        assertEquals(1, target["line"].asInt)
        assertEquals(java.indexOf("public static") + 1, target["column"].asInt)
    }

    @Test fun outputWithoutHashFlagKeepsThePublicAnalyzerShape() {
        val root = temporary.newFolder().toPath()
        Files.writeString(root.resolve("Main.kt"), "fun main() {}")
        val result = run("koin", root.toString())
        assertEquals(result.error, 0, result.status)
        val graph = JsonParser.parseString(result.output).asJsonObject
        assertEquals(setOf("sites", "diagnostics"), graph.keySet())
    }

    @Test fun invalidOptionsAndMissingModelsFailBeforeWritingJson() {
        val root = temporary.newFolder().toPath()
        for (args in listOf(
            arrayOf("unknown", root.toString()),
            arrayOf("calls", root.toString()),
            arrayOf("calls", root.toString(), "--file", "Main.kt", "--depth", "6"),
            arrayOf("calls", root.toString(), "--file", "Main.kt", "--line", "0"),
            arrayOf("calls", root.toString(), "--file", "Main.kt", "--depth", "1", "--depth", "2"),
            arrayOf("koin", root.toString(), "--line", "1"),
            arrayOf("koin", root.toString(), "--model", "missing.json"),
            arrayOf("koin", root.toString(), "--format", "mermaid"),
        )) {
            val result = run(*args)
            assertEquals(result.error, 2, result.status)
            assertEquals("", result.output)
            assertTrue(result.error, result.error.startsWith("idea-plugins-analyzer:"))
        }
    }

    @Test fun helpWorksWithoutAProjectOrJavaAnalysis() {
        val result = run("--help")
        assertEquals(0, result.status)
        assertTrue(result.output.contains("koin|calls"))
        assertEquals("", result.error)
    }

    @Test fun sourceHashesNormalizeOneLeadingBomAndLineEndings() {
        assertEquals(sourceHash("a\nb\nc"), sourceHash("a\r\nb\rc"))
        assertEquals(sourceHash("a\nb\nc"), sourceHash("\uFEFFa\r\nb\rc"))
        assertNotEquals(sourceHash("ab"), sourceHash("a\uFEFFb"))
        assertNotEquals(sourceHash("a"), sourceHash("\uFEFF\uFEFFa"))
        assertNotEquals(sourceHash("a\nb"), sourceHash("a\nb\n"))
    }

    private data class Result(val status: Int, val output: String, val error: String)
    private fun run(vararg args: String): Result {
        val output = ByteArrayOutputStream()
        val error = ByteArrayOutputStream()
        val status = PrintStream(output, true, Charsets.UTF_8).use { stdout ->
            PrintStream(error, true, Charsets.UTF_8).use { stderr -> runCli(arrayOf(*args), stdout, stderr) }
        }
        return Result(status, output.toString(Charsets.UTF_8), error.toString(Charsets.UTF_8))
    }
}
