package dev.inmo.openidea.analysis;

import com.android.tools.lint.FirUastEnvironment;
import com.android.tools.lint.LintCliClient;
import com.android.tools.lint.UastEnvironment;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Computable;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.pom.java.LanguageLevel;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.impl.ResolveScopeManager;
import com.intellij.psi.search.GlobalSearchScope;
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinProjectStructureProvider;
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule;
import org.jetbrains.kotlin.analysis.api.standalone.StandaloneAnalysisAPISessionBuilderKt;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** A headless Kotlin Analysis API and Java PSI project with explicit module scopes. */
public final class SemanticEnvironment implements AutoCloseable {
    private static final Object LIFECYCLE = new Object();
    private static int activeEnvironments;

    public record Module(String name, List<Path> sourceRoots, List<Path> classpath,
                         List<String> dependencies, boolean test, Path jdkHome) {
        public Module(String name, List<Path> sourceRoots, List<Path> classpath,
                      List<String> dependencies, boolean test) {
            this(name, sourceRoots, classpath, dependencies, test, null);
        }

        public Module {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("A module needs a name");
            sourceRoots = List.copyOf(sourceRoots);
            classpath = List.copyOf(classpath);
            dependencies = List.copyOf(dependencies);
        }
    }

    private final Path root;
    private final UastEnvironment environment;
    private final List<PsiFile> files;
    private boolean closed;

