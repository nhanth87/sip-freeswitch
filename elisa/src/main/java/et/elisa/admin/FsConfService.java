package et.elisa.admin;

import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;


/**
 * Path-jailed FreeSWITCH conf editor (grill G13c: freeswitch/conf only).
 */
@ApplicationScoped
public class FsConfService {

    private static final Logger LOG = LogManager.getLogger(FsConfService.class);
    private static final long MAX_FILE_BYTES = 512 * 1024;

    private final Path confRoot;
    private final RootSource confRootSource;
    private final String hardRestartCmd;

    /** Where {@link #confRoot} came from, so the console can say what it is editing. */
    public enum RootSource {
        CONFIGURED("sf.fs.conf-dir"),
        APP_HOME("APP_HOME"),
        WORKING_DIR("working directory");

        public final String label;

        RootSource(String label) {
            this.label = label;
        }
    }

    public FsConfService(
            @ConfigProperty(name = "sf.fs.conf-dir") Optional<String> confDir,
            @ConfigProperty(name = "sf.fs.hard-restart-cmd", defaultValue = "") String hardRestartCmd) {
        Resolved root = resolveConfRoot(confDir.orElse(null));
        this.confRoot = root.path();
        this.confRootSource = root.source();
        this.hardRestartCmd = hardRestartCmd == null ? "" : hardRestartCmd.trim();
    }

    public Path confRoot() {
        return confRoot;
    }

    public RootSource confRootSource() {
        return confRootSource;
    }

    public boolean confRootExists() {
        return Files.isDirectory(confRoot);
    }

    /**
     * S12: the editor may only touch a tree FreeSWITCH actually reads. A packaged
     * runtime that points {@code sf.fs.conf-dir} at the HTML directory would save
     * files into the Elisa container while the toast says "Saved".
     */
    public boolean confRootIsFsTree() {
        return Files.isDirectory(confRoot)
                && (Files.isRegularFile(confRoot.resolve("freeswitch.xml"))
                    || Files.isDirectory(confRoot.resolve("autoload_configs"))
                    || Files.isDirectory(confRoot.resolve("sip_profiles")));
    }

    private void requireFsTree() throws IOException {
        if (!confRootIsFsTree()) {
            throw new IOException("Not a FreeSWITCH conf tree: " + confRoot + " (from "
                    + confRootSource.label + "). Edits here would never reach FreeSWITCH;"
                    + " point sf.fs.conf-dir at the tree the FS node reads.");
        }
    }

