package dev.inmo.openidea.analysis;

import com.intellij.openapi.progress.ProgressManager;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.kotlin.psi.*;
import org.jetbrains.uast.*;
import org.jetbrains.uast.visitor.AbstractUastVisitor;

import java.nio.file.Path;
import java.util.*;

/** Source call graph using the same statically resolved PSI/UAST identities as the IDE plugin. */
public final class StandaloneCallGraphAnalyzer {
    public static final int MAX_NODES = 120;
    public static final int MAX_SITES = 1500;

    public enum Kind { CALL, REFERENCE }
    public record Location(String path, int offset, int line, int column) { }
    public record Node(String id, String label, Location location, int layer, boolean library) { }
    public record Site(Kind kind, Location location) { }
    public record Edge(String caller, String callee, List<Site> sites) { }
    public record Diagnostic(Location location, String message) { }
    public record Result(String rootId, int depth, List<Node> nodes, List<Edge> edges, boolean truncated,
                         int unresolvedCalls, List<Diagnostic> diagnostics) { }

    private final int maxNodes;
    private final int maxSites;

    public StandaloneCallGraphAnalyzer() { this(MAX_NODES, MAX_SITES); }

    public StandaloneCallGraphAnalyzer(int maxNodes, int maxSites) {
        if (maxNodes < 1 || maxSites < 1) throw new IllegalArgumentException("Graph limits must be positive");
        this.maxNodes = maxNodes;
        this.maxSites = maxSites;
    }

    public Result analyze(SemanticEnvironment environment, String relativeFile, int line, int column, int depth) {
        if (depth < 1 || depth > 5) throw new IllegalArgumentException("Depth must be between 1 and 5");
        return environment.readAction(() -> {
            Index index = new Index(environment);
            Path requested = Path.of(relativeFile);
            if (requested.isAbsolute()) throw new IllegalArgumentException("The selected file must be relative to the project");
            Path absolute = environment.getRoot().resolve(requested).normalize();
            PsiFile file = index.files.get(absolute);
            if (file == null) throw new IllegalArgumentException("The selected file is not in the configured source roots: " + relativeFile);
            int offset = offset(file.getText(), line, column);
            Target root = index.findTarget(file, offset);
            if (root == null) throw new IllegalArgumentException("Place the caret on a Java or Kotlin function.");
            index.scan();
            return new Projection(index, root, depth).result();
        });
    }

    private final class Projection {
        private final Index index;
        private final String rootId;
        private final int depth;
        private final Map<String, Node> nodes = new LinkedHashMap<>();
        private final Map<Link, LinkedHashMap<String, Site>> edges = new LinkedHashMap<>();
        private final Map<String, Diagnostic> unresolved = new LinkedHashMap<>();
        private boolean truncated;
        private int siteCount;

        Projection(Index index, Target root, int depth) {
            this.index = index;
            rootId = root.id;
            this.depth = depth;
            addNode(root, 0);
            expand(depth, true);
            expand(depth, false);
        }

        private void expand(int depth, boolean incoming) {
            Set<String> visited = new HashSet<>();
            Deque<Step> queue = new ArrayDeque<>();
            queue.add(new Step(rootId, 0));
            while (!queue.isEmpty()) {
                ProgressManager.checkCanceled();
                Step step = queue.removeFirst();
                if (step.distance >= depth || !visited.add(step.id)) continue;
                Target target = index.targets.get(step.id);
                if (target == null || step.distance > 0 && target.library) continue;
                if (!incoming) unresolved.putAll(index.unresolved.getOrDefault(step.id, Map.of()));
                int layer = (incoming ? -1 : 1) * (step.distance + 1);
                List<CallSite> calls = (incoming ? index.incoming : index.outgoing).getOrDefault(step.id, List.of());
                Set<String> adjacent = new LinkedHashSet<>();
                for (CallSite call : calls) {
                    String neighbor = incoming ? call.caller : call.callee;
                    if (connect(call, index.targets.get(neighbor), layer)) adjacent.add(neighbor);
                }
                for (String neighbor : adjacent) queue.addLast(new Step(neighbor, step.distance + 1));
            }
        }

