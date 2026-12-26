package tv.dumbtv.home;

import java.util.Arrays;
import java.util.List;

/** Host-side checks for library.conf parsing, without a device or test framework. */
public final class LibraryTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }

    public static void main(String[] args) {
        List<Library.Entry> got = Library.parse(Arrays.asList(
                "# comment",
                "",
                "st.jpg | Stranger Things | com.netflix.ninja | https://www.netflix.com/title/80057281 | source=30",
                "moana.jpg|Moana|com.disney.disneyplus",
                "  bare.png | | com.hulu.plus | ",
                "too | few",
                "../escape.jpg | Bad | com.x",
                "sub/dir.jpg | Bad | com.x",
                "nopkg.jpg | Title |  ",
                "x.jpg | Extras | com.y | app://z | a=1, b = 2,junk"));

        check(got.size() == 4, "four valid lines, got " + got.size());
        Library.Entry st = got.get(0);
        check(st.image.equals("st.jpg") && st.title.equals("Stranger Things")
                && st.pkg.equals("com.netflix.ninja")
                && st.uri.equals("https://www.netflix.com/title/80057281"), "full line");
        check("30".equals(st.extras.get("source")), "extra parsed");
        Library.Entry moana = got.get(1);
        check(moana.uri.isEmpty() && moana.extras.isEmpty(), "no link, no extras");
        check(got.get(2).title.equals("bare.png"), "empty title falls back to the file name");
        Library.Entry x = got.get(3);
        check(x.extras.size() == 2 && "2".equals(x.extras.get("b")), "extras trimmed, junk skipped");
        check(!st.key().equals(moana.key()), "keys differ");

        // Click-expiry checks (keep 7 days after first click, then permanently hide)
        String ck = Library.clickKey("com.netflix.ninja", "  Stranger   Things ");
        check(ck.equals("com.netflix.ninja|stranger things"), "clickKey normalized: " + ck);
        java.util.Map<String, Long> clicks = Library.parseClicks(Arrays.asList(
                "# comment",
                "com.netflix.ninja|stranger things=2000",
                "com.netflix.ninja|stranger things=1000",
                "badline",
                "com.hbo.hbonow|the pitt=notanumber"));
        check(clicks.size() == 1 && Long.valueOf(1000L).equals(clicks.get(ck)), "earliest timestamp kept");
        check(!Library.isExpired(null, 10_000_000_000L), "unclicked never expires");
        check(!Library.isExpired(1000L, 1000L + Library.HIDE_AFTER_MS - 1), "visible before 7 days");
        check(Library.isExpired(1000L, 1000L + Library.HIDE_AFTER_MS), "hidden at 7 days");

        // Per-entry expiry windows (_hide_min) & pin flag (_pin): new episodes (60m, pinned) vs comfort shows (14d)
        List<Library.Entry> smart = Library.parse(Arrays.asList(
                "ep.jpg | Severance · S02E05 | com.apple.atve.amazon.appletv | https://tv.apple.com/show/x | _pin=1,_hide_min=60",
                "nf.jpg | Show · S01E02 | com.netflix.ninja | https://www.netflix.com/title/123 | source=30,_pin=1,_hide_min=60",
                "mf.jpg | Modern Family | com.disney.disneyplus | https://www.disneyplus.com/browse/entity-1 | _hide_min=20160"));
        check(smart.size() == 3, "three smart entries");
        check(smart.get(0).extras.isEmpty() && smart.get(0).hideAfterMs == 3_600_000L && smart.get(0).pinned,
                "episode 60m, pinned & meta stripped");
        check("30".equals(smart.get(1).extras.get("source")) && smart.get(1).extras.size() == 1
                && smart.get(1).hideAfterMs == 3_600_000L && smart.get(1).pinned,
                "netflix source kept, meta stripped");
        long twoWeeks = 14L * 86_400_000L;
        check(smart.get(2).hideAfterMs == twoWeeks && !smart.get(2).pinned, "comfort show 14d unpinned");
        check(!Library.isExpired(1000L, 1000L + twoWeeks - 1, smart.get(2).hideAfterMs), "comfort visible <14d");
        check(Library.isExpired(1000L, 1000L + twoWeeks, smart.get(2).hideAfterMs), "comfort hidden at 14d");
        check(Library.isExpired(1000L, 1000L + 3_600_000L, smart.get(0).hideAfterMs), "episode hidden at 60m");

        // Never-expire rewatchable classic (_hide_min=-1)
        List<Library.Entry> cls = Library.parse(Arrays.asList(
                "classic.jpg | Interstellar | com.hbo.hbonow | https://play.max.com/1 | _hide_min=-1"));
        check(cls.get(0).hideAfterMs == Library.NEVER_EXPIRE, "classic never-expire parsed");
        check(!Library.isExpired(1000L, 1000L + 365L * 86_400_000L, cls.get(0).hideAfterMs), "classic never expires");

        // Watched & 0-5 star feedback parsing + hide semantics
        java.util.Map<String, Library.Feedback> fb = Library.parseFeedback(Arrays.asList(
                "# comment",
                "com.netflix.ninja|rebel ridge=4|1000|Rebel Ridge",
                "com.netflix.ninja|rebel ridge=5|2000|Rebel Ridge",
                "com.hbo.hbonow|interstellar=5|3000|Interstellar",
                "com.hbo.hbonow|bad classic=0|4000|Bad Classic",
                "bad|line=9|5000|OutOfRange"));
        check(fb.size() == 3, "three valid feedback entries, got " + fb.size());
        Library.Feedback rr = fb.get("com.netflix.ninja|rebel ridge");
        check(rr != null && rr.rating == 5 && rr.at == 2000L && "Rebel Ridge".equals(rr.rawTitle), "latest rating kept");
        check(Library.isHiddenByFeedback(rr, Library.HIDE_AFTER_MS), "rated Pick hides immediately");
        check(!Library.isHiddenByFeedback(fb.get("com.hbo.hbonow|interstellar"), Library.NEVER_EXPIRE), "5-star Classic stays");
        check(Library.isHiddenByFeedback(fb.get("com.hbo.hbonow|bad classic"), Library.NEVER_EXPIRE), "0-star Classic hides");

        // Balanced bucket subset selection: 1 pinned + 4 recent + 10 picks + 4 comfort -> max 8 (1 pinned, 2 recent, 3 picks, 2 comfort)
        java.util.List<String> poolLines = new java.util.ArrayList<>();
        poolLines.add("p1.jpg | Ep One | com.apple.atve.amazon.appletv | https://tv.apple.com/1 | _pin=1,_hide_min=60");
        for (int i = 1; i <= 4; i++) {
            poolLines.add("r" + i + ".jpg | Recent " + i + " | com.netflix.ninja | https://www.netflix.com/title/10" + i + " | source=30,_cat=recent");
        }
        for (int i = 1; i <= 10; i++) {
            poolLines.add("m" + i + ".jpg | Movie " + i + " | com.netflix.ninja | https://www.netflix.com/title/20" + i + " | source=30");
        }
        for (int i = 1; i <= 4; i++) {
            poolLines.add("c" + i + ".jpg | Comfort " + i + " | com.disney.disneyplus | https://www.disneyplus.com/" + i + " | _cat=comfort,_hide_min=20160");
        }
        List<Library.Entry> bigPool = Library.parse(poolLines);
        check(Library.Entry.CAT_RECENT.equals(bigPool.get(1).category) && bigPool.get(1).extras.size() == 1, "_cat=recent parsed & stripped");
        check(Library.Entry.CAT_COMFORT.equals(bigPool.get(15).category) && bigPool.get(15).extras.isEmpty(), "_cat=comfort parsed & stripped");
        java.util.Random rng = new java.util.Random(42);
        List<Library.Entry> sub1 = Library.selectSubset(bigPool, null, 8, rng);
        check(sub1.size() == 8, "capped at 8, got " + sub1.size());
        check(sub1.get(0).title.equals("Ep One"), "pinned always first");
        int nRec1 = 0, nCom1 = 0, nPick1 = 0;
        for (int i = 1; i < sub1.size(); i++) {
            String cat = sub1.get(i).category;
            if (Library.Entry.CAT_RECENT.equals(cat)) nRec1++;
            else if (Library.Entry.CAT_COMFORT.equals(cat)) nCom1++;
            else nPick1++;
        }
        check(nRec1 == 2 && nCom1 == 2 && nPick1 == 3, "balanced buckets (got r=" + nRec1 + " c=" + nCom1 + " p=" + nPick1 + ")");
        List<Library.Entry> sub2 = Library.selectSubset(bigPool, sub1, 8, rng);
        check(sub2.size() == 8 && sub2.get(0).title.equals("Ep One"), "second subset capped at 8 & pinned kept");
        java.util.Set<String> sub1Unpinned = new java.util.HashSet<>();
        for (int i = 1; i < sub1.size(); i++) sub1Unpinned.add(sub1.get(i).title);
        for (int i = 1; i < sub2.size(); i++) {
            check(!sub1Unpinned.contains(sub2.get(i).title), "fresh unpinned preferred across all buckets: " + sub2.get(i).title);
        }
        System.out.println("LibraryTest ok");
    }
}
