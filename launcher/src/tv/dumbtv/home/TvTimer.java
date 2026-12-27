package tv.dumbtv.home;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;

/**
 * Whole-TV viewing limit timer.
 *
 * Schedules exact wake alarms for optional 5-minute and 1-minute corner heads-ups plus expiration,
 * persists state across process kills, clears silently on TV standby (screen-off), pauses active
 * media playback via audio focus + KEYCODE_MEDIA_PAUSE, and hands off to {@link Guard} to return
 * to {@link Home} with the "Time's up" screen.
 */
final class TvTimer {
    static final int[] PRESETS = {0, 20, 30, 45, 60, 90, 120};
    static final int DEFAULT_PRESET_MIN = 45;
    static final long REST_IDLE_MS = 120_000L;

    static final String ACTION_WARN_5 = "tv.dumbtv.home.TIMER_WARN_5";
    static final String ACTION_WARN_1 = "tv.dumbtv.home.TIMER_WARN_1";
    static final String ACTION_EXPIRE = "tv.dumbtv.home.TIMER_EXPIRE";

    static final String EXTRA_TIME_UP = "tv.dumbtv.home.TIME_UP";
    static final String EXTRA_TIME_UP_MIN = "tv.dumbtv.home.TIME_UP_MIN";

    private static final String PREFS = "dumbtv_timer";
    private static final String KEY_END_WALL = "end_wall";
    private static final String KEY_DURATION_MIN = "duration_min";
    private static final String KEY_LAST_PRESET = "last_preset_min";

    private static final int REQ_WARN_5 = 4105;
    private static final int REQ_WARN_1 = 4101;
    private static final int REQ_EXPIRE = 4100;

    private TvTimer() {}

    static boolean shouldScheduleWarn(int durationMin, int warnMin) {
        return durationMin > warnMin;
    }

    /** Compact remaining label for the top-bar badge: "24m", "1h 12m", "2h", "<1m". */
    static String formatBadge(long remainingMs) {
        if (remainingMs <= 0) return "";
        if (remainingMs < 60_000L) return "<1m";
        long mins = (remainingMs + 59_999L) / 60_000L;
        if (mins < 60) return mins + "m";
        long h = mins / 60;
        long m = mins % 60;
        return m == 0 ? h + "h" : h + "h " + m + "m";
    }

    /** Compact preset button label: "20m", "1h", "2h". */
    static String formatPreset(int minutes) {
        if (minutes <= 0) return "Off";
        if (minutes % 60 == 0) return (minutes / 60) + "h";
        return minutes + "m";
    }

    /** mm:ss countdown for the Time's Up auto-rest footer. */
    static String formatClock(long ms) {
        long totalSec = Math.max(0L, (ms + 999L) / 1000L);
        long min = totalSec / 60L;
        long sec = totalSec % 60L;
        return min + ":" + (sec < 10 ? "0" + sec : String.valueOf(sec));
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static int lastPreset(Context c) {
        return prefs(c).getInt(KEY_LAST_PRESET, DEFAULT_PRESET_MIN);
    }

    static int durationMin(Context c) {
        return prefs(c).getInt(KEY_DURATION_MIN, DEFAULT_PRESET_MIN);
    }

    /** Remaining ms if a timer is currently active, otherwise 0. Clears stale expired entries. */
    static long remainingMs(Context c) {
        SharedPreferences p = prefs(c);
        long end = p.getLong(KEY_END_WALL, 0L);
        if (end <= 0L) return 0L;
        long left = end - System.currentTimeMillis();
        if (left <= 0L) {
            p.edit().putLong(KEY_END_WALL, 0L).apply();
            return 0L;
        }
        return left;
    }

    static boolean isActive(Context c) {
        return remainingMs(c) > 0L;
    }

    static void start(Context c, int minutes) {
        if (minutes <= 0) {
            cancel(c);
            return;
        }
        cancelAlarms(c);
        long now = System.currentTimeMillis();
        long end = now + minutes * 60_000L;
        prefs(c).edit()
                .putLong(KEY_END_WALL, end)
                .putInt(KEY_DURATION_MIN, minutes)
                .putInt(KEY_LAST_PRESET, minutes)
                .apply();
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        if (shouldScheduleWarn(minutes, 5)) {
            scheduleExact(am, end - 5L * 60_000L, alarmIntent(c, ACTION_WARN_5, REQ_WARN_5));
        }
        if (shouldScheduleWarn(minutes, 1)) {
            scheduleExact(am, end - 60_000L, alarmIntent(c, ACTION_WARN_1, REQ_WARN_1));
        }
        scheduleExact(am, end, alarmIntent(c, ACTION_EXPIRE, REQ_EXPIRE));
    }

    static void cancel(Context c) {
        cancelAlarms(c);
        prefs(c).edit().putLong(KEY_END_WALL, 0L).apply();
    }

    /** Marks the timer finished without canceling the just-fired alarm. Returns its duration. */
    static int consumeExpired(Context c) {
        SharedPreferences p = prefs(c);
        int dur = p.getInt(KEY_DURATION_MIN, DEFAULT_PRESET_MIN);
        p.edit().putLong(KEY_END_WALL, 0L).apply();
        cancelAlarms(c);
        return dur > 0 ? dur : DEFAULT_PRESET_MIN;
    }

    private static void cancelAlarms(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.cancel(alarmIntent(c, ACTION_WARN_5, REQ_WARN_5));
        am.cancel(alarmIntent(c, ACTION_WARN_1, REQ_WARN_1));
        am.cancel(alarmIntent(c, ACTION_EXPIRE, REQ_EXPIRE));
    }

    private static void scheduleExact(AlarmManager am, long triggerWall, PendingIntent pi) {
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerWall, pi);
    }

    private static PendingIntent alarmIntent(Context c, String action, int requestCode) {
        Intent i = new Intent(c, TimerReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(c, requestCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * Pauses whatever streaming app is currently playing without permanently stealing focus:
     * sends KEYCODE_MEDIA_PAUSE and briefly grabs AUDIOFOCUS_GAIN, then abandons it 1.5s later.
     */
    @SuppressWarnings("deprecation")
    static void pauseMedia(Context c) {
        final AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        try {
            long t = SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
        } catch (RuntimeException ignored) {
        }
        try {
            final AudioManager.OnAudioFocusChangeListener holder = focusChange -> {};
            int res = am.requestAudioFocus(holder, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    try {
                        am.abandonAudioFocus(holder);
                    } catch (RuntimeException ignored) {
                    }
                }, 1500L);
            }
        } catch (RuntimeException ignored) {
        }
    }
}