        private boolean connect(CallSite call, Target neighbor, int layer) {
            Link link = new Link(call.caller, call.callee);
            var sites = edges.get(link);
            if (sites != null && sites.containsKey(call.id)) return true;
            if (siteCount >= maxSites) { truncated = true; return false; }
            if (!addNode(neighbor, layer)) return false;
            edges.computeIfAbsent(link, ignored -> new LinkedHashMap<>()).put(call.id, call.site);
            siteCount++;
            return true;
        }

        private boolean addNode(Target target, int layer) {
            if (nodes.containsKey(target.id)) return true;
            if (nodes.size() >= maxNodes) { truncated = true; return false; }
            nodes.put(target.id, new Node(target.id, target.label, target.location, layer, target.library));
            return true;
        }

        Result result() {
            List<Edge> resultEdges = edges.entrySet().stream()
                    .map(entry -> new Edge(entry.getKey().caller, entry.getKey().callee,
                            List.copyOf(entry.getValue().values()))).toList();
            return new Result(rootId, depth, List.copyOf(nodes.values()), resultEdges, truncated,
                    unresolved.size(), List.copyOf(unresolved.values()));
        }
    }

    private static final class Index {
        private final SemanticEnvironment environment;
        private final Map<Path, PsiFile> files = new LinkedHashMap<>();
        private final Map<PsiFile, int[]> lineStarts = new HashMap<>();
        private final Map<String, Target> targets = new LinkedHashMap<>();
        private final Map<String, List<CallSite>> outgoing = new LinkedHashMap<>();
        private final Map<String, List<CallSite>> incoming = new LinkedHashMap<>();
        private final Map<String, Map<String, Diagnostic>> unresolved = new LinkedHashMap<>();
        private final Set<String> seen = new HashSet<>();

        Index(SemanticEnvironment environment) {
            this.environment = environment;
            for (PsiFile file : environment.getFiles()) {
                files.put(Path.of(file.getVirtualFile().getPath()).normalize(), file);
                String text = file.getText();
                var starts = java.util.stream.IntStream.builder();
                starts.add(0);
                for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') starts.add(i + 1);
                lineStarts.put(file, starts.build().toArray());
            }
        }

        void scan() {
            for (PsiFile psi : files.values()) {
                ProgressManager.checkCanceled();
                UFile file = UastContextKt.toUElement(psi, UFile.class);
                if (file == null) throw new IllegalStateException("Cannot analyze source file: " + psi.getName());
                file.accept(new AbstractUastVisitor() {
                    @Override public boolean visitElement(UElement node) {
                        ProgressManager.checkCanceled();
                        return false;
                    }
                    @Override public boolean visitCallExpression(UCallExpression call) {
                        if (call.getKind() == UastCallKind.METHOD_CALL || call.getKind() == UastCallKind.CONSTRUCTOR_CALL) {
                            record(call, call.getSourcePsi(), call.resolve(), Kind.CALL);
                        }
                        return false;
                    }
                    @Override public boolean visitCallableReferenceExpression(UCallableReferenceExpression reference) {
                        record(reference, reference.getSourcePsi(), reference.resolve(), Kind.REFERENCE);
                        return false;
                    }
                });
            }
        }

        private void record(UElement expression, PsiElement source, PsiElement resolved, Kind kind) {
            ProgressManager.checkCanceled();
            if (!projectSource(source) || source.getTextRange() == null || source.getTextLength() == 0) return;
            Target caller = enclosingContext(expression, source);
            Target callee = resolvedTarget(resolved, source);
            String siteId = identity(source) + ":" + kind;
            if (callee == null) {
                unresolved.computeIfAbsent(caller.id, ignored -> new LinkedHashMap<>()).put(siteId,
                        new Diagnostic(location(source), "Call target could not be resolved."));
                return;
            }
            if (!seen.add(caller.id + "\n" + callee.id + "\n" + siteId)) return;
            CallSite site = new CallSite(caller.id, callee.id, siteId, new Site(kind, location(source)));
            outgoing.computeIfAbsent(caller.id, ignored -> new ArrayList<>()).add(site);
            incoming.computeIfAbsent(callee.id, ignored -> new ArrayList<>()).add(site);
        }

