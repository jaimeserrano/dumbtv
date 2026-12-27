package tv.dumbtv.home;

public class TvTimerTest {
    public static void main(String[] args) {
        check("", TvTimer.formatBadge(0));
        check("", TvTimer.formatBadge(-5000));
        check("<1m", TvTimer.formatBadge(45_000));
        check("1m", TvTimer.formatBadge(60_000));
        check("2m", TvTimer.formatBadge(61_000));
        check("45m", TvTimer.formatBadge(45L * 60_000L));
        check("1h", TvTimer.formatBadge(60L * 60_000L));
        check("1h 12m", TvTimer.formatBadge(72L * 60_000L));
        check("2h", TvTimer.formatBadge(120L * 60_000L));

        check("Off", TvTimer.formatPreset(0));
        check("20m", TvTimer.formatPreset(20));
        check("45m", TvTimer.formatPreset(45));
        check("1h", TvTimer.formatPreset(60));
        check("2h", TvTimer.formatPreset(120));

        check("2:00", TvTimer.formatClock(120_000L));
        check("1:59", TvTimer.formatClock(118_500L));
        check("0:09", TvTimer.formatClock(8_200L));
        check("0:00", TvTimer.formatClock(0L));

        if (TvTimer.shouldScheduleWarn(5, 5)) throw new AssertionError("5 should not warn at 5");
        if (!TvTimer.shouldScheduleWarn(20, 5)) throw new AssertionError("20 should warn at 5");
        if (!TvTimer.shouldScheduleWarn(20, 1)) throw new AssertionError("20 should warn at 1");
        System.out.println("TvTimerTest ok");
    }

    private static void check(String want, String got) {
        if (!want.equals(got)) throw new AssertionError("want=" + want + " got=" + got);
    }
}
