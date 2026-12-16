@file:OptIn(org.jetbrains.kotlin.analysis.api.KaExperimentalApi::class, org.jetbrains.kotlin.psi.KtExperimentalApi::class)

package dev.inmo.openidea.analysis

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import dev.inmo.idea.koin.dependency.navigation.*
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.psi.*
import java.nio.file.Path

data class KoinLocation(val path: String, val offset: Int, val line: Int, val column: Int)
data class KoinQualifier(val kind: String, val value: String? = null)
data class KoinDiagnostic(val location: KoinLocation?, val message: String)
data class KoinSite(
    val id: String,
    val kind: String,
    val types: List<String>,
    val displayType: String,
    val qualifier: KoinQualifier,
    val operation: String,
    val label: String,
    val location: KoinLocation,
    val targets: List<String> = emptyList(),
)
data class KoinIndex(val sites: List<KoinSite>, val diagnostics: List<KoinDiagnostic>)

/** Files must belong to the configured semantic environment. The caller holds its read action. */
class KoinAnalyzer {
    fun analyze(files: List<KtFile>, root: Path): KoinIndex {
        val projectRoot = root.toAbsolutePath().normalize()
        val candidates = candidateNames(files)
        val resolver = DiResolver()
        val entries = mutableListOf<Entry>()
        val diagnostics = mutableListOf<KoinDiagnostic>()

        for (file in files) {
            ProgressManager.checkCanceled()
            val filePath = Path.of(file.virtualFile.path).toAbsolutePath().normalize()
            require(filePath.startsWith(projectRoot)) { "Source file is outside the project root: $filePath" }
            val relative = projectRoot.relativize(filePath).joinToString("/")
            val hasDiImports = file.importDirectives.any {
                val name = it.importedFqName?.asString().orEmpty()
                name.startsWith("org.koin.") || name.startsWith("dev.inmo.micro_utils.koin.") || name == "dev.inmo.micro_utils.koin"
            }

            fun add(expression: KtExpression, operation: String) {
                ProgressManager.checkCanceled()
                val anchor = when (expression) {
                    is KtCallExpression -> (expression.calleeExpression as? KtNameReferenceExpression)?.getReferencedNameElement()
                    is KtNameReferenceExpression -> expression.getReferencedNameElement()
                    else -> null
                } ?: return
                val location = location(file, relative, anchor.textOffset)
                val call = resolver.resolve(expression)
                if (call == null) {
                    if (hasDiImports && !resolves(expression)) {
                        diagnostics += KoinDiagnostic(location,
                            "Cannot resolve '$operation'. Check this module's source roots and compile classpath.")
                    }
                    return
                }
                val owner = generateSequence(expression.parent) { it.parent }
                    .filterIsInstance<KtNamedDeclaration>().firstOrNull()?.name
                val label = "$operation · ${call.displayType} — $relative:${location.line}${owner?.let { " ($it)" }.orEmpty()}"
                entries += Entry(call, KoinSite(
                    "$relative:${location.offset}", call.kind.name, call.types.sorted(), call.displayType,
                    qualifier(call.qualifier), operation, label, location,
                ))
            }

            file.accept(object : KtTreeVisitorVoid() {
                override fun visitCallExpression(expression: KtCallExpression) {
                    expression.calleeName()?.takeIf { it in candidates }?.let { add(expression, it) }
                    super.visitCallExpression(expression)
                }

                override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                    if (expression is KtNameReferenceExpression && expression.parent !is KtCallExpression &&
                        !insideImportOrType(expression)) {
                        expression.getReferencedName().takeIf { it in candidates }?.let { add(expression, it) }
                    }
                    super.visitSimpleNameExpression(expression)
                }
            })
        }

        val ordered = entries.distinctBy { it.site.id }.sortedWith(compareBy({ it.site.location.path }, { it.site.location.offset }))
        val definitions = indexByType(ordered.filter { it.call.kind == DiKind.DEFINITION })
        val lookups = indexByType(ordered.filter { it.call.kind == DiKind.LOOKUP })
        val sites = ordered.map { entry ->
            val opposite = if (entry.call.kind == DiKind.DEFINITION) lookups else definitions
            val targets = entry.call.types.flatMap { opposite[it].orEmpty() }
                .filter { entry.call.matches(it.call) }.distinctBy { it.site.id }
                .sortedWith(compareBy({ it.site.location.path }, { it.site.location.offset }))
                .map { it.site.id }
            entry.site.copy(targets = targets)
        }
        return KoinIndex(sites, diagnostics.distinct().sortedWith(compareBy({ it.location?.path }, { it.location?.offset })))
    }

    private data class Entry(val call: DiCall, val site: KoinSite)

    private fun indexByType(entries: List<Entry>): Map<String, List<Entry>> {
        val table = linkedMapOf<String, MutableList<Entry>>()
        for (entry in entries) for (type in entry.call.types) table.getOrPut(type) { mutableListOf() } += entry
        return table
    }

    /** The same syntax-only candidate expansion used by the IDEA index; matching stays semantic. */
    private fun candidateNames(files: List<KtFile>): Set<String> {
        val derived = mutableMapOf<String, MutableSet<String>>()
        fun derive(delegate: String?, name: String?) {
            if (delegate != null && name != null) derived.getOrPut(delegate) { linkedSetOf() } += name
        }
        for (file in files) {
            file.importDirectives.forEach { derive(it.importedFqName?.shortName()?.asString(), it.aliasName) }
            file.accept(object : KtTreeVisitorVoid() {
                override fun visitNamedFunction(function: KtNamedFunction) {
                    derive(function.forwardedCall()?.calleeName(), function.name)
                    super.visitNamedFunction(function)
                }
                override fun visitProperty(property: KtProperty) {
                    derive(property.forwardedCall()?.calleeName(), property.name)
                    super.visitProperty(property)
                }
            })
        }
        val names = DiOperations.names.toMutableSet()
        val pending = ArrayDeque(names)
        while (pending.isNotEmpty()) {
            ProgressManager.checkCanceled()
            derived[pending.removeFirst()].orEmpty().forEach { if (names.add(it)) pending.addLast(it) }
        }
        return names
    }

    private fun resolves(expression: KtExpression): Boolean = analyze(expression) {
        with(contextOf<KaSession>()) {
            when (expression) {
                is KtCallExpression -> expression.resolveCall() != null
                is KtNameReferenceExpression -> expression.resolveCall() != null
                else -> false
            }
        }
    }

    private fun insideImportOrType(expression: PsiElement): Boolean =
        generateSequence(expression.parent) { it.parent }.takeWhile { it !is KtFile }
            .any { it is KtImportDirective || it is KtPackageDirective || it is KtUserType }

    private fun location(file: KtFile, path: String, offset: Int): KoinLocation {
        val document = file.viewProvider.document
        if (document != null) {
            val line = document.getLineNumber(offset)
            return KoinLocation(path, offset, line + 1, offset - document.getLineStartOffset(line) + 1)
        }
        val before = file.text.substring(0, offset)
        return KoinLocation(path, offset, before.count { it == '\n' } + 1, offset - before.lastIndexOf('\n'))
    }

    private fun qualifier(value: DiQualifier): KoinQualifier = when (value) {
        DiQualifier.None -> KoinQualifier("NONE")
        DiQualifier.Any -> KoinQualifier("ANY")
        is DiQualifier.Named -> KoinQualifier("NAMED", value.value)
        is DiQualifier.Random -> KoinQualifier("RANDOM", value.definitionIdentity)
        is DiQualifier.Dynamic -> KoinQualifier("DYNAMIC", value.identity)
    }
}