        private Target resolvedTarget(PsiElement resolved, PsiElement site) {
            // UAST represents local functions as fake methods/variables; PSI retains the actual symbol.
            // Some fake methods even have a facade owner, so resolve this before considering library endpoints.
            PsiElement callee = site instanceof KtCallElement call ? call.getCalleeExpression()
                    : site instanceof KtCallableReferenceExpression reference ? reference.getCallableReference() : null;
            if (callee != null) {
                for (PsiReference reference : callee.getReferences()) {
                    PsiElement candidate = reference.resolve();
                    if (candidate != null && candidate.getNavigationElement() instanceof KtNamedFunction function) {
                        Target target = callable(function);
                        if (target != null) return target;
                    }
                }
            }
            return callable(resolved);
        }

        private Target enclosingContext(UElement expression, PsiElement fallback) {
            for (UElement parent = expression.getUastParent(); parent != null; parent = parent.getUastParent()) {
                if (parent instanceof UMethod method) return fromMethod(method.getJavaPsi(), method.getSourcePsi());
                if (parent instanceof ULambdaExpression lambda && projectSource(lambda.getSourcePsi())) {
                    PsiElement source = lambda.getSourcePsi();
                    return sourceTarget(source, source instanceof KtNamedFunction function ? kotlinLabel(function) : "λ lambda");
                }
                if (parent instanceof UField field && projectSource(field.getSourcePsi())) {
                    return sourceTarget(field.getSourcePsi(), field.getName() + " initializer");
                }
                if (parent instanceof UClassInitializer initializer && projectSource(initializer.getSourcePsi())) {
                    return sourceTarget(initializer.getSourcePsi(), "initializer");
                }
            }
            return sourceTarget(fallback, "call site");
        }

        Target findTarget(PsiFile file, int offset) {
            if (file.getTextLength() == 0) return null;
            int position = Math.min(Math.max(0, offset), file.getTextLength() - 1);
            PsiReference reference = file.findReferenceAt(position);
            if (reference != null) {
                Target resolved = callable(reference.resolve());
                if (resolved != null) return resolved;
            }
            for (PsiElement element = file.findElementAt(position); element != null; element = element.getParent()) {
                Target target = callable(element);
                if (target != null) return target;
                if (element instanceof PsiLambdaExpression || element instanceof KtLambdaExpression) {
                    return sourceTarget(element, "λ lambda");
                }
                if (element instanceof PsiField field) return sourceTarget(element, field.getName() + " initializer");
                if (element instanceof KtProperty property) return sourceTarget(element, property.getName() + " initializer");
                if (element instanceof PsiClassInitializer) return sourceTarget(element, "initializer");
            }
            return null;
        }

        private Target callable(PsiElement element) {
            if (element == null) return null;
            if (element instanceof PsiMethod method) return fromMethod(method, method.getNavigationElement());
            if (element instanceof KtNamedFunction function && projectSource(function)) {
                return sourceTarget(function, kotlinLabel(function));
            }
            if (element instanceof KtConstructor<?> constructor && projectSource(constructor)) {
                UMethod method = UastContextKt.toUElement(constructor, UMethod.class);
                return method == null ? null : fromMethod(method.getJavaPsi(), constructor);
            }
            return classConstructor(element);
        }

        private Target classConstructor(PsiElement source) {
            if (!(source instanceof PsiClass || source instanceof KtClassOrObject) || !projectSource(source)) return null;
            UClass declaration = UastContextKt.toUElement(source, UClass.class);
            if (declaration != null) {
                for (UMethod method : declaration.getMethods()) {
                    if (method.isConstructor() && method.getSourcePsi() == source) return fromMethod(method.getJavaPsi(), source);
                }
            }
            if (source instanceof PsiClass declarationPsi && !declarationPsi.isInterface()
                    && !declarationPsi.isEnum() && !declarationPsi.isRecord() && declarationPsi.getConstructors().length == 0) {
                return sourceTarget(source, declarationPsi.getName() + "." + declarationPsi.getName() + "()");
            }
            return null;
        }

