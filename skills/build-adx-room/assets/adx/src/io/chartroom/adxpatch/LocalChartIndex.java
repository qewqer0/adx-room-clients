package io.chartroom.adxpatch;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.regex.Pattern;

final class LocalChartIndex {
    // Keep the last duplicate check and the installation in one operation across import paths.
    static final Object INSTALL = new Object();
    private static final Pattern TRACK = Pattern.compile("track\\.(mp3|ogg|wav|aac|opus)");

    private static long revision;

    static void libraryChanged() {
        synchronized (INSTALL) { revision++; }
    }

    // A batch needs only the lengths of existing charts. Hash matching candidates on demand.
    static final class Batch {
        private final Map<Long, List<File>> bySize = new HashMap<>();
        private long indexedRevision = -1;

        private void collect(File folder, int depth) throws IOException {
            RoomClient.checkCancelled();
            File[] files = folder.listFiles();
            if (files == null) return;
            for (File file : files) {
                if (depth > 0 && file.getName().equalsIgnoreCase("maidata.txt") && file.isFile()) {
                    bySize.computeIfAbsent(file.length(), ignored -> new ArrayList<>()).add(folder);
                } else if (depth < 20 && !file.isHidden() && file.isDirectory() && canonical(file)) {
                    collect(file, depth + 1);
                }
            }
        }

        /** Build a length index once per batch. Read audio only after the chart matches. */
        boolean contains(File levels, String wanted, long textBytes, long musicBytes,
                java.util.concurrent.atomic.AtomicBoolean stop) throws Exception {
            List<File> snapshot;
            synchronized (INSTALL) {
                if (indexedRevision != revision) {
                    bySize.clear();
                    collect(levels, 0);
                    indexedRevision = revision;
                }
                List<File> folders = bySize.get(textBytes);
                if (folders == null) return false;
                snapshot = new ArrayList<>(folders);
            }
            for (File folder : snapshot) {
                RoomClient.checkCancelled();
                if (stop.get()) return false;
                if (!canonical(folder)) continue;
                Core core = Core.read(folder.listFiles());
                if (core == null || core.track.length() != musicBytes || core.chart.length() != textBytes) continue;
                try {
                    if (wanted.startsWith(RoomClient.hex(core.chartHash()) + ":")
                            && wanted.endsWith(":" + RoomClient.hex(core.trackHash()))) return true;
                } catch (InterruptedIOException cancelled) {
                    throw cancelled;
                } catch (IOException unavailable) {
                    // Ignore a local import which has been moved or removed during the scan.
                }
            }
            return false;
        }

        File install(File levels, File staged, File destination) throws Exception {
            Core incoming = Core.read(staged.listFiles());
            if (incoming == null) throw new IOException("谱面或音乐文件不完整");
            long size = incoming.chart.length();
            synchronized (INSTALL) {
                if (indexedRevision != revision) {
                    bySize.clear();
                    collect(levels, 0);
                    indexedRevision = revision;
                }
                List<File> candidates = bySize.computeIfAbsent(size, ignored -> new ArrayList<>());
                for (File candidate : candidates) {
                    if (canonical(candidate) && matches(incoming, candidate.listFiles())) return candidate;
                }
                if (!destination.equals(destination.getCanonicalFile()) || destination.exists()
                        || !staged.renameTo(destination)) throw new IOException("无法将谱面放入曲库");
                candidates.add(destination);
                indexedRevision = ++revision;
                return destination;
            }
        }
    }

    static File find(File levels, File incoming, File preferred) throws Exception {
        Core candidate = Core.read(incoming.getCanonicalFile().listFiles());
        if (candidate == null || !levels.isDirectory()) return null;
        if (preferred != null && preferred.equals(preferred.getCanonicalFile())
                && matches(candidate, preferred.listFiles())) return preferred;
        return find(levels, candidate, 0);
    }