    public SemanticEnvironment(Path root, List<Module> modules) throws IOException {
        this.root = root.toRealPath();
        if (!Files.isDirectory(this.root)) throw new IllegalArgumentException("Project root must be a directory");
        Map<String, SourceProject> projects = new LinkedHashMap<>();
        Map<String, Module> models = new LinkedHashMap<>();
        Set<Path> sources = new java.util.TreeSet<>();
        for (Module module : modules) {
            if (models.putIfAbsent(module.name(), module) != null) {
                throw new IllegalArgumentException("Duplicate module: " + module.name());
            }
            List<Path> moduleFiles = collectSources(module.sourceRoots());
            sources.addAll(moduleFiles);
            List<File> libraries = new ArrayList<>();
            for (Path entry : module.classpath()) {
                Path absolute = entry.isAbsolute() ? entry : this.root.resolve(entry);
                if (!Files.exists(absolute)) throw new IllegalArgumentException("Classpath entry does not exist: " + entry);
                libraries.add(absolute.toRealPath().toFile());
            }
            projects.put(module.name(), new SourceProject(this.root, module.name(), moduleFiles, libraries));
        }
        for (Module module : modules) {
            List<com.android.tools.lint.detector.api.Project> dependencies = new ArrayList<>();
            for (String name : module.dependencies()) {
                SourceProject dependency = projects.get(name);
                if (dependency == null) throw new IllegalArgumentException("Unknown module dependency: " + name);
                dependencies.add(dependency);
            }
            projects.get(module.name()).setDirectLibraries(dependencies);
        }
        for (String name : models.keySet()) checkCycles(name, models, new HashSet<>(), new HashSet<>());
        var config = FirUastEnvironment.Configuration.create(false);
        config.setJavaLanguageLevel(LanguageLevel.HIGHEST);
        List<UastEnvironment.Module> analysisModules = new ArrayList<>();
        for (Module module : modules) {
            Path jdk = module.jdkHome() == null ? Path.of(System.getProperty("java.home")) : module.jdkHome();
            if (!jdk.isAbsolute()) jdk = this.root.resolve(jdk);
            jdk = jdk.toRealPath();
            if ((!Files.isRegularFile(jdk.resolve("bin/java")) && !Files.isRegularFile(jdk.resolve("bin/java.exe")))
                    || (!Files.isRegularFile(jdk.resolve("lib/modules"))
                    && !Files.isRegularFile(jdk.resolve("jre/lib/rt.jar"))
                    && !Files.isRegularFile(jdk.resolve("lib/rt.jar")))) {
                throw new IllegalArgumentException("Invalid project JDK: " + jdk);
            }
            analysisModules.add(new UastEnvironment.Module(projects.get(module.name()), jdk.toFile(),
                    false, false, module.test()));
        }
        config.addModules(analysisModules, List.of());
        synchronized (LIFECYCLE) {
            environment = UastEnvironment.create(config);
            activeEnvironments++;
        }
        try {
            files = readAction(() -> sources.stream().map(source -> {
                var virtual = environment.getCoreAppEnv().getLocalFileSystem().findFileByIoFile(source.toFile());
                if (virtual == null) throw new IllegalStateException("Cannot read source file: " + source);
                PsiFile psi = PsiManager.getInstance(getProject()).findFile(virtual);
                if (psi == null) throw new IllegalStateException("Cannot parse source file: " + source);
                return psi;
            }).toList());
            readAction(() -> { installJavaResolveScopes(); return null; });
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    public Path getRoot() { return root; }
    public Project getProject() { return environment.getIdeaProject(); }
    public List<PsiFile> getFiles() { return files; }

    public <T> T readAction(Supplier<T> action) {
        if (closed) throw new IllegalStateException("Semantic environment is closed");
        return ApplicationManager.getApplication().runReadAction((Computable<T>) action::get);
    }

    @Override public void close() {
        synchronized (LIFECYCLE) {
            if (closed) return;
            closed = true;
            try {
                environment.dispose();
            } finally {
                if (--activeEnvironments == 0) {
                    UastEnvironment.disposeApplicationEnvironment();
                }
            }
        }
    }

    /** Final process teardown; no further analysis may be started in this JVM afterward. */
    public static void shutdown() {
        synchronized (LIFECYCLE) {
            if (activeEnvironments != 0) throw new IllegalStateException("Close semantic environments before shutdown");
            StandaloneAnalysisAPISessionBuilderKt.disposeGlobalStandaloneApplicationServices();
        }
    }

    private void installJavaResolveScopes() {
        // Core Java PSI defaults to an all-project mock scope. Reuse the Analysis API module
        // model so Java observes exactly the same source and binary dependencies as Kotlin.
        Map<VirtualFile, GlobalSearchScope> scopes = new LinkedHashMap<>();
        Map<KaModule, GlobalSearchScope> moduleScopes = new LinkedHashMap<>();
        var structure = KotlinProjectStructureProvider.Companion.getInstance(getProject());
        for (PsiFile file : files) {
            KaModule module = structure.getModule(file, null);
            GlobalSearchScope scope = moduleScopes.computeIfAbsent(module, ignored -> {
                Set<KaModule> visible = new LinkedHashSet<>();
                visibleModules(module, visible);
                return GlobalSearchScope.union(visible.stream().map(KaModule::getContentScope).toList());
            });
            scopes.put(file.getVirtualFile(), scope);
        }
        ResolveScopeManager original = ResolveScopeManager.getInstance(getProject());
        environment.getIdeaProject().getPicoContainer().unregisterComponent(ResolveScopeManager.class.getName());
        environment.getIdeaProject().registerService(ResolveScopeManager.class, new ResolveScopeManager() {
            @Override public GlobalSearchScope getResolveScope(PsiElement element) {
                PsiFile file = element.getContainingFile();
                GlobalSearchScope scope = file == null ? null : scopes.get(file.getVirtualFile());
                return scope == null ? original.getResolveScope(element) : scope;
            }
            @Override public GlobalSearchScope getDefaultResolveScope(VirtualFile file) {
                return scopes.getOrDefault(file, original.getDefaultResolveScope(file));
            }
            @Override public GlobalSearchScope getUseScope(PsiElement element) {
                return original.getUseScope(element);
            }
        });
    }

    private static void visibleModules(KaModule module, Set<KaModule> visible) {
        if (!visible.add(module)) return;
        for (KaModule dependency : module.getDirectRegularDependencies()) visibleModules(dependency, visible);
        for (KaModule dependency : module.getDirectFriendDependencies()) visibleModules(dependency, visible);
        for (KaModule dependency : module.getDirectDependsOnDependencies()) visibleModules(dependency, visible);
    }

    private List<Path> collectSources(List<Path> roots) throws IOException {
        Set<Path> result = new java.util.TreeSet<>();
        for (Path entry : roots) {
            Path sourceRoot = (entry.isAbsolute() ? entry : root.resolve(entry)).normalize();
            if (!sourceRoot.startsWith(root)) throw new IllegalArgumentException("Source root is outside the project: " + entry);
            if (!Files.exists(sourceRoot)) continue;
            sourceRoot = sourceRoot.toRealPath();
            if (!sourceRoot.startsWith(root)) throw new IllegalArgumentException("Source root is outside the project: " + entry);
            if (Files.isRegularFile(sourceRoot)) {
                if (isSource(sourceRoot)) result.add(sourceRoot);
                continue;
            }
            Path explicitRoot = sourceRoot;
            Files.walkFileTree(sourceRoot, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                    String name = dir.getFileName().toString();
                    return !dir.equals(explicitRoot) && (name.startsWith(".")
                            || Set.of("build", "target", "out", "node_modules").contains(name))
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    if (!file.getFileName().toString().startsWith(".") && isSource(file) && Files.isRegularFile(file)) {
                        Path real = file.toRealPath();
                        if (!real.startsWith(root)) throw new IllegalArgumentException("Source file is outside the project: " + file);
                        result.add(real);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        return List.copyOf(result);
    }

    private static boolean isSource(Path path) {
        String name = path.getFileName().toString();
        return name.endsWith(".kt") || name.endsWith(".java");
    }

    private static void checkCycles(String name, Map<String, Module> modules, Set<String> active, Set<String> done) {
        if (done.contains(name)) return;
        if (!active.add(name)) throw new IllegalArgumentException("Cyclic module dependency: " + name);
        for (String dependency : modules.get(name).dependencies()) checkCycles(dependency, modules, active, done);
        active.remove(name);
        done.add(name);
    }

    private static final class SourceProject extends com.android.tools.lint.detector.api.Project {
        SourceProject(Path root, String moduleName, List<Path> sources, List<File> libraries) {
            super(new LintCliClient("openidea-semantic-analyzer"), root.toFile(), root.toFile());
            name = moduleName;
            javaSourceFolders = sources.stream().map(Path::toFile).toList();
            generatedSourceFolders = List.of();
            javaClassFolders = List.of();
            javaLibraries = List.copyOf(libraries);
            testSourceFolders = List.of();
            directLibraries = List.of();
            gradleFiles = List.of();
        }
        @Override public boolean isAndroidProject() { return false; }
        @Override public boolean isGradleProject() { return false; }
        // Several source sets can share a project directory, but remain distinct semantic modules.
        @Override public boolean equals(Object other) { return this == other; }
        @Override public int hashCode() { return System.identityHashCode(this); }
    }
}