        private Target fromMethod(PsiMethod method, PsiElement preferredSource) {
            PsiElement source = preferredSource == null ? method.getNavigationElement() : preferredSource;
            if (projectSource(source) && !(source instanceof PsiFile) && source.getTextRange() != null) {
                return sourceTarget(source, source instanceof KtNamedFunction function ? kotlinLabel(function) : methodLabel(method));
            }
            // Synthetic local methods have no physical declaration; let the Kotlin reference fallback resolve them.
            if (source instanceof PsiFile && !(source instanceof PsiCompiledElement)) return null;
            PsiClass owner = method.getContainingClass();
            if (owner == null || owner.getQualifiedName() == null) return null;
            String signature = owner.getQualifiedName() + "#" + (method.isConstructor() ? "<init>" : method.getName())
                    + "(" + String.join(",", Arrays.stream(method.getParameterList().getParameters())
                    .map(parameter -> parameter.getType().getCanonicalText()).toList()) + ")";
            String id = "library:" + signature;
            Target target = new Target(id, methodLabel(method), null, true);
            return targets.computeIfAbsent(id, ignored -> target);
        }

        private Target sourceTarget(PsiElement source, String label) {
            String id = identity(source);
            Target existing = targets.get(id);
            if (existing != null) return existing;
            Target target = new Target(id, label, location(source), false);
            return targets.computeIfAbsent(id, ignored -> target);
        }

        private boolean projectSource(PsiElement source) {
            if (source == null || source instanceof PsiCompiledElement) return false;
            PsiFile file = source.getContainingFile();
            return file != null && !(file instanceof PsiCompiledElement) && file.getVirtualFile() != null
                    && files.containsKey(Path.of(file.getVirtualFile().getPath()).normalize());
        }

        private String identity(PsiElement source) {
            var range = source.getTextRange();
            return "source:" + path(source) + ":" + range.getStartOffset() + ":" + range.getEndOffset();
        }

        private String path(PsiElement source) {
            return environment.getRoot().relativize(Path.of(source.getContainingFile().getVirtualFile().getPath()))
                    .toString().replace('\\', '/');
        }

        private Location location(PsiElement source) {
            int offset = source.getTextRange().getStartOffset();
            int[] starts = lineStarts.get(source.getContainingFile());
            int index = Arrays.binarySearch(starts, offset);
            if (index < 0) index = -index - 2;
            return new Location(path(source), offset, index + 1, offset - starts[index] + 1);
        }
    }

    private static String methodLabel(PsiMethod method) {
        PsiClass owner = method.getContainingClass();
        String prefix = owner == null || owner.getName() == null ? "" : owner.getName() + ".";
        return prefix + method.getName() + "(" + String.join(", ", Arrays.stream(method.getParameterList().getParameters())
                .map(parameter -> parameter.getType().getPresentableText()).toList()) + ")";
    }

    private static String kotlinLabel(KtNamedFunction function) {
        KtClassOrObject owner = PsiTreeUtil.getParentOfType(function, KtClassOrObject.class);
        String prefix = owner == null || owner.getName() == null ? "" : owner.getName() + ".";
        String receiver = function.getReceiverTypeReference() == null ? "" : function.getReceiverTypeReference().getText() + ".";
        return prefix + receiver + function.getName() + "(" + String.join(", ", function.getValueParameters().stream()
                .map(parameter -> parameter.getTypeReference() == null ? "?" : parameter.getTypeReference().getText()).toList()) + ")";
    }

    private static int offset(String text, int line, int column) {
        if (line < 1 || column < 1) throw new IllegalArgumentException("Line and column must be positive");
        int start = 0;
        for (int current = 1; current < line; current++) {
            int next = text.indexOf('\n', start);
            if (next < 0) throw new IllegalArgumentException("Line is outside the selected file");
            start = next + 1;
        }
        int end = text.indexOf('\n', start);
        if (end < 0) end = text.length();
        return Math.min(start + column - 1, end);
    }

    private record Target(String id, String label, Location location, boolean library) { }
    private record CallSite(String caller, String callee, String id, Site site) { }
    private record Link(String caller, String callee) { }
    private record Step(String id, int distance) { }
}
