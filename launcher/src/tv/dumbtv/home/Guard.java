package tv.dumbtv.home;

import android.accessibilityservice.AccessibilityService;
import android.app.ActivityOptions;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.TextView;

import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Fire OS keeps HOME bound to Amazon's protected launcher and handles the HOME key before any
 * accessibility filter sees it, so this service waits for Amazon's home window and replaces it.
 *
 * A plain startActivity right after a HOME press is held back by Android's five-second
 * app-switch delay. An alarm-fired PendingIntent is sent by system_server, which is exempt,
 * so {@link #home} launches through an alarm. That alarm only fires at once with
 * {@code min_futurity=0}, which install.sh sets: in the global {@code alarm_manager_constants}
 * up to Android 11, in DeviceConfig {@code alarm_manager} from Android 12.
 *
 * Amazon's home is covered with a plain overlay until ours has drawn, so it never shows.
 *
 * Android 11 refuses an activity start from an app with no visible window, even one sent
 * through system_server by an alarm ("Background activity start ... callingUidHasAnyVisibleWindow:
 * false"). The cover is such a window, so the launch waits until the cover has reached the
 * window manager: {@link #launchWhenCovered} fires it from the cover's first draw pass.
 * Android 14 counts the cover only once the window manager has shown its surface, a frame or
 * more after that draw, so there the alarm is set {@link #SHOWN_DELAY_MS} later (issue #57).
 *
 * Going to standby, Fire OS 7 brings Amazon's home to the front with the screen already off.
 * The launch alarm is a wakeup alarm because Android holds back other alarms for minutes while
 * the screen is off, so ours came back up to three minutes into standby, or not before the wake.
 * Waking resumes whatever was on screen without a new window event. If the last window was
 * Amazon's home screen, ours is brought up at once. Amazon's other launcher screens, such as
 * its settings grid, are left alone, as is a wake before any window was seen.
 *
 * After a long idle standby Fire OS 7 can raise its home behind the dark panel with no window
 * event at all (#251): the last window Guard saw is then ours, yet ours is not in front at the
 * wake. Ours is brought up if it has still not resumed {@link #UNSEEN_WAKE_MS} later. A wake into
 * an app is left alone: its window was the last one seen.
 */
public final class Guard extends AccessibilityService {
    static final String AMAZON = "com.amazon.tv.launcher";
    private static final String AMAZON_HOME = "com.amazon.tv.launcher.ui.HomeActivity_vNext";
    private static final String AMAZON_MENU = "com.amazon.tv.launcher.util.MenuNavigationHelperActivity";
    private static final String AMAZON_SETTINGS = "com.amazon.tv.settings.v2";
    private static final String AMAZON_AMBIENT = "com.amazon.tv.ftvambient";
    private static final String AMAZON_APPSTORE = "com.amazon.venezia";
    private static final String AMAZON_APPSTORE_LAUNCH = "com.amazon.venezia.pdi.AppLaunchActivity";
    private static final String AMAZON_APPSTORE_DETAILS = "com.amazon.venezia.details.AppDetailsActivity";
    private static final long REMAP_WINDOW_MS = 3500L;
    private static final long COVER_MAX_MS = 1500;
    private static final long LAUNCH_FALLBACK_MS = 150;
    private static final long SHOWN_DELAY_MS = Build.VERSION.SDK_INT >= 34 ? 300 : 0;
    /** Ours normally resumes before the screen-on broadcast; this only waits for a late resume. */
    private static final long UNSEEN_WAKE_MS = 1000;
    /** After sleeping this long, Fire OS may have killed the last app to Amazon's silent home. */
    private static final long LONG_SLEEP_MS = 15L * 60_000L;
    private static final int TRACE_SIZE = 40;

    private static volatile boolean paused;
    private static Guard running;
    /** Non-zero when the viewing limit timer just expired and Home should show "Time's up". */
    private static volatile int pendingTimeUpMin;
    /**
     * elapsedRealtime of the last screen-on, 0 once {@link Home} has acted on it. Set here, and by
     * {@link Keeper} on Fire OS 6, where this service cannot run. Home reads it to
     * go on to the {@code wake_input} from home.conf; the resume and the broadcast arrive in either
     * order, so both sides check.
     */
    static volatile long wokeAt;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable uncover = this::uncover;
    private final Runnable launch = () -> {
        clearPreDraw();
        home(this);
    };
    private final HomeRetry homeRetry = new HomeRetry();
    private final Runnable retry = this::retryHome;
    private final Runnable unseenWake = this::unseenWake;
    private final Runnable hideTimerPill = this::hideTimerPill;
    private final String[] trace = new String[TRACE_SIZE];
    private final SimpleDateFormat traceDate = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
    private final Date traceNow = new Date();
    private int traceNext;
    private View cover;
    private TextView timerPill;
    private ViewTreeObserver.OnPreDrawListener pendingDraw;
    private boolean onAmazonHome;
    /** The last window seen was our home screen; false until one is seen. */
    private boolean lastSawHome;
    private boolean longSleepWake;
    private long sleptAt;
    private long remapUntilMs;
    private String remapTargetPkg;
    private final BroadcastReceiver screenEvents = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                sleptAt = SystemClock.elapsedRealtime();
                longSleepWake = false;
                handler.removeCallbacks(unseenWake);
                hideTimerPill();
                if (TvTimer.isActive(c)) {
                    log("screen off -> canceling active TV timer");
                    TvTimer.cancel(c);
                }
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long sleptMs = sleptAt > 0 ? now - sleptAt : 0;
            sleptAt = 0;
            boolean longSleep = sleptMs >= LONG_SLEEP_MS;
            wokeAt = now;
            handler.removeCallbacks(unseenWake);
            Home.stayHome = false;
            log(longSleep ? "screen on after long sleep (" + (sleptMs / 60_000L) + "m)" : "screen on");
            if (Home.inFront) Home.woke();
            else if (!paused && onAmazonHome) launchWhenCovered();
            else if (!paused && (lastSawHome || longSleep)) {
                longSleepWake = longSleep;
                handler.postDelayed(unseenWake, UNSEEN_WAKE_MS);
            }
        }
    };

    /** Lets Amazon's home stay on screen until the user leaves it. */
    static void pause() {
        paused = true;
        if (running != null) running.cancelRetry();
        Keeper.pause();
    }

    static void home(Context c) {
        home(c, 0);
    }

    static int takeTimeUp() {
        int m = pendingTimeUpMin;
        pendingTimeUpMin = 0;
        return m;
    }

    static void handleTimer(Context c, String action) {
        Guard g = running;
        if (TvTimer.ACTION_WARN_5.equals(action)) {
            if (g != null) g.showTimerPill(c.getString(R.string.timer_warn_5), 6000L);
            return;
        }
        if (TvTimer.ACTION_WARN_1.equals(action)) {
            if (g != null) g.showTimerPill(c.getString(R.string.timer_warn_1), 7000L);
            return;
        }
        if (TvTimer.ACTION_EXPIRE.equals(action)) {
            int dur = TvTimer.consumeExpired(c);
            pendingTimeUpMin = dur;
            if (g != null) {
                g.log("TV timer expired (" + dur + "m) -> pausing media and returning home");
                g.hideTimerPill();
            }
            paused = false;
            TvTimer.pauseMedia(c);
            if (Home.inFront) {
                Home.showTimeUpIfFront(dur);
            } else if (g != null) {
                g.launchWhenCovered();
            } else {
                home(c, 0);
            }
        }
    }

    private void showTimerPill(String text, long durationMs) {
        handler.post(() -> {
            if (running != this) return;
            try {
                WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                if (wm == null) return;
                if (timerPill == null) {
                    timerPill = Ui.text(this, 16, Ui.TEXT, Ui.MEDIUM);
                    timerPill.setPadding(Ui.dp(this, 20), Ui.dp(this, 11), Ui.dp(this, 20), Ui.dp(this, 11));
                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            WindowManager.LayoutParams.WRAP_CONTENT,
                            WindowManager.LayoutParams.WRAP_CONTENT,
                            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                            PixelFormat.TRANSLUCENT);
                    lp.gravity = Gravity.TOP | Gravity.END;
                    lp.x = Ui.dp(this, 48);
                    lp.y = Ui.dp(this, 36);
                    lp.windowAnimations = 0;
                    timerPill.setVisibility(View.GONE);
                    wm.addView(timerPill, lp);
                }
                boolean classics = "classics".equals(Config.get(this).get(Config.HERO_MODE, "picks"));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(classics ? 0xD916100A : 0xCC14161C);
                bg.setCornerRadius(Ui.dp(this, 20));
                bg.setStroke(Ui.dp(this, 1), classics ? 0x88C99A49 : 0x44FFFFFF);
                timerPill.setBackground(bg);
                timerPill.setTextColor(classics ? Ui.CLASSICS_CREAM : Ui.TEXT);
                timerPill.setText(text);
                timerPill.setVisibility(View.VISIBLE);
                handler.removeCallbacks(hideTimerPill);
                handler.postDelayed(hideTimerPill, durationMs);
            } catch (RuntimeException e) {
                log("timerPill failed: " + e);
            }
        });
    }

    private void hideTimerPill() {
        handler.removeCallbacks(hideTimerPill);
        if (timerPill != null) timerPill.setVisibility(View.GONE);
    }

    private static void home(Context c, long delayMs) {
        AlarmManager alarms = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs,
                launch(c));
    }

    /** Drops a queued launch, so it cannot pull the user back after they opened an app. */
    static void arrived(Context c) {
        AlarmManager alarms = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        alarms.cancel(launch(c));
        if (running != null) running.handler.removeCallbacks(running.unseenWake);
    }

    /** Called once our home window is on screen. */
    static void shown() {
        if (running != null) {
            running.handler.removeCallbacks(running.unseenWake);
            running.uncover();
        }
    }

    static boolean powerMenu() {
        Guard g = running;
        return g != null && g.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
    }

    private static PendingIntent launch(Context c) {
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .setClass(c, Home.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT,
                ActivityOptions.makeCustomAnimation(c, 0, 0).toBundle());
    }

    static void amazon(Context c) {
        pause();
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .setPackage(AMAZON).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            c.startActivity(i);
        } catch (ActivityNotFoundException e) {
            paused = false;
        }
    }

    @Override
    protected void onServiceConnected() {
        running = this;
        View view = new View(this);
        view.setVisibility(View.GONE);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.OPAQUE);
        lp.windowAnimations = 0;
        ((WindowManager) getSystemService(WINDOW_SERVICE)).addView(view, lp);
        cover = view;
        IntentFilter screenFilter = new IntentFilter(Intent.ACTION_SCREEN_ON);
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenEvents, screenFilter);
        Filter.watch(this);
    }

    @Override
    public void onDestroy() {
        cancelRetry();
        clearPreDraw();
        hideTimerPill();
        handler.removeCallbacks(uncover);
        handler.removeCallbacks(launch);
        try {
            unregisterReceiver(screenEvents);
        } catch (IllegalArgumentException ignored) {
        }
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm != null) {
            if (cover != null) wm.removeView(cover);
            if (timerPill != null) wm.removeView(timerPill);
        }
        timerPill = null;
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkg = e.getPackageName(), cls = e.getClassName();
        if (pkg == null) return;
        log("window " + pkg + "/" + cls);
        if (!AMAZON.contentEquals(pkg)) {
            if ("com.android.systemui".contentEquals(pkg) || "android".contentEquals(pkg)) return;
            if (remapTargetPkg != null && remapTargetPkg.contentEquals(pkg)) {
                uncover();
                // Keep remapUntilMs alive for the full burst window: AppLaunchActivity's follow-up
                // AppDetailsActivity can still arrive ~1s AFTER the target app's splash frame!
                if (SystemClock.elapsedRealtime() >= remapUntilMs) {
                    remapUntilMs = 0L;
                    remapTargetPkg = null;
                }
            } else if (AMAZON_APPSTORE.contentEquals(pkg) && !paused && cls != null) {
                Config cfg = Config.get(this);
                cfg.refresh();
                String remap = cfg.get(Config.APPSTORE_REMAP, null);
                if (remap != null && !remap.trim().isEmpty()) {
                    String target = remap.trim();
                    long now = SystemClock.elapsedRealtime();
                    if (AMAZON_APPSTORE_LAUNCH.contentEquals(cls)) {
                        log("branded button AppLaunchActivity -> remapping to " + target);
                        remapUntilMs = now + REMAP_WINDOW_MS;
                        remapTargetPkg = target;
                        launchRemap(target);
                        return;
                    }
                    if (now < remapUntilMs && AMAZON_APPSTORE_DETAILS.contentEquals(cls)) {
                        log("swallowing follow-up AppDetailsActivity -> " + target);
                        launchRemap(target);
                        return;
                    }
                }
            }
            boolean own = getPackageName().contentEquals(pkg);
            if (own && !OwnWindow.showsWhatIsInFront(cls, View.class.getName(),
                    Home.class.getName(), Home.inFront)) return;
            cancelRetry();
            onAmazonHome = false;
            if (!AMAZON_SETTINGS.contentEquals(pkg) && !AMAZON_AMBIENT.contentEquals(pkg)) paused = false;
            lastSawHome = own && Home.class.getName().contentEquals(cls);
            if (!own) arrived(this);
            return;
        }
        lastSawHome = false;
        // Ambient Experience opens its picker through MenuNavigationHelperActivity (#262).
        if (cls != null && AMAZON_MENU.contentEquals(cls)) {
            paused = true;
            onAmazonHome = false;
            cancelRetry();
            return;
        }
        onAmazonHome = cls != null && AMAZON_HOME.contentEquals(cls);
        if (paused || !onAmazonHome) {
            cancelRetry();
            return;
        }
        homeRetry.request();
        retryHome();
    }

    /** Opens a remapped branded-button package (e.g. Peacock -> YouTube) immediately via system_server alarm. */
    private void launchRemap(String targetPkg) {
        Intent i = getPackageManager().getLeanbackLaunchIntentForPackage(targetPkg);
        if (i == null) i = getPackageManager().getLaunchIntentForPackage(targetPkg);
        if (i == null) {
            log("remap target not found: " + targetPkg);
            return;
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        PendingIntent pi = PendingIntent.getActivity(this, 2, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE,
                ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle());
        cover();
        AlarmManager alarms = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (alarms != null) {
            alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + SHOWN_DELAY_MS, pi);
        }
    }

    /** Retain a throttled HOME event: Fire OS may leave Amazon Home on top after a burst. */
    private void retryHome() {
        handler.removeCallbacks(retry);
        if (running != this || paused || !onAmazonHome || Home.inFront) {
            homeRetry.cancel();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (homeRetry.take(now)) launchWhenCovered();
        long delay = homeRetry.delay(now);
        if (delay >= 0) handler.postAtTime(retry, now + delay);
    }

    /** Ours lost the front to a window Guard never saw (#251) or Fire OS killed an app overnight. */
    private void unseenWake() {
        boolean fromLongSleep = longSleepWake;
        longSleepWake = false;
        if (running != this || paused || (!lastSawHome && !fromLongSleep) || onAmazonHome || Home.inFront) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && !pm.isInteractive()) return;
        log(fromLongSleep ? "woke after long sleep without home" : "woke behind a window never seen");
        launchWhenCovered();
    }

    private void cancelRetry() {
        longSleepWake = false;
        handler.removeCallbacks(retry);
        handler.removeCallbacks(unseenWake);
        homeRetry.cancel();
    }

    private void clearPreDraw() {
        if (pendingDraw != null && cover != null) {
            cover.getViewTreeObserver().removeOnPreDrawListener(pendingDraw);
        }
        pendingDraw = null;
    }

    /**
     * Shows the cover, then starts the launch once that window is visible to the window manager.
     * A cover that is already on screen (a repeat within {@link #COVER_MAX_MS}) gets no new draw
     * pass, so the launch goes out at once; otherwise it waits for the first pre-draw, which runs
     * after the window's relayout. A short fallback covers a window that never draws.
     */
    private void launchWhenCovered() {
        log("bringing dumbtv home up");
        clearPreDraw();
        handler.removeCallbacks(launch);
        if (cover == null) {
            home(this);
            return;
        }
        boolean shown = cover.getVisibility() == View.VISIBLE;
        cover();
        if (shown) {
            home(this);
            return;
        }
        final ViewTreeObserver observer = cover.getViewTreeObserver();
        pendingDraw = new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                clearPreDraw();
                handler.removeCallbacks(launch);
                home(Guard.this, SHOWN_DELAY_MS);
                return true;
            }
        };
        observer.addOnPreDrawListener(pendingDraw);
        handler.postDelayed(launch, LAUNCH_FALLBACK_MS);
    }

    /** The overlay window exists from service start; a GONE root keeps its surface hidden. */
    private void cover() {
        if (cover == null) return;
        cover.setBackgroundColor(Config.get(this).background());
        cover.setVisibility(View.VISIBLE);
        handler.removeCallbacks(uncover);
        handler.postDelayed(uncover, COVER_MAX_MS);
    }

    private void uncover() {
        clearPreDraw();
        handler.removeCallbacks(uncover);
        if (cover != null) cover.setVisibility(View.GONE);
    }

    /**
     * What Guard knew at each step, for `adb logcat -s dumbtv` and `dumpsys activity service
     * tv.dumbtv.home/.Guard` (which keeps the last {@link #TRACE_SIZE} lines after logcat wraps).
     */
    private void log(String what) {
        String msg = "guard: " + what + " (amazonHome=" + onAmazonHome + " paused=" + paused
                + " homeInFront=" + Home.inFront + " lastSawHome=" + lastSawHome + ")";
        Log.i("dumbtv", msg);
        synchronized (trace) {
            traceNow.setTime(System.currentTimeMillis());
            trace[traceNext++ % TRACE_SIZE] = traceDate.format(traceNow) + " " + msg;
        }
    }

    @Override
    protected void dump(FileDescriptor fd, PrintWriter writer, String[] args) {
        synchronized (trace) {
            int count = Math.min(traceNext, TRACE_SIZE);
            int start = traceNext - count;
            for (int i = 0; i < count; i++) {
                writer.println(trace[(start + i) % TRACE_SIZE]);
            }
        }
    }

    @Override
    public void onInterrupt() {}
}