    // Reuse across room IDs, changed covers, difficulty switches and ZIP repacks.
    // Cache positive locations only, and re-hash the actual files before each hit.
    private static final Map<String,File> locations = new java.util.LinkedHashMap<String,File>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,File> eldest) { return size() > 512; }
    };

    static File findIdentity(File folder, String identity) throws Exception {
        if (!identity.matches("[a-f0-9]{64}:[a-f0-9]{64}")) return null;
        File root = folder.getCanonicalFile();
        File hint;
        synchronized (locations) { hint = locations.get(identity); }
        if (hint != null && hint.getPath().startsWith(root.getPath() + File.separator)
                && canonical(hint) && matchesIdentity(hint.listFiles(), identity)) return hint;
        File found = search(root, identity, 0);
        if (found != null) synchronized (locations) { locations.put(identity, found); }
        return found;
    }

    private static boolean matchesIdentity(File[] entries, String identity) throws Exception {
        Core core = Core.read(entries);
        try {
            return core != null && identity.startsWith(RoomClient.hex(core.chartHash()) + ":")
                    && identity.endsWith(":" + RoomClient.hex(core.trackHash()));
        } catch (InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException moved) {
            return false;
        }
    }

    private static File search(File folder, String identity, int depth) throws Exception {
        RoomClient.checkCancelled();
        File[] entries = folder.listFiles();
        if (entries == null) return null;
        if (depth > 0 && matchesIdentity(entries, identity)) return folder;
        if (depth < 20) for (File child : entries) {
            if (child.isDirectory() && !child.isHidden() && canonical(child)) {
                File match = search(child, identity, depth + 1);
                if (match != null) return match;
            }
        }
        return null;
    }

    static String identity(File folder) throws Exception {
        Core core = Core.read(folder.getCanonicalFile().listFiles());
        return core == null ? "" : RoomClient.hex(core.chartHash()) + ":" + RoomClient.hex(core.trackHash());
    }

    private static File find(File folder, Core candidate, int depth) throws Exception {
        RoomClient.checkCancelled();
        File[] entries = folder.listFiles();
        if (entries == null) return null;
        if (depth > 0 && matches(candidate, entries)) return folder;
        if (depth == 20) return null;
        Arrays.sort(entries);
        for (File child : entries) {
            if (!child.getName().startsWith(".") && child.isDirectory() && canonical(child)) {
                File existing = find(child, candidate, depth + 1);
                if (existing != null) return existing;
            }
        }
        return null;
    }

    private static boolean matches(Core candidate, File[] entries) throws Exception {
        Core existing = Core.read(entries);
        if (existing == null || candidate.chart.length() != existing.chart.length()
                || candidate.track.length() != existing.track.length()) return false;
        try {
            return MessageDigest.isEqual(candidate.chartHash(), existing.chartHash())
                    && MessageDigest.isEqual(candidate.trackHash(), existing.trackHash());
        } catch (InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException unavailable) {
            return false;
        }
    }

    private static boolean canonical(File file) {
        try { return file.equals(file.getCanonicalFile()); }
        catch (IOException unavailable) { return false; }
    }

    private static final class Core {
        final File chart, track;
        private byte[] chartHash, trackHash;

        Core(File chart, File track) {
            this.chart = chart;
            this.track = track;
        }

        static Core read(File[] files) {
            if (files == null) return null;
            File chart = null;
            File track = null;
            for (File file : files) {
                String name = file.getName().toLowerCase(Locale.ROOT);
                boolean isChart = "maidata.txt".equals(name);
                boolean isTrack = !isChart && TRACK.matcher(name).matches();
                if ((!isChart && !isTrack) || !file.isFile()) continue;
                if (file.length() == 0 || !canonical(file)) return null;
                if (isChart) {
                    if (chart != null) return null;
                    chart = file;
                } else {
                    if (track != null) return null;
                    track = file;
                }
            }
            return chart == null || track == null ? null : new Core(chart, track);
        }

        byte[] chartHash() throws Exception {
            if (chartHash == null) chartHash = OriginalChartPackage.digest(chart);
            return chartHash;
        }

        byte[] trackHash() throws Exception {
            if (trackHash == null) trackHash = OriginalChartPackage.digest(track);
            return trackHash;
        }
    }
}
