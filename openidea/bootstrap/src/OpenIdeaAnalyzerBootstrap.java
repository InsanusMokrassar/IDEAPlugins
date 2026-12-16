import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

/** Installs the plugin's embedded jars, then invokes the analyzer in this same JVM. */
public final class OpenIdeaAnalyzerBootstrap {
    private static final long CHUNK_BYTES = 4L << 20;
    private static final long MAX_ARCHIVE_BYTES = 160L << 20;
    private static final long MAX_EXTRACTED_BYTES = 512L << 20;
    private static final long MAX_ENTRY_BYTES = 256L << 20;
    private static final int MAX_ENTRIES = 4096;
    private static final String RETRY = "OPENIDEA_BUNDLE_RETRY:";

    private OpenIdeaAnalyzerBootstrap() {}

    public static void main(String[] args) {
        List<Path> jars;
        try {
            if (args.length < 4 || !args[1].matches("[0-9a-f]{64}")) {
                throw new IOException("Invalid bundled analyzer arguments.");
            }
            Path cache = Path.of(args[0]).toAbsolutePath().normalize();
            if (!Path.of(args[0]).isAbsolute()
                    || !cache.getFileName().toString().equals("analyzer-" + args[1])) {
                throw new IOException("Invalid private analyzer cache path.");
            }
            int count = Integer.parseInt(args[2]);
            if (count < 1 || count > MAX_ARCHIVE_BYTES / CHUNK_BYTES) {
                throw new IOException("Invalid bundled analyzer chunk count.");
            }
            Path lock = cache.resolveSibling(cache.getFileName() + ".lock");
            try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    FileLock ignored = channel.lock()) {
                Map<String, String> manifest = scan(cache, args[1], count, null);
                if (!validCache(cache, args[1], manifest)) {
                    Path staging = cache.resolveSibling(cache.getFileName() + ".extracting");
                    deleteTree(staging);
                    Files.createDirectory(staging);
                    try {
                        Map<String, String> extracted = scan(cache, args[1], count, staging);
                        if (!manifest.equals(extracted)) {
                            throw new IOException(RETRY + " Bundled analyzer changed during extraction.");
                        }
                        Files.writeString(staging.resolve(".ready"), args[1], StandardOpenOption.CREATE_NEW);
                        deleteTree(cache);
                        try {
                            Files.move(staging, cache, StandardCopyOption.ATOMIC_MOVE);
                        } catch (AtomicMoveNotSupportedException ignoredMove) {
                            Files.move(staging, cache);
                        }
                    } finally {
                        deleteTree(staging);
                    }
                }
                jars = manifest.keySet().stream().map(cache::resolve).toList();
            }
        } catch (Exception error) {
            String message = error.getMessage();
            System.err.println(message == null ? error.toString() : message);
            System.exit(message != null && message.startsWith(RETRY) ? 86 : 1);
            return;
        }

