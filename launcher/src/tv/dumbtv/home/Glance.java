package tv.dumbtv.home;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Glanceable calendar ("Up Next") and household note lines read from {@code glance.conf} in the
 * launcher's media folder, pushed by a scheduled computer/Home Assistant script. No internet
 * permission is needed.
 */
final class Glance {
    static final Glance EMPTY = new Glance("", "");

    final String calendar;
    final String note;

    Glance(String calendar, String note) {
        this.calendar = calendar == null ? "" : calendar.trim();
        this.note = note == null ? "" : note.trim();
    }

    boolean isEmpty() {
        return calendar.isEmpty() && note.isEmpty();
    }

    static Glance parse(List<String> lines) {
        String cal = "", note = "";
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String k = line.substring(0, eq).trim().toLowerCase(java.util.Locale.ROOT);
            String v = line.substring(eq + 1).trim();
            if ("calendar".equals(k)) cal = v;
            else if ("note".equals(k)) note = v;
        }
        return new Glance(cal, note);
    }

    static Glance load(Config cfg) {
        if (cfg == null) return EMPTY;
        File f = cfg.glanceFile();
        if (f == null || !f.isFile()) return EMPTY;
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) lines.add(line);
        } catch (IOException e) {
            return EMPTY;
        }
        return parse(lines);
    }
}
