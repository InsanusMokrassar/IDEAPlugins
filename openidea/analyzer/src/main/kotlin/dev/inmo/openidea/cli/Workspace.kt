package dev.inmo.openidea.cli

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.inmo.openidea.analysis.SemanticEnvironment
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat

/** Explicit source-set boundaries and ordered classpaths; no search of unrelated build caches. */
internal data class Workspace(
    val root: Path,
    val modules: List<SemanticEnvironment.Module>,
    val configurationHashes: Map<String, String>,
) {
    companion object {
        fun load(
            directory: Path,
            modelName: String?,
            includeTests: Boolean,
            extraClasspath: List<Path> = emptyList(),
            projectJdk: Path? = null,
        ): Workspace {
            require(Files.isDirectory(directory)) { "Project directory does not exist: $directory" }
            val root = directory.toRealPath()
            val relativeModel = Path.of(modelName ?: ".openidea/analysis.json")
            require(relativeModel.toString().isNotBlank() && !relativeModel.isAbsolute) {
                "The analysis model must be project-relative."
            }
            val model = inside(root, relativeModel.toString(), "Analysis model")
            val selectedJdk = projectJdk?.toAbsolutePath()?.normalize()
            if (!Files.exists(model)) {
                require(modelName == null) { "Analysis model does not exist: $model" }
                val buildFiles = listOf("settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts", "pom.xml")
                require(buildFiles.none { Files.exists(root.resolve(it)) }) {
                    "The project's dependency model is missing. Export .openidea/analysis.json with the bundled export-model.gradle script, then Refresh."
                }
                return Workspace(root, listOf(SemanticEnvironment.Module("sources", plainSources(root, includeTests),
                    validateClasspath(extraClasspath), emptyList(), false, selectedJdk)), emptyMap())
            }
            require(Files.isRegularFile(model)) { "Analysis model is not a file: $model" }
            val text = Files.readString(model)
            val json = try {
                JsonParser.parseString(text).objectValue("Analysis model")
            } catch (error: RuntimeException) {
                throw IllegalArgumentException("Invalid analysis model JSON: ${error.message}", error)
            }
            val version = json.get("formatVersion")
            require(version?.isJsonPrimitive == true && version.asJsonPrimitive.isNumber && version.asString == "1") {
                "Unsupported analysis model format; export the project model again."
            }
            val raw = json.get("modules")
            require(raw?.isJsonArray == true) { "Analysis model must contain a modules array." }
            val names = mutableSetOf<String>()
            val models = raw.asJsonArray.map { element ->
                val item = element.objectValue("Analysis module")
                val name = item.get("name").stringValue("Module name")
                require(names.add(name)) { "Duplicate analysis module: $name" }
                val test = item.get("test")?.let { value ->
                    require(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) { "Module $name test must be a boolean." }
                    value.asBoolean
                } ?: false
                ModuleModel(name, item.strings("sourceRoots", required = true), item.strings("classpath"),
                    item.strings("dependencies").distinct(), test,
                    item.get("jdkHome")?.takeUnless(JsonElement::isJsonNull)?.stringValue("Module $name jdkHome"))
            }
            models.forEach { module -> module.dependencies.forEach { dependency ->
                require(dependency in names) { "Module ${module.name} refers to unknown dependency $dependency." }
            } }
            val selected = models.filter { includeTests || !it.test }
            val selectedNames = selected.map { it.name }.toSet()
            require(selected.isNotEmpty()) { "The analysis model has no selected source modules." }
            selected.forEach { module ->
                require(module.dependencies.all { it in selectedNames }) {
                    "A production module depends on an excluded test module: ${module.name}"
                }
            }
            checkCycles(selected)
            val hashes = buildInputHashes(root, json)
            val modules = selected.map { module ->
                val roots = module.roots.map { inside(root, it, "Source root") }.distinct()
                val libraries = module.classpath.map { root.resolve(it).normalize() } + extraClasspath
                val jdk = selectedJdk ?: module.jdk?.let { root.resolve(it).normalize() }
                SemanticEnvironment.Module(module.name, roots, validateClasspath(libraries), module.dependencies, module.test, jdk)
            }
            return Workspace(root, modules, hashes + (root.relativize(model).toString().replace('\\', '/') to sourceHash(text)))
        }

        private data class ModuleModel(val name: String, val roots: List<String>, val classpath: List<String>,
            val dependencies: List<String>, val test: Boolean, val jdk: String?)

        private fun JsonElement?.objectValue(label: String): JsonObject {
            require(this?.isJsonObject == true) { "$label must be an object." }
            return asJsonObject
        }

        private fun JsonElement?.stringValue(label: String): String {
            require(this?.isJsonPrimitive == true && asJsonPrimitive.isString && asString.isNotBlank() && '\u0000' !in asString) {
                "$label must be a nonempty string."
            }
            return asString
        }

        private fun JsonObject.strings(name: String, required: Boolean = false): List<String> {
            val value = get(name)
            if (value == null && !required) return emptyList()
            require(value?.isJsonArray == true) { "Module $name must be an array of strings." }
            return value.asJsonArray.map { it.stringValue("Module $name entry") }
        }

        private fun inside(root: Path, value: String, label: String): Path {
            val candidate = root.resolve(value).normalize()
            require(candidate.startsWith(root)) { "$label escapes the project: $value" }
            var existing = candidate
            while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.parent
            require(existing.toRealPath().startsWith(root)) { "$label follows a link outside the project: $value" }
            return candidate
        }

        private fun validateClasspath(paths: List<Path>): List<Path> = paths.map { candidate ->
            val path = candidate.toAbsolutePath().normalize()
            require(Files.exists(path)) { "Classpath entry is missing: $path. Export model again." }
            require(Files.isDirectory(path) || Files.isRegularFile(path) && path.fileName.toString().endsWith(".jar", true)) {
                "Classpath entries must be JARs or class directories: $path"
            }
            path.toRealPath()
        }.distinct()

        private fun buildInputHashes(root: Path, model: JsonObject): Map<String, String> {
            val inputs = model.get("buildInputs") ?: return emptyMap()
            val hashes = linkedMapOf<String, String>()
            for ((name, value) in inputs.objectValue("buildInputs").entrySet()) {
                require(name.isNotBlank() && !Path.of(name).isAbsolute() && '\\' !in name && ':' !in name
                    && name.split('/').none { it in listOf("", ".", "..") }) { "Build input must be a project-relative file: $name" }
                val expected = value.stringValue("Build input hash")
                require(expected.matches(Regex("[0-9a-f]{64}"))) { "Invalid build input SHA-256: $name" }
                val input = inside(root, name, "Build input")
                require(Files.isRegularFile(input)) { "Build input is missing: $name. Export model again." }
                val actual = sourceHash(Files.readString(input))
                require(actual == expected) { "Build input changed: $name. Export model again." }
                hashes[name] = actual
            }
            return hashes
        }

        private fun checkCycles(modules: List<ModuleModel>) {
            val byName = modules.associateBy { it.name }
            val done = mutableSetOf<String>()
            val active = mutableSetOf<String>()
            fun visit(name: String) {
                if (name in done) return
                require(active.add(name)) { "Cyclic analysis module dependency: $name" }
                byName.getValue(name).dependencies.forEach(::visit)
                active.remove(name)
                done.add(name)
            }
            modules.forEach { visit(it.name) }
        }

        /** An explicit list prevents a plain-directory fallback from absorbing tests or build output. */
        private fun plainSources(root: Path, includeTests: Boolean): List<Path> {
            val files = mutableListOf<Path>()
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val name = dir.fileName.toString()
                    val test = name in setOf("test", "tests", "testFixtures", "testData") || name.endsWith("Test")
                    return if (dir != root && (name.startsWith('.') || name in setOf("build", "target", "out", "node_modules", "tmp", "temp")
                            || !includeTests && test)) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val name = file.fileName.toString()
                    if (!name.startsWith('.') && (name.endsWith(".kt") || name.endsWith(".java")) && Files.isRegularFile(file)) {
                        val real = file.toRealPath()
                        require(real.startsWith(root)) { "Source file follows a link outside the project: $file" }
                        files.add(real)
                    }
                    return FileVisitResult.CONTINUE
                }
            })
            return files.distinct().sorted()
        }
    }
}

internal fun sourceHash(text: String): String = HexFormat.of().formatHex(
    MessageDigest.getInstance("SHA-256").digest(text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').toByteArray(Charsets.UTF_8)),
)