        // The executable remains the Java binary OpenIDEA approved for this project.
        try {
            URL[] urls = new URL[jars.size()];
            for (int index = 0; index < jars.size(); index++) {
                urls[index] = jars.get(index).toUri().toURL();
            }
            try (URLClassLoader loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
                Thread.currentThread().setContextClassLoader(loader);
                System.setProperty("java.class.path", String.join(java.io.File.pathSeparator,
                        jars.stream().map(Path::toString).toList()));
                var main = Class.forName(args[3], true, loader).getMethod("main", String[].class);
                if (!Modifier.isStatic(main.getModifiers())) {
                    throw new IOException("Analyzer main method is not static.");
                }
                main.invoke(null, (Object) Arrays.copyOfRange(args, 4, args.length));
            }
        } catch (Throwable error) {
            Throwable cause = error instanceof InvocationTargetException ? error.getCause() : error;
            cause.printStackTrace(System.err);
            System.exit(1);
        }
    }

    /** Each scan hashes the entire archive, including the central directory, without joining parts in RAM. */
    private static Map<String, String> scan(Path cache, String expected, int count, Path destination)
            throws IOException {
        try {
            return scanEntries(cache, expected, count, destination);
        } catch (IOException error) {
            if (error.getMessage() != null && error.getMessage().startsWith(RETRY)) throw error;
            // A damaged entry name can fail validation before the digest is complete. Distinguish
            // corrupt cache bytes (repairable) from an authenticated but invalid package (reject).
            MessageDigest digest = digest();
            byte[] buffer = new byte[64 << 10];
            try (InputStream input = parts(cache, count)) {
                int read;
                while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(expected)) {
                throw new IOException(RETRY + " Bundled analyzer checksum mismatch; rebuilding its private cache.", error);
            }
            throw error;
        }
    }

    private static Map<String, String> scanEntries(Path cache, String expected, int count, Path destination)
            throws IOException {
        MessageDigest archiveDigest = digest();
        Map<String, String> manifest = new TreeMap<>();
        Set<String> names = new HashSet<>();
        byte[] buffer = new byte[64 << 10];
        long total = 0;
        int entries = 0;
        try (DigestInputStream input = new DigestInputStream(parts(cache, count), archiveDigest);
                ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (++entries > MAX_ENTRIES || !names.add(name)) {
                    throw new IOException("Bundled analyzer has too many or duplicate ZIP entries.");
                }
                if (entry.isDirectory() && name.equals("lib/")) {
                    zip.closeEntry();
                    continue;
                }
                if (!safeJar(name) || entry.isDirectory()) {
                    throw new IOException("Unsafe bundled analyzer ZIP path: " + name);
                }
                MessageDigest fileDigest = digest();
                long size = 0;
                OutputStream output = OutputStream.nullOutputStream();
                if (destination != null) {
                    Path file = destination.resolve(name);
                    Files.createDirectories(file.getParent());
                    output = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                }
                try (OutputStream target = output) {
                    int read;
                    while ((read = zip.read(buffer)) != -1) {
                        size += read;
                        total += read;
                        if (size > MAX_ENTRY_BYTES || total > MAX_EXTRACTED_BYTES) {
                            throw new IOException("Bundled analyzer exceeds the extracted size limit.");
                        }
                        fileDigest.update(buffer, 0, read);
                        target.write(buffer, 0, read);
                    }
                }
                manifest.put(name, size + ":" + HexFormat.of().formatHex(fileDigest.digest()));
                zip.closeEntry();
            }
            // ZipInputStream stops at the central directory; digest its remaining bytes too.
            while (input.read(buffer) != -1) { }
        } catch (ZipException error) {
            throw new IOException(RETRY + " Bundled analyzer ZIP data is corrupt: " + error.getMessage(), error);
        }
        if (!HexFormat.of().formatHex(archiveDigest.digest()).equals(expected)) {
            throw new IOException(RETRY + " Bundled analyzer checksum mismatch; rebuilding its private cache.");
        }
        if (manifest.isEmpty()) {
            throw new IOException("Bundled analyzer contains no lib/*.jar files.");
        }
        return manifest;
    }

    private static boolean safeJar(String name) {
        if (!name.startsWith("lib/") || !name.endsWith(".jar")) return false;
        String leaf = name.substring(4);
        return !leaf.isEmpty() && !leaf.contains("/") && !leaf.contains("\\") && !leaf.contains(":")
                && !leaf.equals(".") && !leaf.equals("..")
                && leaf.chars().noneMatch(character -> character < 32 || character == 127);
    }

    private static InputStream parts(Path cache, int count) throws IOException {
        List<InputStream> streams = new ArrayList<>();
        try {
            for (int index = 0; index < count; index++) {
                Path part = cache.resolveSibling(cache.getFileName()
                        + String.format(Locale.ROOT, ".part-%04d", index));
                if (!Files.isRegularFile(part, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException(RETRY + " Bundled analyzer chunk is missing.");
                }
                long size = Files.size(part);
                if (size < 1 || size > CHUNK_BYTES || (index < count - 1 && size != CHUNK_BYTES)) {
                    throw new IOException(RETRY + " Bundled analyzer chunk has an invalid size.");
                }
                streams.add(Files.newInputStream(part, LinkOption.NOFOLLOW_LINKS));
            }
            return new SequenceInputStream(Collections.enumeration(streams));
        } catch (IOException error) {
            for (InputStream stream : streams) {
                try { stream.close(); } catch (IOException closeError) { error.addSuppressed(closeError); }
            }
            throw error;
        }
    }

    private static boolean validCache(Path cache, String expected, Map<String, String> manifest) {
        try {
            if (!Files.isDirectory(cache, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(cache.resolve(".ready"), LinkOption.NOFOLLOW_LINKS)
                    || !Files.readString(cache.resolve(".ready")).equals(expected)) return false;
            for (Map.Entry<String, String> entry : manifest.entrySet()) {
                Path file = cache.resolve(entry.getKey());
                if (!Files.isDirectory(file.getParent(), LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
                MessageDigest digest = digest();
                long size = 0;
                byte[] buffer = new byte[64 << 10];
                try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        size += read;
                        if (size > MAX_ENTRY_BYTES) return false;
                        digest.update(buffer, 0, read);
                    }
                }
                if (!entry.getValue().equals(size + ":" + HexFormat.of().formatHex(digest.digest()))) return false;
            }
            return true;
        } catch (IOException error) {
            return false;
        }
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Java does not provide SHA-256", impossible);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        // Files.walk does not follow links. A corrupt cache link is deleted, never traversed.
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
