package tv.dumbtv.home;

import java.util.Arrays;

/** Host-side checks for glance.conf parsing. */
public final class GlanceTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }

    public static void main(String[] args) {
        Glance g = Glance.parse(Arrays.asList(
                "# glance info",
                "calendar = 7:00 PM Dinner · Tomorrow 10:00 AM Standup",
                "note=Buy coffee beans",
                "ignored_key=hello"));
        check(!g.isEmpty(), "non-empty");
        check("7:00 PM Dinner · Tomorrow 10:00 AM Standup".equals(g.calendar), "calendar parsed: " + g.calendar);
        check("Buy coffee beans".equals(g.note), "note parsed: " + g.note);

        Glance empty = Glance.parse(Arrays.asList("# comment", "calendar=", "note=   "));
        check(empty.isEmpty(), "blank lines produce empty glance");
        System.out.println("GlanceTest ok");
    }
}
