package dev.inmo.openidea.analysis;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static dev.inmo.openidea.analysis.StandaloneCallGraphAnalyzer.Kind.*;
import static org.junit.Assert.*;

/** Real standalone Java/Kotlin resolution, including ownership and module visibility. */
public class StandaloneCallGraphAnalyzerTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void crossLanguageCallsAndExtensionOverloadsUsePhysicalDeclarations() throws Exception {
        try (Fixture fixture = fixture(Map.of(
                "src/sample/JavaApi.java", """
                        package sample;
                        public class JavaApi {
                            public static void fromJava() { KotlinApiKt.entry(); }
                            public static void leaf() { }
                        }
                        """,
                "src/sample/KotlinApi.kt", """
                        package sample
                        fun entry() { JavaApi.leaf(); "a".transform(1); "a".transform("x") }
                        fun String.transform(value: Int) { }
                        fun String.transform(value: String) { }
                        fun numberCaller() { "a".transform(2) }
                        fun textCaller() { "a".transform("y") }
                        """))) {
            var graph = fixture.analyze("src/sample/KotlinApi.kt", "fun entry", 4, 1);
            assertEquals(Set.of("entry()", "JavaApi.fromJava()", "JavaApi.leaf()", "String.transform(Int)", "String.transform(String)"), labels(graph));
            edge(graph, "JavaApi.fromJava()", "entry()", CALL);
            edge(graph, "entry()", "JavaApi.leaf()", CALL);
            edge(graph, "entry()", "String.transform(Int)", CALL);
            assertEquals("src/sample/KotlinApi.kt", node(graph, "entry()").location().path());
            assertEquals(0, graph.unresolvedCalls());

            var focused = fixture.analyze("src/sample/KotlinApi.kt", ".transform(1)", 2, 1);
            assertEquals(node(graph, "String.transform(Int)").id(), focused.rootId());
            assertEquals(Set.of("String.transform(Int)", "entry()", "numberCaller()"), labels(focused));
            edge(focused, "numberCaller()", "String.transform(Int)", CALL);
        }
    }

    @Test public void localFunctionsReferencesAndLambdasKeepSeparateOwners() throws Exception {
        try (Fixture fixture = fixture(Map.of("src/Local.kt", """
                fun host() {
                    fun nested(value: Int = leaf()) { leaf() }
                    nested()
                    consume(::nested)
                    consume { leaf() }
                }
                fun consume(block: (Int) -> Unit) { }
                fun leaf(): Int = 1
                """))) {
            var shallow = fixture.analyze("src/Local.kt", "fun host", 4, 1);
            assertEquals(Set.of("host()", "nested(Int)", "consume((Int) -> Unit)"), labels(shallow));
            edge(shallow, "host()", "nested(Int)", CALL, REFERENCE);
            edge(shallow, "host()", "consume((Int) -> Unit)", CALL, CALL);
            var deeper = fixture.analyze("src/Local.kt", "fun host", 4, 2);
            edge(deeper, "nested(Int)", "leaf()", CALL, CALL);
            assertEquals(0, deeper.unresolvedCalls());
            var incoming = fixture.analyze("src/Local.kt", "fun leaf", 4, 1);
            assertEquals(Set.of("leaf()", "nested(Int)", "λ lambda"), labels(incoming));
            edge(incoming, "λ lambda", "leaf()", CALL);
            edge(incoming, "nested(Int)", "leaf()", CALL, CALL);
            assertEquals(node(deeper, "nested(Int)").id(), node(incoming, "nested(Int)").id());
            var focused = fixture.analyze("src/Local.kt", "fun nested", 4, 1);
            edge(focused, "host()", "nested(Int)", CALL, REFERENCE);
            edge(focused, "nested(Int)", "leaf()", CALL, CALL);
        }
    }

    @Test public void defaultsAndDefaultLambdasHaveConsistentIncomingAndOutgoingSites() throws Exception {
        try (Fixture fixture = fixture(Map.of("src/Defaults.kt", """
                fun target(value: Int = leaf()) { }
                fun deferred(block: () -> Int = { leaf() }) { }
                fun caller() { target(); deferred() }
                fun leaf(): Int = 1
                """))) {
            var graph = fixture.analyze("src/Defaults.kt", "fun caller", 4, 2);
            assertEquals(Set.of("caller()", "target(Int)", "deferred(() -> Int)", "leaf()"), labels(graph));
            var outgoing = edge(graph, "target(Int)", "leaf()", CALL).sites().get(0);
            assertEquals(1, outgoing.location().line());
            assertEquals(3, graph.edges().size());
            var incoming = fixture.analyze("src/Defaults.kt", "fun leaf", 4, 1);
            assertEquals(outgoing, edge(incoming, "target(Int)", "leaf()", CALL).sites().get(0));
            edge(incoming, "λ lambda", "leaf()", CALL);
            assertFalse(labels(incoming).contains("deferred(() -> Int)"));
        }
    }

    @Test public void implicitAndOverloadedConstructorsRetainNavigableIdentities() throws Exception {
        try (Fixture fixture = fixture(Map.of("src/Constructors.kt", """
                class A { init { leaf() } }
                object Registry { init { leaf() } }
                class Widget {
                    constructor(size: Int) { numberLeaf() }
                    constructor(text: String) { textLeaf() }
                }
                fun caller() { A(); Widget(1); Widget("text") }
                fun leaf() { }
                fun numberLeaf() { }
                fun textLeaf() { }
                """))) {
            var graph = fixture.analyze("src/Constructors.kt", "fun caller", 4, 2);
            edge(graph, "caller()", "A.A()", CALL);
            edge(graph, "A.A()", "leaf()", CALL);
            edge(graph, "Widget.Widget(int)", "numberLeaf()", CALL);
            edge(graph, "Widget.Widget(String)", "textLeaf()", CALL);
            assertNotEquals(node(graph, "Widget.Widget(int)").id(), node(graph, "Widget.Widget(String)").id());
            assertFalse(graph.nodes().stream().anyMatch(StandaloneCallGraphAnalyzer.Node::library));
            var focused = fixture.analyze("src/Constructors.kt", "class A", 6, 1);
            assertEquals(node(graph, "A.A()").id(), focused.rootId());
            edge(focused, "caller()", "A.A()", CALL);
            edge(focused, "A.A()", "leaf()", CALL);
            var incoming = fixture.analyze("src/Constructors.kt", "fun leaf", 4, 1);
            edge(incoming, "Registry.Registry()", "leaf()", CALL);
        }
    }

    @Test public void javaInitializersLambdasAndNestedClassesAreSeparateContexts() throws Exception {
        try (Fixture fixture = fixture(Map.of("src/Owners.java", """
                class Owners {
                    static int target() { return 1; }
                    int field = target();
                    static int staticField = target();
                    { target(); }
                    static { target(); }
                    void owner() {
                        Runnable callback = () -> target();
                        class Local { void run() { target(); } }
                    }
                }
                """))) {
            var owner = fixture.analyze("src/Owners.java", "void owner", 5, 1);
            assertEquals(Set.of("Owners.owner()"), labels(owner));
            assertTrue(owner.edges().isEmpty());
            var target = fixture.analyze("src/Owners.java", "int target", 4, 1);
            assertEquals(7, target.nodes().size());
            assertEquals(6, target.edges().size());
            assertEquals(2, target.nodes().stream().filter(node -> node.label().equals("initializer")).count());
            edge(target, "λ lambda", "Owners.target()", CALL);
            edge(target, "Local.run()", "Owners.target()", CALL);
        }
    }

    @Test public void javaDefaultConstructorAndOverloadsResolveInBothDirections() throws Exception {
        try (Fixture fixture = fixture(Map.of("src/Calls.java", """
                class Calls {
                    void root() { new Empty(); new Empty(); accept(1); accept("a"); }
                    void number() { accept(2); }
                    void text() { accept("b"); }
                    void accept(int value) { }
                    void accept(String value) { }
                }
                class Empty { }
                """))) {
            var root = fixture.analyze("src/Calls.java", "void root", 5, 1);
            edge(root, "Calls.root()", "Empty.Empty()", CALL, CALL);
            assertEquals(0, root.unresolvedCalls());
            var constructor = fixture.analyze("src/Calls.java", "class Empty", 6, 1);
            edge(constructor, "Calls.root()", "Empty.Empty()", CALL, CALL);
            assertEquals(node(root, "Empty.Empty()").id(), constructor.rootId());
            var number = fixture.analyze("src/Calls.java", "accept(1)", 1, 1);
            assertEquals(Set.of("Calls.accept(int)", "Calls.root()", "Calls.number()"), labels(number));
        }
    }

    @Test public void javaCallableReferencesRemainDistinctFromCalls() throws Exception {
        try (Fixture fixture = fixture(Map.of("src/References.java", """
                class References {
                    void target() { }
                    void caller() { target(); Runnable reference = this::target; }
                }
                """))) {
            var outgoing = fixture.analyze("src/References.java", "void caller", 5, 1);
            var sites = edge(outgoing, "References.caller()", "References.target()", CALL, REFERENCE).sites();
            var incoming = fixture.analyze("src/References.java", "void target", 5, 1);
            assertEquals(sites, edge(incoming, "References.caller()", "References.target()", CALL, REFERENCE).sites());
            assertEquals(0, incoming.unresolvedCalls());
        }
    }

    @Test public void recursionDepthAndRepeatedUtf16SitesDoNotDuplicateEdges() throws Exception {
        try (Fixture fixture = fixture(Map.of("src/Flow.java", """
                class Flow {
                    void upstream() { before(); }
                    void before() { root(); }
                    void root() { root(); /* 🚀 */ next(); next(); }
                    void next() { root(); end(); }
                    void end() { }
                }
                """))) {
            var shallow = fixture.analyze("src/Flow.java", "void root", 5, 1);
            assertEquals(1, shallow.depth());
            assertEquals(Set.of("Flow.root()", "Flow.before()", "Flow.next()"), labels(shallow));
            var sites = edge(shallow, "Flow.root()", "Flow.next()", CALL, CALL).sites();
            assertNotEquals(sites.get(0).location().offset(), sites.get(1).location().offset());
            String source = fixture.texts.get("src/Flow.java");
            for (var site : sites) {
                int offset = site.location().offset();
                assertTrue(source.substring(offset).startsWith("next()"));
                assertEquals(offset - source.lastIndexOf('\n', offset - 1), site.location().column());
            }
            var deeper = fixture.analyze("src/Flow.java", "void root", 5, 2);
            assertEquals(2, deeper.depth());
            assertEquals(5, deeper.nodes().size());
            edge(deeper, "Flow.root()", "Flow.root()", CALL);
            edge(deeper, "Flow.upstream()", "Flow.before()", CALL);
            edge(deeper, "Flow.next()", "Flow.end()", CALL);
            var deepest = fixture.analyze("src/Flow.java", "void root", 5, 5);
            assertEquals(5, deepest.depth());
            assertEquals(deeper.rootId(), deepest.rootId());
            assertEquals(deeper.nodes(), deepest.nodes());
            assertEquals(deeper.edges(), deepest.edges());
            assertEquals(deeper.diagnostics(), deepest.diagnostics());
        }
    }

    @Test public void libraryEndpointsAndUnresolvedCallsDoNotInventSourceNodes() throws Exception {
        try (Fixture fixture = fixture(Map.of("src/Library.java", """
                class Library {
                    void root() { System.gc(); missing(); leaf(); }
                    void leaf() { }
                    void unrelated() { anotherMissing(); }
                }
                """))) {
            var graph = fixture.analyze("src/Library.java", "void root", 5, 2);
            var library = node(graph, "System.gc()");
            assertTrue(library.library());
            assertNull(library.location());
            assertTrue(library.id().startsWith("library:java.lang.System#gc("));
            assertEquals(Set.of("Library.root()", "Library.leaf()", "System.gc()"), labels(graph));
            assertEquals(1, graph.unresolvedCalls());
            assertEquals(1, graph.diagnostics().size());
            var focused = fixture.analyze("src/Library.java", "System.gc", 8, 1);
            assertEquals(library.id(), focused.rootId());
            edge(focused, "Library.root()", "System.gc()", CALL);
            assertEquals(0, focused.unresolvedCalls());
        }
    }

    @Test public void graphBudgetsReportActualOmissionsWithoutOrphanNodes() throws Exception {
        try (Fixture fixture = fixture(Map.of("src/Limits.java", """
                class Limits {
                    void root() { first(); first(); second(); }
                    void first() { }
                    void second() { }
                }
                """))) {
            var limited = fixture.analyze(new StandaloneCallGraphAnalyzer(2, 100), "src/Limits.java", "void root", 5, 1);
            assertTrue(limited.truncated());
            assertEquals(2, limited.nodes().size());
            assertEquals(1, limited.edges().size());
            var sites = fixture.analyze(new StandaloneCallGraphAnalyzer(10, 2), "src/Limits.java", "void root", 5, 1);
            assertTrue(sites.truncated());
            assertEquals(2, sites.nodes().size());
            var complete = fixture.analyze(new StandaloneCallGraphAnalyzer(10, 3), "src/Limits.java", "void root", 5, 1);
            assertFalse(complete.truncated());
            assertEquals(3, complete.nodes().size());
        }
    }

    @Test public void unrelatedModulesWithIdenticalNamesDoNotShareIncomingCalls() throws Exception {
        Path root = write(Map.of(
                "a/Api.kt", "package sample\nfun leaf() {}\nfun callerA() { leaf() }",
                "b/Api.kt", "package sample\nfun leaf() {}\nfun callerB() { leaf() }"));
        try (var environment = new SemanticEnvironment(root, List.of(
                module("a", root.resolve("a"), List.of()), module("b", root.resolve("b"), List.of())))) {
            var graph = new StandaloneCallGraphAnalyzer().analyze(environment, "a/Api.kt", 2, 5, 1);
            assertEquals(Set.of("leaf()", "callerA()"), labels(graph));
            assertTrue(graph.nodes().stream().allMatch(node -> node.location().path().startsWith("a/")));
        }
    }

    @Test public void declaredModuleDependenciesControlResolutionAcrossSequentialEnvironments() throws Exception {
        Path root = write(Map.of(
                "a/Caller.kt", "package app\nfun root() { library.leaf() }",
                "b/Api.kt", "package library\nfun leaf() {}"));
        for (boolean linked : List.of(false, true)) {
            try (var environment = new SemanticEnvironment(root, List.of(
                    module("a", root.resolve("a"), linked ? List.of("b") : List.of()),
                    module("b", root.resolve("b"), List.of())))) {
                var graph = new StandaloneCallGraphAnalyzer().analyze(environment, "a/Caller.kt", 2, 5, 1);
                assertEquals(linked ? 0 : 1, graph.unresolvedCalls());
                assertEquals(linked ? 2 : 1, graph.nodes().size());
                if (linked) edge(graph, "root()", "leaf()", CALL);
            }
        }
    }

    @Test public void javaModulesWithIdenticalQualifiedClassesKeepSeparateResolutionScopes() throws Exception {
        Path root = write(Map.of(
                "a/sample/Api.java", "package sample; class Api { static void leaf() {} }",
                "a/sample/CallerA.java", "package sample; class CallerA { void caller() { Api.leaf(); } }",
                "b/sample/Api.java", "package sample; class Api { static void leaf() {} }",
                "b/sample/CallerB.java", "package sample; class CallerB { void caller() { Api.leaf(); } }"));
        try (var environment = new SemanticEnvironment(root, List.of(
                module("a", root.resolve("a"), List.of()), module("b", root.resolve("b"), List.of())))) {
            var graph = new StandaloneCallGraphAnalyzer().analyze(environment, "a/sample/Api.java", 1, 40, 1);
            assertEquals(Set.of("Api.leaf()", "CallerA.caller()"), labels(graph));
            assertTrue(graph.nodes().stream().allMatch(node -> node.location().path().startsWith("a/")));
        }
    }

    private Fixture fixture(Map<String, String> sources) throws Exception {
        Path root = write(sources);
        return new Fixture(sources, new SemanticEnvironment(root, List.of(module("main", root.resolve("src"), List.of()))));
    }

    private Path write(Map<String, String> sources) throws IOException {
        Path root = temporary.newFolder().toPath();
        for (var source : sources.entrySet()) {
            Path file = root.resolve(source.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
        }
        return root;
    }

    private static SemanticEnvironment.Module module(String name, Path source, List<String> dependencies) throws Exception {
        Path stdlib = Path.of(kotlin.Unit.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new SemanticEnvironment.Module(name, List.of(source), List.of(stdlib), dependencies, false);
    }

    private record Fixture(Map<String, String> texts, SemanticEnvironment environment) implements AutoCloseable {
        StandaloneCallGraphAnalyzer.Result analyze(String file, String anchor, int delta, int depth) {
            return analyze(new StandaloneCallGraphAnalyzer(), file, anchor, delta, depth);
        }
        StandaloneCallGraphAnalyzer.Result analyze(StandaloneCallGraphAnalyzer analyzer, String file, String anchor, int delta, int depth) {
            String text = texts.get(file);
            int offset = text.indexOf(anchor);
            assertTrue("Missing anchor " + anchor, offset >= 0);
            offset += delta;
            int line = 1 + (int) text.substring(0, offset).chars().filter(character -> character == '\n').count();
            int column = offset - text.lastIndexOf('\n', offset - 1);
            return analyzer.analyze(environment, file, line, column, depth);
        }
        @Override public void close() { environment.close(); }
    }

    private static Set<String> labels(StandaloneCallGraphAnalyzer.Result graph) {
        return graph.nodes().stream().map(StandaloneCallGraphAnalyzer.Node::label).collect(Collectors.toSet());
    }

    private static StandaloneCallGraphAnalyzer.Node node(StandaloneCallGraphAnalyzer.Result graph, String label) {
        var matches = graph.nodes().stream().filter(node -> node.label().equals(label)).toList();
        assertEquals("Expected unique " + label + " in " + labels(graph), 1, matches.size());
        return matches.get(0);
    }

    private static StandaloneCallGraphAnalyzer.Edge edge(StandaloneCallGraphAnalyzer.Result graph, String caller,
                                                         String callee, StandaloneCallGraphAnalyzer.Kind... kinds) {
        String from = node(graph, caller).id();
        String to = node(graph, callee).id();
        var edges = graph.edges().stream().filter(edge -> edge.caller().equals(from) && edge.callee().equals(to)).toList();
        assertEquals("Missing edge " + caller + " -> " + callee + ": " + graph.edges(), 1, edges.size());
        assertEquals(java.util.Arrays.stream(kinds).sorted().toList(), edges.get(0).sites().stream().map(StandaloneCallGraphAnalyzer.Site::kind).sorted().toList());
        return edges.get(0);
    }
}
