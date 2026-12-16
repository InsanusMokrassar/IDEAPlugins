package dev.inmo.openidea.analysis

import org.jetbrains.kotlin.psi.KtFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Resolves published Koin 4.2.2 and MicroUtils 0.30.1 binaries in the standalone environment. */
class KoinAnalyzerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun inferredGenericBeansHaveBidirectionalTargetsAndExactAnchors() {
        val source = """
            package sample
            import org.koin.dsl.module
            import org.koin.core.Koin
            class Service
            class Box<T>(val value: T)
            class Consumer(val service: Service)
            // Unicode before anchors: 🚀
            val bindings = module {
                single { Service() }
                single { Box(Service()) }
                factory { Consumer(get()) }
            }
            fun use(koin: Koin) {
                val service: Service = koin.get()
                val box: Box<Service> = koin.get()
            }
        """.trimIndent()
        val index = analyze(mapOf("src/Beans.kt" to source))
        assertTrue(index.diagnostics.toString(), index.diagnostics.isEmpty())
        assertEquals(6, index.sites.size)
        val service = index.sites.single { it.kind == "DEFINITION" && it.types == listOf("sample.Service") }
        val box = index.sites.single { it.kind == "DEFINITION" && it.types == listOf("sample.Box") }
        assertEquals("Box<Service>", box.displayType)
        assertEquals(2, service.targets.size)
        assertEquals(1, box.targets.size)
        for (site in index.sites) {
            assertEquals("src/Beans.kt", site.location.path)
            assertTrue(source.substring(site.location.offset).startsWith(site.operation))
            assertEquals("${site.location.path}:${site.location.offset}", site.id)
            val preceding = source.substring(0, site.location.offset)
            assertEquals(preceding.count { it == '\n' } + 1, site.location.line)
            assertEquals(site.location.offset - preceding.lastIndexOf('\n'), site.location.column)
            site.targets.forEach { id -> assertTrue(index.sites.single { it.id == id }.targets.contains(site.id)) }
        }
        assertEquals(index.sites.size, index.sites.map { it.id }.distinct().size)
    }

    @Test fun sourceWrappersAndAliasedPropertiesRetainQualifiersAcrossFiles() {
        val index = analyze(mapOf(
            "src/Wrappers.kt" to """
                package sample
                import org.koin.core.Koin
                import org.koin.core.qualifier.Qualifier
                import org.koin.core.qualifier.named
                class Service
                const val DEFAULT = "default"
                val key = named(DEFAULT)
                inline fun <reified T : Any> Koin.obtain(value: Qualifier? = key): T = get(qualifier = value)
                inline fun <reified T : Any> Koin.forward(value: Qualifier? = key): T = obtain(value)
                val Koin.service: Any get() = get<Service>(key)
            """,
            "src/Definitions.kt" to """
                package sample
                import org.koin.dsl.module
                import org.koin.dsl.bind
                import org.koin.core.qualifier.named
                val bindings = module {
                    single(key) { Service() }
                    single(named("custom")) { Service() }
                }
            """,
            "src/Uses.kt" to """
                package consumer
                import org.koin.core.Koin
                import org.koin.core.qualifier.named
                import sample.Service
                import sample.forward
                import sample.service as currentService
                fun use(koin: Koin) {
                    val inferred: Service = koin.forward()
                    val custom: Service = koin.forward(named("custom"))
                    koin.currentService
                }
            """,
        ))
        assertTrue(index.diagnostics.toString(), index.diagnostics.isEmpty())
        val uses = index.sites.filter { it.location.path == "src/Uses.kt" }
        assertEquals(3, uses.size)
        assertEquals(listOf("default", "custom", "default"), uses.map { it.qualifier.value })
        assertEquals(listOf("forward", "forward", "currentService"), uses.map { it.operation })
        for (site in uses) {
            assertEquals(listOf("sample.Service"), site.types)
            assertEquals("NAMED", site.qualifier.kind)
            val target = index.sites.single { it.id == site.targets.single() }
            assertEquals("src/Definitions.kt", target.location.path)
            assertEquals(site.qualifier, target.qualifier)
        }
    }

    @Test fun genericConstructorWrappersKeepBindingsAndTypeQualifiers() {
        val index = analyze(mapOf(
            "src/Wrappers.kt" to """
                package sample
                import org.koin.core.module.Module
                import org.koin.core.module.dsl.singleOf
                import org.koin.core.module.dsl.bind
                import org.koin.core.module.dsl.named
                interface Api
                interface Other
                class Service : Api
                class OtherService : Other
                inline fun <reified I : Any, reified T : I> Module.register(noinline make: () -> T) =
                    singleOf(make) { bind<I>(); named<I>() }
                inline fun <reified Contract : Any, reified Bean : Contract> Module.forward(noinline make: () -> Bean) =
                    register<Contract, Bean>(make)
                inline fun <reified Contract : Any, reified Bean : Contract> Module.outer(noinline make: () -> Bean) =
                    forward<Contract, Bean>(make)
            """,
            "src/Definitions.kt" to """
                package sample
                import org.koin.core.module.Module
                fun Module.install() {
                    outer<Api, Service>(::Service)
                    outer<Other, OtherService>(::OtherService)
                }
            """,
            "src/Uses.kt" to """
                package sample
                import org.koin.core.Koin
                import org.koin.core.qualifier.named
                fun use(koin: Koin) {
                    koin.get<Api>(named<Api>())
                    koin.get<Service>(named<Api>())
                    koin.get<Other>(named<Other>())
                    koin.get<Api>()
                }
            """,
        ))
        assertTrue(index.diagnostics.toString(), index.diagnostics.isEmpty())
        val definitions = index.sites.filter { it.location.path == "src/Definitions.kt" }
        assertEquals(2, definitions.size)
        val api = definitions.single { "sample.Api" in it.types }
        val other = definitions.single { "sample.Other" in it.types }
        assertEquals(listOf("sample.Api", "sample.Service"), api.types)
        assertEquals(KoinQualifier("NAMED", "sample.Api"), api.qualifier)
        assertEquals(listOf("sample.Other", "sample.OtherService"), other.types)
        val uses = index.sites.filter { it.location.path == "src/Uses.kt" }
        assertEquals(listOf(listOf(api.id), listOf(api.id), listOf(other.id), emptyList<String>()), uses.map { it.targets })
    }

    @Test fun microUtilsRandomHandlesAndAllLookupsPreserveIdentity() {
        val index = analyze(mapOf("src/Handles.kt" to """
            package sample
            import org.koin.core.Koin
            import org.koin.core.module.Module
            import dev.inmo.micro_utils.koin.get
            import dev.inmo.micro_utils.koin.getAllDistinct
            import dev.inmo.micro_utils.koin.singleWithRandomQualifier
            class Service
            val owner = Module()
            val first = owner.singleWithRandomQualifier { Service() }
            val second = owner.singleWithRandomQualifier { Service() }
            val plain = owner.single { Service() }
            fun use(koin: Koin) {
                koin.get(first)
                koin.get(second)
                koin.get<Service>()
                koin.getAllDistinct<Service>()
            }
        """))
        assertTrue(index.diagnostics.toString(), index.diagnostics.isEmpty())
        val definitions = index.sites.filter { it.kind == "DEFINITION" }
        val random = definitions.filter { it.qualifier.kind == "RANDOM" }
        assertEquals(2, random.size)
        assertNotEquals(random[0].qualifier, random[1].qualifier)
        val uses = index.sites.filter { it.kind == "LOOKUP" }
        assertEquals(listOf(random[0].id), uses[0].targets)
        assertEquals(listOf(random[1].id), uses[1].targets)
        assertEquals(listOf(definitions.single { it.qualifier.kind == "NONE" }.id), uses[2].targets)
        assertEquals("ANY", uses[3].qualifier.kind)
        assertEquals(definitions.map { it.id }, uses[3].targets)
    }

    @Test fun microUtilsBindingsRespectOpaqueFilters() {
        val index = analyze(mapOf("src/Bindings.kt" to """
            package sample
            import org.koin.core.Koin
            import org.koin.core.module.Module
            import org.koin.core.definition.Definition
            import dev.inmo.micro_utils.koin.singleWithBinds
            interface Api
            class Service : Api
            inline fun <reified T : Any> Module.filtered(noinline definition: Definition<T>) =
                singleWithBinds(bindFilter = { false }, definition = definition)
            fun Module.install() {
                singleWithBinds { Service() }
                filtered { Service() }
            }
            fun use(koin: Koin) { koin.get<Api>(); koin.get<Service>() }
        """))
        assertTrue(index.diagnostics.toString(), index.diagnostics.isEmpty())
        val unfiltered = index.sites.single { it.kind == "DEFINITION" && it.operation == "singleWithBinds" }
        val filtered = index.sites.single { it.kind == "DEFINITION" && it.operation == "filtered" }
        assertTrue(unfiltered.types.containsAll(listOf("sample.Service", "sample.Api")))
        assertEquals(listOf("sample.Service"), filtered.types)
        assertEquals(listOf(unfiltered.id), index.sites.single { it.kind == "LOOKUP" && it.types == listOf("sample.Api") }.targets)
        assertEquals(listOf(unfiltered.id, filtered.id), index.sites.single { it.kind == "LOOKUP" && it.types == listOf("sample.Service") }.targets)
    }

    @Test fun unrelatedCollectionsParametersAndFakeKoinNamesAreRejected() {
        val index = analyze(mapOf("src/Unrelated.kt" to """
            package sample
            import org.koin.core.parameter.ParametersHolder
            class Fake { fun <T> get(): T = error("no"); fun single() = 1 }
            fun use(parameters: ParametersHolder, fake: Fake) {
                listOf(1).single()
                listOf(1).getOrNull(0)
                mapOf("a" to 1).get("a")
                parameters.get<String>()
                fake.get<String>()
                fake.single()
            }
        """))
        assertTrue(index.sites.toString(), index.sites.isEmpty())
        assertTrue(index.diagnostics.toString(), index.diagnostics.isEmpty())
    }

    @Test fun missingKoinClasspathProducesDiagnosticsWithoutInventedTargets() {
        val index = analyze(mapOf("src/Missing.kt" to """
            package sample
            import org.koin.dsl.module
            import org.koin.core.Koin
            class Service
            val bindings = module { single { Service() } }
            fun use(koin: Koin): Service = koin.get()
        """), includeLibraries = false)
        assertTrue(index.sites.toString(), index.sites.isEmpty())
        assertEquals(2, index.diagnostics.size)
        assertTrue(index.diagnostics.all { it.message.contains("compile classpath") && it.location?.path == "src/Missing.kt" })
    }

    private fun analyze(sources: Map<String, String>, includeLibraries: Boolean = true): KoinIndex {
        val root = temporary.newFolder().toPath()
        for ((name, content) in sources) {
            val path = root.resolve(name)
            Files.createDirectories(path.parent)
            Files.writeString(path, content.trimIndent())
        }
        val stdlib = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI())
        val libraries = if (includeLibraries) {
            val configured = requireNotNull(System.getProperty("koin.fixture.libraries")) { "Real Koin/MicroUtils fixture classpath was not configured" }
            configured.split(File.pathSeparator).filter { it.isNotBlank() }.map(Path::of)
        } else emptyList()
        val module = SemanticEnvironment.Module("sample", listOf(root.resolve("src")), (libraries + listOf(stdlib)).distinct(), emptyList(), false)
        return SemanticEnvironment(root, listOf(module)).use { environment ->
            environment.readAction { KoinAnalyzer().analyze(environment.files.filterIsInstance<KtFile>(), root) }
        }
    }
}
