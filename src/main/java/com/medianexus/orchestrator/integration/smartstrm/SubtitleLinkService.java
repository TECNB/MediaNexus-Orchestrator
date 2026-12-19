package com.medianexus.orchestrator.integration.smartstrm;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Only relative, direct siblings with our content revision and original-name digest are managed. */
public final class SubtitleLinkService {
    private SubtitleLinkService() {}
    private static final Object[] LOCKS = java.util.stream.IntStream.range(0, 64)
            .mapToObj(i -> new Object()).toArray();
    private static final Pattern SUB = Pattern.compile("(?i)(?:\\.[\\p{L}\\d_-]+)*\\.(?:srt|ass|ssa|vtt|sup)$");
    private static final Pattern MANAGED = Pattern.compile("\\.rmn([0-9a-f]{16})[0-9a-f]{16}(?=\\.)");
    private static final Pattern LEGACY = Pattern.compile("(?i)^ (?:2160|1080|720|576|480|360)p(?: (?:x26[45]|H\\.?26[45]|HEVC|AVC|WEB[- .]?DL|WEBRip|BluRay|HDR10\\+?|HDR|DV|SDR))*(?=\\.)");
    private static final Pattern LABEL = Pattern.compile("(?i)(?:\\d+p|\\d+\\.\\d{1,3}Mbps|HDR10\\+?|HDR|DV|SDR)(?: (?:\\d+\\.\\d{1,3}Mbps|HDR10\\+?|HDR|DV|SDR))*");

    static boolean subtitle(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 && SUB.matcher(name.substring(dot)).matches();
    }

    public static Set<Path> reconcile(Path root, Collection<String> paths) {
        return reconcileExpected(root, paths).keySet();
    }

    public static Map<Path, List<Expected>> reconcileExpected(Path root, Collection<String> paths) {
        var changed = new LinkedHashMap<Path, List<Expected>>();
        var dirs = new LinkedHashSet<Path>();
        for (String path : paths) dirs.add(Path.of(path).getParent());
        try {
            for (Path dir : dirs) {
                if (Files.notExists(dir, NOFOLLOW_LINKS)) continue;
                Path real = dir.toRealPath();
                if (!real.startsWith(root.toRealPath()) || Files.isSymbolicLink(dir))
                    throw new IOException("字幕目录越界");
                synchronized (LOCKS[Math.floorMod(real.hashCode(), LOCKS.length)]) { reconcile(real, dir, changed); }
            }
        } catch (IOException e) { throw new IllegalStateException("字幕链接待核查", e); }
        return changed;
    }