    public List<Map<String, String>> list(String relative) throws IOException {
        requireFsTree();
        Path dir = resolveUnderConf(relative, true);
        if (!Files.isDirectory(dir)) {
            throw new IOException("Not a directory: " + relative);
        }
        List<Map<String, String>> out = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .forEach(p -> {
                        Map<String, String> row = new LinkedHashMap<>();
                        row.put("name", p.getFileName().toString());
                        row.put("path", relativize(p));
                        row.put("type", Files.isDirectory(p) ? "dir" : "file");
                        out.add(row);
                    });
        }
        return out;
    }

    public String readFile(String relative) throws IOException {
        requireFsTree();
        Path file = resolveUnderConf(relative, false);
        if (!Files.isRegularFile(file)) {
            throw new IOException("Not a file: " + relative);
        }
        long size = Files.size(file);
        if (size > MAX_FILE_BYTES) {
            throw new IOException("File too large (max " + MAX_FILE_BYTES + " bytes)");
        }
        if (!isTextish(file)) {
            throw new IOException("Binary or unsupported file type");
        }
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    public void writeFile(String relative, String content) throws IOException {
        requireFsTree();
        Path file = resolveUnderConf(relative, false);
        if (content == null) {
            content = "";
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IOException("Content too large (max " + MAX_FILE_BYTES + " bytes)");
        }
        Path parent = file.getParent();
        if (parent != null && !Files.isDirectory(parent)) {
            if (!parent.startsWith(confRoot) && !parent.equals(confRoot)) {
                throw new IOException("Path escapes conf jail");
            }
            Files.createDirectories(parent);
        }
        if (Files.exists(file) && !Files.isRegularFile(file)) {
            throw new IOException("Target is not a file");
        }
        Files.writeString(file, content, StandardCharsets.UTF_8);
        LOG.info("fs_conf_write path={} bytes={} at={}", relativize(file), bytes.length, Instant.now());
    }

    public void mkdir(String relative) throws IOException {
        requireFsTree();
        Path dir = resolveUnderConf(relative, false);
        if (Files.exists(dir)) {
            throw new IOException("Already exists: " + relative);
        }
        Files.createDirectories(dir);
        LOG.info("fs_conf_mkdir path={}", relativize(dir));
    }

    public Map<String, Object> hardRestart() throws IOException, InterruptedException {
        if (hardRestartCmd.isBlank()) {
            return Map.of(
                    "ok", false,
                    "message", "sf.fs.hard-restart-cmd is not configured");
        }
        ProcessBuilder pb = new ProcessBuilder("bash", "-lc", hardRestartCmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        boolean finished = p.waitFor(120, TimeUnit.SECONDS);
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!finished) {
            p.destroyForcibly();
            return Map.of("ok", false, "message", "Hard restart timed out", "output", truncate(out, 2000));
        }
        int code = p.exitValue();
        LOG.warn("fs_hard_restart exit={} cmd={}", code, hardRestartCmd);
        return Map.of(
                "ok", code == 0,
                "message", code == 0 ? "Hard restart completed" : "Hard restart failed exit=" + code,
                "output", truncate(out, 2000),
                "exitCode", code);
    }

    Path resolveUnderConf(String relative, boolean allowMissingLeaf) throws IOException {
        String rel = relative == null || relative.isBlank() ? "." : relative.trim();
        if (rel.startsWith("/") || rel.contains("..") || rel.contains("\\")) {
            throw new IOException("Invalid path");
        }
        Path resolved = confRoot.resolve(rel).normalize();
        if (!resolved.startsWith(confRoot)) {
            throw new IOException("Path escapes conf jail");
        }
        // S16: the lexical check above cannot see a symlink, while read/write/list follow
        // one. Resolve the real path of the deepest existing element and compare it with
        // the real conf root before any file operation.
        if (Files.exists(confRoot)) {
            Path realRoot = confRoot.toRealPath();
            Path probe = resolved;
            while (probe != null && !Files.exists(probe, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                probe = probe.getParent();
            }
            if (probe == null) {
                throw new IOException("Path escapes conf jail");
            }
            Path real;
            try {
                real = probe.toRealPath();
            } catch (IOException dangling) {
                throw new IOException("Path escapes conf jail (dangling symlink)");
            }
            if (!real.startsWith(realRoot)) {
                throw new IOException("Path escapes conf jail (symlink)");
            }
        }
        return resolved;
    }

    private String relativize(Path p) {
        return confRoot.relativize(p).toString().replace('\\', '/');
    }

    private static boolean isTextish(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".xml")
                || name.endsWith(".conf")
                || name.endsWith(".cfg")
                || name.endsWith(".txt")
                || name.endsWith(".md")
                || name.endsWith(".json")
                || name.endsWith(".csv")
                || name.endsWith(".tpl")
                || name.endsWith(".noload")
                || !name.contains(".");
    }

    private record Resolved(Path path, RootSource source) {
    }

    private static Resolved resolveConfRoot(String confDir) {
        if (confDir != null && !confDir.isBlank()) {
            return new Resolved(Path.of(confDir).toAbsolutePath().normalize(), RootSource.CONFIGURED);
        }
        String appHome = System.getenv("APP_HOME");
        List<Path> candidates = new ArrayList<>();
        if (appHome != null) {
            candidates.add(Path.of(appHome, "freeswitch", "conf"));
            candidates.add(Path.of(appHome, "..", "freeswitch", "conf"));
        }
        candidates.add(Path.of("freeswitch/conf"));
        candidates.add(Path.of("../freeswitch/conf"));
        for (Path c : candidates) {
            Path n = c.toAbsolutePath().normalize();
            if (Files.isDirectory(n)) {
                return new Resolved(n, appHome != null && n.startsWith(Path.of(appHome).toAbsolutePath().normalize())
                        ? RootSource.APP_HOME : RootSource.WORKING_DIR);
            }
        }
        return new Resolved(Path.of("freeswitch/conf").toAbsolutePath().normalize(), RootSource.WORKING_DIR);
    }

    private static String truncate(String s, int n) {
        if (s == null) {
            return "";
        }
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    public Optional<String> parentPath(String relative) {
        if (relative == null || relative.isBlank() || ".".equals(relative)) {
            return Optional.empty();
        }
        Path p = Path.of(relative).normalize();
        Path parent = p.getParent();
        if (parent == null) {
            return Optional.of("");
        }
        return Optional.of(parent.toString().replace('\\', '/'));
    }
}
