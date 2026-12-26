package tv.dumbtv.home;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/**
 * The titles the hero banner rotates through. They come from {@code library/library.conf}
 * next to home.conf, pushed over adb with the artwork beside it, one title per line:
 *
 * <pre>
 * image | title | package | deep link (optional) | key=value extras (optional)
 * stranger-things.jpg | Stranger Things | com.netflix.ninja | https://www.netflix.com/title/80057281 | source=30
 * </pre>
 *
 * The launcher has no internet permission, so nothing here is downloaded.
 */
final class Library {
    static final String DIR = Config.LIBRARY_DIR;
    static final String FILE = Config.LIBRARY_FILE;
    static final long HIDE_AFTER_MS = 7L * 86_400_000L;

    static final class Entry {
        final String image, title, pkg, uri;
        final Map<String, String> extras;
        final long hideAfterMs;
        final boolean pinned;
        File file;
        CharSequence appLabel;

        Entry(String image, String title, String pkg, String uri, Map<String, String> extras) {
            this(image, title, pkg, uri, extras, HIDE_AFTER_MS, false);
        }

        Entry(String image, String title, String pkg, String uri, Map<String, String> extras,
                long hideAfterMs, boolean pinned) {
            this.image = image;
            this.title = title;
            this.pkg = pkg;
            this.uri = uri;
            this.extras = extras;
            this.hideAfterMs = hideAfterMs > 0 ? hideAfterMs : HIDE_AFTER_MS;
            this.pinned = pinned;
        }

        /** Same title, same picture on disk: nothing to reload. */
        String key() {
            return image + "|" + title + "|" + pkg + "|" + uri + "|" + extras + "|" + hideAfterMs
                    + "|" + pinned + (file == null ? "" : "|" + file.lastModified());
        }
    }

    private Library() {}