    private static String digest(String name, Path body) throws IOException {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            hash.update(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (body != null) try (InputStream in = Files.newInputStream(body, NOFOLLOW_LINKS)) {
                in.transferTo(new java.security.DigestOutputStream(OutputStream.nullOutputStream(), hash));
            }
            return HexFormat.of().formatHex(hash.digest(), 0, 8);
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public record Expected(Path pointer, Path track, Path original) {}

    public static String sharedStem(Path pointer) {
        String name = pointer.getFileName().toString();
        String stem = name.substring(0, name.lastIndexOf('.'));
        int split = stem.lastIndexOf(" - ");
        return split > 0 && LABEL.matcher(stem.substring(split + 3)).matches()
                ? stem.substring(0, split) : stem;
    }

    /** 只接受本目录内由当前原件和内容修订推导出的链接。 */
    public static Map<Path, Path> linkedOriginals(Path dir) throws IOException {
        var originals = new HashMap<Path, Path>();
        for (var entry : plan(dir, new HashMap<>(), null)) {
            Path link = entry.track();
            if (Files.isSymbolicLink(link) && Files.readSymbolicLink(link).equals(entry.original().getFileName()))
                originals.put(link, entry.original());
        }
        return originals;
    }

    /** 手动补充只维护本次选中的播放源，不能借机清理同目录的其他字幕。 */
    public static Map<Path, List<Expected>> syncOriginals(Path dir, Map<Path, Set<Path>> pointers) throws IOException {
        if (!dir.toRealPath().equals(dir)) throw new IOException("字幕目录已变化");
        synchronized (LOCKS[Math.floorMod(dir.hashCode(), LOCKS.length)]) {
            var changed = new LinkedHashMap<Path, List<Expected>>();
            var stale = new HashMap<Path, Path>();
            var selected = new ArrayList<Expected>();
            for (var entry : plan(dir, stale, null)) {
                if (pointers.getOrDefault(entry.original(), Set.of()).contains(entry.pointer())) selected.add(entry);
                else stale.remove(entry.track());
            }
            stale.entrySet().removeIf(e -> !pointers.containsKey(dir.resolve(e.getValue())));
            apply(dir, selected, stale, changed);
            return changed;
        }
    }

    public static List<Expected> expected(Path pointer) throws IOException {
        var dir = pointer.getParent();
        if (!Files.isRegularFile(pointer, NOFOLLOW_LINKS) || Files.isSymbolicLink(dir))
            throw new IOException("字幕所属播放入口不可读");
        return plan(dir, new HashMap<>(), pointer).stream().filter(e -> e.pointer().equals(pointer)).toList();
    }

    private static List<Expected> plan(Path dir, Map<Path, Path> stale, Path pointer) throws IOException {
        var expected = new ArrayList<Expected>();
        var groups = new TreeMap<String, List<String>>();
        var originals = new TreeSet<String>();

        try (var children = Files.newDirectoryStream(dir)) {
            for (Path file : children) {
                String name = file.getFileName().toString();
                var attrs = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() && subtitle(name)) {
                    var marker = MANAGED.matcher(name);
                    if (!marker.find()) continue;
                    Path dest = Files.readSymbolicLink(file);
                    if (dest.isAbsolute() || dest.getNameCount() != 1 || !subtitle(dest.toString())
                            || !marker.group(1).equals(digest(dest.toString(), null))) throw new IOException("字幕链接归属异常");
                    if (Files.isSymbolicLink(dir.resolve(dest))) throw new IOException("字幕原件为链接");
                    stale.put(file, dest);
                }
                if (!attrs.isRegularFile()) continue;
                if (subtitle(name)) originals.add(name);
                if (!name.endsWith(".strm") || pointer != null && !file.equals(pointer)) continue;
                if (attrs.size() == 0) throw new IOException("指针未完成");
                String stem = name.substring(0, name.length() - 5);
                String base = sharedStem(file);
                if (!base.equals(stem)) groups.computeIfAbsent(base, k -> new ArrayList<>()).add(stem);
            }
        }
        for (var group : groups.entrySet()) {
            String base = group.getKey();
            var shared = new HashMap<String, List<Path>>();
            for (String original : originals) {
                if (!original.startsWith(base)) continue;
                String suffix = original.substring(base.length());
                suffix = LEGACY.matcher(suffix).replaceFirst("");
                if (suffix.startsWith(" - ")) {
                    int dot = suffix.lastIndexOf('.', suffix.toLowerCase(Locale.ROOT).indexOf("mbps"));
                    int start = suffix.indexOf('.', Math.max(0, dot + 1));
                    if (start < 0 || !LABEL.matcher(suffix.substring(3, start)).matches()) continue;
                    suffix = suffix.substring(start);
                }
                if (!SUB.matcher(suffix).matches()) continue;
                if (!group.getValue().contains(original.substring(0, original.length() - suffix.length()))) {
                    var peers = shared.computeIfAbsent(suffix, ignored -> new ArrayList<>());
                    boolean duplicate = false;
                    for (Path peer : peers) {
                        if (Files.mismatch(peer, dir.resolve(original)) == -1) { duplicate = true; break; }
                    }
                    if (duplicate) continue;
                    peers.add(dir.resolve(original));
                }
                String revision = ".rmn" + digest(original, null) + digest(original, dir.resolve(original));
                for (String stem : group.getValue()) {
                    Path body = dir.resolve(original);
                    Path track = original.equals(stem + suffix) ? body : dir.resolve(stem + revision + suffix);
                    expected.add(new Expected(dir.resolve(stem + ".strm"), track, body));
                }
            }
        }
        return expected;
    }

    /** 原任务复验只能补齐冻结指针的链接，不清理同目录其他任务的链接。 */
    public static void restoreLinks(Path root, Path pointer) throws IOException {
        Path dir = pointer.getParent().toRealPath();
        if (!dir.startsWith(root.toRealPath())) throw new IOException("字幕目录越界");
        synchronized (LOCKS[Math.floorMod(dir.hashCode(), LOCKS.length)]) {
            for (var entry : expected(pointer)) {
                Path link = entry.track();
                if (link.equals(entry.original())) continue;
                Path target = entry.original().getFileName();
                if (Files.notExists(link, NOFOLLOW_LINKS)) Files.createSymbolicLink(link, target);
                if (!Files.readSymbolicLink(link).equals(target) || !Files.isReadable(link))
                    throw new IOException("共享字幕链接待核查");
            }
        }
    }

    private static void reconcile(Path dir, Path alias, Map<Path, List<Expected>> changed) throws IOException {
        var stale = new HashMap<Path, Path>();
        apply(alias, plan(dir, stale, null), stale, changed);
    }

    private static void apply(Path alias, List<Expected> entries, Map<Path, Path> stale,
                              Map<Path, List<Expected>> changed) throws IOException {
        for (var entry : entries) {
            Path link = entry.track();
            Path target = entry.original().getFileName();
            if (!entry.original().equals(link)) {
                if (!target.equals(stale.remove(link))) Files.createSymbolicLink(link, target);
                if (!Files.readSymbolicLink(link).equals(target)) throw new IOException("字幕链接指向异常");
            }
            if (!Files.isRegularFile(entry.original(), NOFOLLOW_LINKS) || !Files.isReadable(link))
                throw new IOException("字幕不可读");
            Path pointer = alias.resolve(entry.pointer().getFileName());
            changed.computeIfAbsent(pointer, ignored -> new ArrayList<>()).add(new Expected(pointer,
                    alias.resolve(link.getFileName()), alias.resolve(target)));
        }
        for (var link : stale.entrySet())
            if (Files.readSymbolicLink(link.getKey()).equals(link.getValue())) Files.delete(link.getKey());
    }
}
