package dev.inmo.openidea.cli

import com.google.gson.GsonBuilder
import dev.inmo.openidea.analysis.KoinAnalyzer
import dev.inmo.openidea.analysis.SemanticEnvironment
import dev.inmo.openidea.analysis.StandaloneCallGraphAnalyzer
import org.jetbrains.kotlin.psi.KtFile
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Path
import kotlin.system.exitProcess

private const val HELP = """Usage: idea-plugins-analyzer koin|calls <project-directory> [options]

Semantic Kotlin/JVM and Java analysis without IntelliJ IDEA.
Options:
  --model <path>           Project-relative model (default: .openidea/analysis.json).
  --classpath-entry <path> Additional dependency JAR or classes directory; repeatable.
  --jdk-home <path>        Project JDK for resolving Java platform types.
  --include-tests          Include test modules from the project model.
  --file <path>            Calls: selected project-relative Kotlin or Java file.
  --line <number>          Calls: one-based caret line.
  --column <number>        Calls: one-based UTF-16 caret column.
  --depth <1..5>           Calls: incoming/outgoing depth (default: 1).
  --format json            Output JSON (the only supported format).
  --source-hashes          Include hashes of consumed source texts for editor integration.
  -h, --help               Show this help.

For Gradle projects, export source sets and dependency classpaths using the bundled
tools/export-model.gradle init script. The analyzer never executes the project build.
"""

fun main(args: Array<String>) {
    val stdout = System.out
    // Compiler/platform logging must not corrupt the JSON protocol.
    System.setOut(System.err)
    val status = try { runCli(args, stdout, System.err) } finally { SemanticEnvironment.shutdown() }
    if (status != 0) exitProcess(status)
}

internal fun runCli(args: Array<String>, stdout: PrintStream, stderr: PrintStream): Int {
    if (args.any { it == "--help" || it == "-h" }) {
        stdout.print(HELP)
        return 0
    }
    return try {
        val options = Options.parse(args)
        val workspace = Workspace.load(options.project, options.model, options.includeTests, options.classpath, options.jdk)
        SemanticEnvironment(workspace.root, workspace.modules).use { environment ->
            val json = environment.readAction {
                val result: Any = when (options.mode) {
                    "koin" -> KoinAnalyzer().analyze(environment.files.filterIsInstance<KtFile>(), workspace.root)
                    else -> StandaloneCallGraphAnalyzer().analyze(environment, options.file!!, options.line, options.column, options.depth)
                }
                val gson = GsonBuilder().serializeNulls().disableHtmlEscaping().create()
                gson.toJsonTree(result).asJsonObject.apply {
                    if (options.hashes) {
                        val hashes = workspace.configurationHashes.toMutableMap()
                        environment.files.forEach { file ->
                            val path = Path.of(file.virtualFile.path).toAbsolutePath().normalize()
                            require(path.startsWith(workspace.root)) { "Analyzed source is outside the project: $path" }
                            hashes[workspace.root.relativize(path).toString().replace('\\', '/')] = sourceHash(file.text)
                        }
                        add("sourceHashes", gson.toJsonTree(hashes.toSortedMap()))
                    }
                }.toString()
            }
            stdout.println(json)
            if (stdout.checkError()) throw IOException("Cannot write JSON to stdout.")
        }
        0
    } catch (error: IllegalArgumentException) {
        stderr.println("idea-plugins-analyzer: ${error.message}")
        2
    } catch (error: Exception) {
        stderr.println("idea-plugins-analyzer: ${error.message ?: error.javaClass.simpleName}")
        1
    }
}

private data class Options(
    val mode: String,
    val project: Path,
    val model: String?,
    val classpath: List<Path>,
    val jdk: Path?,
    val includeTests: Boolean,
    val file: String?,
    val line: Int,
    val column: Int,
    val depth: Int,
    val hashes: Boolean,
) {
    companion object {
        fun parse(args: Array<String>): Options {
            require(args.isNotEmpty() && args[0] in setOf("koin", "calls")) { "Expected koin or calls. Run --help for usage." }
            val mode = args[0]
            var project: String? = null
            var model: String? = null
            var jdk: String? = null
            var file: String? = null
            var line = 1
            var column = 1
            var depth = 1
            var tests = false
            var hashes = false
            var positionalOnly = false
            val classpath = mutableListOf<Path>()
            val seen = mutableSetOf<String>()
            var index = 1
            while (index < args.size) {
                val arg = args[index++]
                fun value(): String {
                    require(index < args.size && !args[index].startsWith("--")) { "Missing value for $arg." }
                    if (arg != "--classpath-entry") require(seen.add(arg)) { "$arg can only be specified once." }
                    return args[index++]
                }
                fun number(): Int = value().toIntOrNull() ?: throw IllegalArgumentException("$arg requires an integer.")
                when {
                    arg == "--" && !positionalOnly -> positionalOnly = true
                    positionalOnly || !arg.startsWith("-") -> {
                        require(project == null) { "Only one project directory can be analyzed." }
                        project = arg
                    }
                    arg == "--model" -> model = value()
                    arg == "--jdk-home" -> jdk = value()
                    arg == "--classpath-entry" -> classpath.add(Path.of(value()).toAbsolutePath().normalize())
                    arg == "--file" -> file = value()
                    arg == "--line" -> line = number()
                    arg == "--column" -> column = number()
                    arg == "--depth" -> depth = number()
                    arg == "--format" -> require(value() == "json") { "Only JSON output is supported." }
                    arg == "--include-tests" -> tests = true
                    arg == "--source-hashes" -> hashes = true
                    else -> throw IllegalArgumentException("Unknown option: $arg")
                }
            }
            require(!project.isNullOrBlank()) { "A project directory is required." }
            require(line > 0 && column > 0 && depth in 1..5) { "Line and column must be positive; depth must be 1..5." }
            require(mode != "calls" || !file.isNullOrBlank()) { "Calls analysis needs --file and a caret position." }
            require(mode != "koin" || file == null && seen.none { it in setOf("--line", "--column", "--depth") }) { "Caret and depth options apply only to calls analysis." }
            return Options(mode, Path.of(project).toAbsolutePath().normalize(), model, classpath, jdk?.let(Path::of), tests, file, line, column, depth, hashes)
        }
    }
}
