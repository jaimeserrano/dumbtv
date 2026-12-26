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
    static final long NEVER_EXPIRE = -1L;

    static final class Entry {
        static final String CAT_PICK = "pick";
        static final String CAT_RECENT = "recent";
        static final String CAT_COMFORT = "comfort";

        final String image, title, pkg, uri, category;
        final Map<String, String> extras;
        final long hideAfterMs;
        final boolean pinned;
        File file;
        CharSequence appLabel;

        Entry(String image, String title, String pkg, String uri, Map<String, String> extras) {
            this(image, title, pkg, uri, extras, HIDE_AFTER_MS, false, CAT_PICK);
        }

        Entry(String image, String title, String pkg, String uri, Map<String, String> extras,
                long hideAfterMs, boolean pinned, String category) {
            this.image = image;
            this.title = title;
            this.pkg = pkg;
            this.uri = uri;
            this.extras = extras;
            this.hideAfterMs = hideAfterMs == NEVER_EXPIRE ? NEVER_EXPIRE : (hideAfterMs > 0 ? hideAfterMs : HIDE_AFTER_MS);
            this.pinned = pinned;
            this.category = (category == null || category.isEmpty()) ? CAT_PICK : category;
        }

        /** Same title, same picture on disk: nothing to reload. */
        String key() {
            return image + "|" + title + "|" + pkg + "|" + uri + "|" + extras + "|" + hideAfterMs
                    + "|" + pinned + "|" + category + (file == null ? "" : "|" + file.lastModified());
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
            String category = Entry.CAT_PICK;
            if (f.length > 4) {
                for (String kv : f[4].split(",")) {
                    int eq = kv.indexOf('=');
                    if (eq <= 0) continue;
                    String k = kv.substring(0, eq).trim();
                    String v = kv.substring(eq + 1).trim();
                    if ("_hide_min".equals(k)) {
                        try {
                            long mins = Long.parseLong(v);
                            if (mins < 0) hideAfterMs = NEVER_EXPIRE;
                            else if (mins > 0) hideAfterMs = mins * 60_000L;
                        } catch (NumberFormatException ignored) {
                            // keep default 7 days
                        }
                    } else if ("_pin".equals(k)) {
                        pinned = "1".equals(v) || "true".equalsIgnoreCase(v);
                    } else if ("_cat".equals(k)) {
                        if (!v.isEmpty()) category = v.toLowerCase(Locale.ROOT);
                    } else if (!k.startsWith("_")) {
                        extras.put(k, v);
                    }
                }
            }
            out.add(new Entry(image, title.isEmpty() ? image : title, pkg, uri, extras, hideAfterMs, pinned, category));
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

    /** User rating / watched feedback persisted in library-feedback.conf. */
    static final class Feedback {
        /** Rating -1 = watched (no score), 0 = skip/not interested, 1..5 = star rating. */
        final int rating;
        final long at;
        final String rawTitle;

        Feedback(int rating, long at, String rawTitle) {
            this.rating = rating;
            this.at = at;
            this.rawTitle = rawTitle == null ? "" : rawTitle;
        }
    }

    /** True once a clicked title has lived past its configured grace window (NEVER_EXPIRE stays forever). */
    static boolean isExpired(Long clickedAt, long now, long hideAfterMs) {
        if (hideAfterMs == NEVER_EXPIRE) return false;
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

    /** True when user feedback (watched/rated/skipped) should immediately hide this entry. */
    static boolean isHiddenByFeedback(Feedback fb, long hideAfterMs) {
        if (fb == null) return false;
        if (fb.rating == 0) return true; // 0 / Skip hides everywhere (including Classics)
        return hideAfterMs != NEVER_EXPIRE; // Classics rated 1..5 stay rewatchable; Picks hide immediately
    }

    /** Parses pkg|title=rating|epochMs|rawTitle lines, keeping the latest timestamp per key. */
    static Map<String, Feedback> parseFeedback(List<String> lines) {
        Map<String, Feedback> out = new TreeMap<>();
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String k = line.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            if (k.isEmpty()) continue;
            String[] parts = line.substring(eq + 1).split("\\|", -1);
            if (parts.length < 2) continue;
            try {
                int rating = Integer.parseInt(parts[0].trim());
                long ts = Long.parseLong(parts[1].trim());
                String title = parts.length > 2 ? parts[2].trim() : "";
                if (rating < -1 || rating > 5 || ts <= 0) continue;
                Feedback prev = out.get(k);
                if (prev == null || ts >= prev.at) out.put(k, new Feedback(rating, ts, title));
            } catch (NumberFormatException ignored) {
                // skip malformed feedback line
            }
        }
        return out;
    }

    private static Map<String, Feedback> loadFeedback(Config cfg) {
        File f = cfg.libraryFeedbackFile();
        if (f == null || !f.isFile()) return new TreeMap<>();
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) lines.add(line);
        } catch (IOException e) {
            return new TreeMap<>();
        }
        return parseFeedback(lines);
    }

    /** Records a 0-5 star rating (or -1 = watched, no rating) for sync back to Google Sheets. */
    static void recordFeedback(Config cfg, Entry e, int rating, long now) {
        if (cfg == null || e == null || now <= 0 || rating < -1 || rating > 5) return;
        File f = cfg.libraryFeedbackFile();
        if (f == null) return;
        String key = clickKey(e.pkg, e.title);
        String safeTitle = e.title.replace('|', ' ').replace('\n', ' ').replace('\r', ' ').trim();
        Map<String, Feedback> map = loadFeedback(cfg);
        map.put(key, new Feedback(rating, now, safeTitle));
        File parent = f.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(parent, f.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            w.write("# library banner watched & 0-5 star feedback (pkg|title=rating|epochMs|rawTitle)\n");
            for (Map.Entry<String, Feedback> kv : map.entrySet()) {
                Feedback fb = kv.getValue();
                w.write(kv.getKey());
                w.write('=');
                w.write(Integer.toString(fb.rating));
                w.write('|');
                w.write(Long.toString(fb.at));
                w.write('|');
                w.write(fb.rawTitle);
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

    /** Shuffles a category bucket with unseen entries first so 30-min rotations bring fresh picks. */
    private static List<Entry> orderBucket(List<Entry> items, Set<String> prevKeys, String prevLead, Random rng) {
        List<Entry> fresh = new ArrayList<>();
        List<Entry> recent = new ArrayList<>();
        for (Entry e : items) {
            if (prevKeys.contains(e.key())) recent.add(e);
            else fresh.add(e);
        }
        Collections.shuffle(fresh, rng);
        Collections.shuffle(recent, rng);
        if (fresh.isEmpty() && recent.size() >= 2 && prevLead != null && prevLead.equals(recent.get(0).key())) {
            Collections.rotate(recent, 1);
        }
        List<Entry> combined = new ArrayList<>(fresh.size() + recent.size());
        combined.addAll(fresh);
        combined.addAll(recent);
        return combined;
    }

    /**
     * Picks a balanced subset of up to {@code maxVisible} entries for the Hero banner:
     * 1) Pinned items ({@code _pin=1}: new episodes, NOW STREAMING watchlist drops, active 2-week binges) first.
     * 2) Guaranteed variety slots from remaining space: up to 2 recent (<=6mo) releases, up to 2 comfort shows,
     *    and the rest filled with regular picks (preferring items not in {@code previous} every 30 min),
     *    topping up any unused slots from leftovers.
     */
    static List<Entry> selectSubset(List<Entry> all, List<Entry> previous, int maxVisible, Random rng) {
        if (all == null || all.isEmpty() || maxVisible <= 0) return new ArrayList<>();
        List<Entry> pinned = new ArrayList<>();
        List<Entry> recentCat = new ArrayList<>();
        List<Entry> pickCat = new ArrayList<>();
        List<Entry> comfortCat = new ArrayList<>();
        for (Entry e : all) {
            if (e.pinned) pinned.add(e);
            else if (Entry.CAT_RECENT.equals(e.category)) recentCat.add(e);
            else if (Entry.CAT_COMFORT.equals(e.category)) comfortCat.add(e);
            else pickCat.add(e);
        }

        List<Entry> out = new ArrayList<>(Math.min(all.size(), maxVisible));
        for (Entry e : pinned) {
            if (out.size() >= maxVisible) break;
            out.add(e);
        }
        int room = maxVisible - out.size();
        if (room <= 0) return out;

        Set<String> prevKeys = new HashSet<>();
        String prevLead = null;
        if (previous != null) {
            for (Entry e : previous) {
                if (!e.pinned) {
                    prevKeys.add(e.key());
                    if (prevLead == null) prevLead = e.key();
                }
            }
        }

        List<Entry> ordRecent = orderBucket(recentCat, prevKeys, prevLead, rng);
        List<Entry> ordPick = orderBucket(pickCat, prevKeys, prevLead, rng);
        List<Entry> ordComfort = orderBucket(comfortCat, prevKeys, prevLead, rng);

        // Guaranteed slots: up to 2 recent releases, up to 2 comfort shows, rest regular picks
        int wantRecent = Math.min(2, ordRecent.size());
        int wantComfort = Math.min(2, ordComfort.size());
        // If room is tight, ensure regular picks still get slots before comfort
        if (wantRecent + wantComfort > room) {
            wantComfort = Math.max(0, room - wantRecent);
        }
        int wantPick = Math.min(ordPick.size(), Math.max(0, room - wantRecent - wantComfort));

        List<Entry> middle = new ArrayList<>(room);
        List<Entry> tailComfort = new ArrayList<>(wantComfort);
        for (int i = 0; i < wantRecent; i++) middle.add(ordRecent.get(i));
        for (int i = 0; i < wantPick; i++) middle.add(ordPick.get(i));
        for (int i = 0; i < wantComfort; i++) tailComfort.add(ordComfort.get(i));

        // Top up any remaining unused slots from leftover picks -> recent -> comfort
        int rem = room - middle.size() - tailComfort.size();
        for (int i = wantPick; i < ordPick.size() && rem > 0; i++, rem--) middle.add(ordPick.get(i));
        for (int i = wantRecent; i < ordRecent.size() && rem > 0; i++, rem--) middle.add(ordRecent.get(i));
        for (int i = wantComfort; i < ordComfort.size() && rem > 0; i++, rem--) tailComfort.add(ordComfort.get(i));

        // Shuffle non-comfort picks together so recent & regular movies intermingle naturally; comfort sits neatly at tail
        Collections.shuffle(middle, rng);
        if (middle.size() >= 2 && prevLead != null && prevLead.equals(middle.get(0).key())) {
            Collections.rotate(middle, 1);
        }
        out.addAll(middle);
        out.addAll(tailComfort);
        return out;
    }

    /** The titles whose picture exists, whose app is installed/enabled, and not expired after click. */
    static List<Entry> load(Context c, Config cfg) {
        return load(c, cfg, FILE);
    }

    /** Loads a named library deck (e.g. {@code library.conf} or {@code library-classics.conf}). */
    static List<Entry> load(Context c, Config cfg, String fileName) {
        List<Entry> out = new ArrayList<>();
        File dir = cfg.libraryDir();
        if (dir == null) return out;
        String target = (fileName == null || fileName.isEmpty()) ? FILE : fileName;
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(new File(dir, target)), StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) lines.add(line);
        } catch (IOException e) {
            return out;
        }
        Map<String, Long> clicks = loadClicks(cfg);
        Map<String, Feedback> feedback = loadFeedback(cfg);
        long now = System.currentTimeMillis();
        PackageManager pm = c.getPackageManager();
        for (Entry e : parse(lines)) {
            String ck = clickKey(e.pkg, e.title);
            if (isHiddenByFeedback(feedback.get(ck), e.hideAfterMs)) continue;
            if (isExpired(clicks.get(ck), now, e.hideAfterMs)) continue;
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