    /** Pure parsing, so it can be checked on a computer without Android. */
    static List<Entry> parse(List<String> lines) {
        List<Entry> out = new ArrayList<>();
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] f = line.split("\\|", -1);
            if (f.length < 3) continue;
            String image = f[0].trim(), title = f[1].trim(), pkg = f[2].trim();
            if (image.isEmpty() || pkg.isEmpty() || image.contains("/") || image.contains("..")) continue;
            String uri = f.length > 3 ? f[3].trim() : "";
            Map<String, String> extras = new LinkedHashMap<>();
            long hideAfterMs = HIDE_AFTER_MS;
            boolean pinned = false;
            if (f.length > 4) {
                for (String kv : f[4].split(",")) {
                    int eq = kv.indexOf('=');
                    if (eq <= 0) continue;
                    String k = kv.substring(0, eq).trim();
                    String v = kv.substring(eq + 1).trim();
                    if ("_hide_min".equals(k)) {
                        try {
                            long mins = Long.parseLong(v);
                            if (mins > 0) hideAfterMs = mins * 60_000L;
                        } catch (NumberFormatException ignored) {
                            // keep default 7 days
                        }
                    } else if ("_pin".equals(k)) {
                        pinned = "1".equals(v) || "true".equalsIgnoreCase(v);
                    } else if (!k.startsWith("_")) {
                        extras.put(k, v);
                    }
                }
            }
            out.add(new Entry(image, title.isEmpty() ? image : title, pkg, uri, extras, hideAfterMs, pinned));
        }
        return out;
    }

    /** Stable key matching a recommendation across daily re-syncs. */
    static String clickKey(String pkg, String title) {
        String p = pkg == null ? "" : pkg.trim().toLowerCase(Locale.ROOT);
        String t = title == null ? "" : title.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        return p + "|" + t;
    }

    /** True once a clicked title has lived past the default 1-week grace window. */
    static boolean isExpired(Long clickedAt, long now) {
        return isExpired(clickedAt, now, HIDE_AFTER_MS);
    }

    /** True once a clicked title has lived past its configured grace window. */
    static boolean isExpired(Long clickedAt, long now, long hideAfterMs) {
        long limit = hideAfterMs > 0 ? hideAfterMs : HIDE_AFTER_MS;
        return clickedAt != null && clickedAt > 0 && (now - clickedAt) >= limit;
    }

    /** Parses key=epochMs lines, keeping the earliest timestamp per key. */
    static Map<String, Long> parseClicks(List<String> lines) {
        Map<String, Long> out = new TreeMap<>();
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.lastIndexOf('=');
            if (eq <= 0) continue;
            String k = line.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            if (k.isEmpty()) continue;
            try {
                long ts = Long.parseLong(line.substring(eq + 1).trim());
                if (ts <= 0) continue;
                Long prev = out.get(k);
                if (prev == null || ts < prev) out.put(k, ts);
            } catch (NumberFormatException ignored) {
                // skip malformed timestamps
            }
        }
        return out;
    }

    private static Map<String, Long> loadClicks(Config cfg) {
        File f = cfg.libraryClicksFile();
        if (f == null || !f.isFile()) return new TreeMap<>();
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) lines.add(line);
        } catch (IOException e) {
            return new TreeMap<>();
        }
        return parseClicks(lines);
    }

    /** Records the first click time for an entry; later clicks do not reset the 7-day clock. */
    static void recordClick(Config cfg, Entry e, long now) {
        if (cfg == null || e == null || now <= 0) return;
        File f = cfg.libraryClicksFile();
        if (f == null) return;
        String key = clickKey(e.pkg, e.title);
        Map<String, Long> clicks = loadClicks(cfg);
        if (clicks.containsKey(key)) return;
        clicks.put(key, now);
        File parent = f.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(parent, f.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            w.write("# library banner first-click timestamps (epoch ms); titles hide 7 days after click\n");
            for (Map.Entry<String, Long> kv : clicks.entrySet()) {
                w.write(kv.getKey());
                w.write('=');
                w.write(Long.toString(kv.getValue()));
                w.write('\n');
            }
        } catch (IOException ignored) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(f)) {
            if (f.delete()) tmp.renameTo(f);
            else tmp.delete();
        }
    }

    /**
     * Picks up to {@code maxVisible} entries for the Hero banner: pinned items ({@code _pin=1},
     * such as new episodes or active 2-week binges) always come first in order, and remaining slots
     * are shuffled from the unpinned pool — preferring items not shown in {@code previous} so each
     * 30-minute rotation brings fresh picks to the front.
     */
    static List<Entry> selectSubset(List<Entry> all, List<Entry> previous, int maxVisible, Random rng) {
        if (all == null || all.isEmpty() || maxVisible <= 0) return new ArrayList<>();
        List<Entry> pinned = new ArrayList<>();
        List<Entry> unpinned = new ArrayList<>();
        for (Entry e : all) {
            if (e.pinned) pinned.add(e);
            else unpinned.add(e);
        }
        List<Entry> out = new ArrayList<>(Math.min(all.size(), maxVisible));
        for (Entry e : pinned) {
            if (out.size() >= maxVisible) break;
            out.add(e);
        }
        int need = maxVisible - out.size();
        if (need <= 0 || unpinned.isEmpty()) return out;

        Set<String> prevKeys = new HashSet<>();
        if (previous != null) {
            for (Entry e : previous) {
                if (!e.pinned) prevKeys.add(e.key());
            }
        }
        List<Entry> fresh = new ArrayList<>();
        List<Entry> recent = new ArrayList<>();
        for (Entry e : unpinned) {
            if (prevKeys.contains(e.key())) recent.add(e);
            else fresh.add(e);
        }
        Collections.shuffle(fresh, rng);
        Collections.shuffle(recent, rng);
        if (fresh.isEmpty() && recent.size() >= 2 && previous != null && !previous.isEmpty()) {
            // Pool fits in one window; avoid repeating the exact same lead unpinned pick
            String prevLead = null;
            for (Entry e : previous) {
                if (!e.pinned) { prevLead = e.key(); break; }
            }
            if (prevLead != null && prevLead.equals(recent.get(0).key())) {
                Collections.rotate(recent, 1);
            }
        }
        for (Entry e : fresh) {
            if (out.size() >= maxVisible) break;
            out.add(e);
        }
        for (Entry e : recent) {
            if (out.size() >= maxVisible) break;
            out.add(e);
        }
        return out;
    }

    /** The titles whose picture exists, whose app is installed/enabled, and not expired after click. */
    static List<Entry> load(Context c, Config cfg) {
        List<Entry> out = new ArrayList<>();
        File dir = cfg.libraryDir();
        if (dir == null) return out;
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(new File(dir, FILE)), StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) lines.add(line);
        } catch (IOException e) {
            return out;
        }
        Map<String, Long> clicks = loadClicks(cfg);
        long now = System.currentTimeMillis();
        PackageManager pm = c.getPackageManager();
        for (Entry e : parse(lines)) {
            if (isExpired(clicks.get(clickKey(e.pkg, e.title)), now, e.hideAfterMs)) continue;
            File f = new File(dir, e.image);
            if (!f.isFile()) continue;
            try {
                if (!pm.getApplicationInfo(e.pkg, 0).enabled) continue;
                e.appLabel = pm.getApplicationInfo(e.pkg, 0).loadLabel(pm);
            } catch (PackageManager.NameNotFoundException missing) {
                continue;
            }
            e.file = f;
            out.add(e);
        }
        return out;
    }

    /**
     * Opens the title in its app. Records first click so it auto-hides after 7 days.
     * The deep link goes to that app only; when the app does not answer it, the app
     * opens on its own home screen instead.
     */
    static void open(Context c, Entry e) {
        recordClick(Config.get(c), e, System.currentTimeMillis());
        PackageManager pm = c.getPackageManager();
        int flags = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP;
        if (!e.uri.isEmpty()) {
            Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(e.uri)).setPackage(e.pkg);
            for (Map.Entry<String, String> x : e.extras.entrySet()) view.putExtra(x.getKey(), x.getValue());
            if (view.resolveActivity(pm) != null) {
                try {
                    c.startActivity(view.addFlags(flags));
                    Recent.opened(c, e.pkg);
                    return;
                } catch (ActivityNotFoundException | SecurityException ignored) {
                    // falls back to the app itself
                }
            }
        }
        Intent app = pm.getLeanbackLaunchIntentForPackage(e.pkg);
        if (app == null) app = pm.getLaunchIntentForPackage(e.pkg);
        if (app == null) return;
        try {
            c.startActivity(app.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
            Recent.opened(c, e.pkg);
        } catch (ActivityNotFoundException | SecurityException ignored) {
            // nothing else to try
        }
    }
}
