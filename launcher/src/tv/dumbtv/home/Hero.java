package tv.dumbtv.home;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * The library banner: a wide picture of a title the owner picked, cross-fading to the next one
 * every few seconds with a slow zoom. OK opens the title in its app, left and right step
 * through the titles. Only the picture on screen and the one fading in are kept in memory.
 */
final class Hero extends FrameLayout {
    static final long INTERVAL_MS = 8000, AFTER_KEY_MS = 15000, FADE_MS = 900;
    static final long SHUFFLE_MS = 30L * 60_000L;
    static final int MAX_VISIBLE = 8;
    static final int COLLAPSED_DP = 44, EXPANDED_DP = 202;
    private static final float ZOOM = 1.08f;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Handler ui;
    private final ExecutorService io;
    private final FrameLayout expandedLayer;
    private FrameLayout overlayHost;
    private final LinearLayout pillLayer;
    private final TextView pillTag, pillTitle, pillApp;
    private final LinearLayout pillDots;
    private final GradientDrawable pillBg = new GradientDrawable();
    private final GradientDrawable tagBg = new GradientDrawable();
    private final ImageView[] images = new ImageView[2];
    private final ObjectAnimator[] zooms = new ObjectAnimator[2];
    private final TextView title, sub;
    private final LinearLayout dots;
    private final LinearLayout caption;
    private final GradientDrawable ring = new GradientDrawable();
    private List<Library.Entry> allEntries = new ArrayList<>();
    private List<Library.Entry> entries = new ArrayList<>();
    private String entriesKey = "";
    private int index, top = -1, generation, baseAccent = 0xFFFFFFFF;
    private boolean classicsStyle;
    private long lastShuffledAt;
    private final Random rng = new Random();
    private boolean running;
    private ObjectAnimator fade;
    private static final PathInterpolator EASE_OUT = new PathInterpolator(0.22f, 1f, 0.36f, 1f);
    private static final PathInterpolator EASE_IN_OUT = new PathInterpolator(0.4f, 0f, 0.2f, 1f);

    private final Runnable advance = new Runnable() {
        @Override
        public void run() {
            if (!running || entries.size() < 2) return;
            if (maybeShuffle()) {
                ui.postDelayed(this, INTERVAL_MS);
                return;
            }
            show(index + 1, true);
            ui.postDelayed(this, INTERVAL_MS);
        }
    };

    Hero(Context c, Handler ui, ExecutorService io) {
        super(c);
        this.ui = ui;
        this.io = io;
        setFocusable(true);
        setClickable(true);
        setLongClickable(true);
        final float radius = dp(14);
        pillBg.setColor(Ui.CHIP_IDLE);
        pillBg.setCornerRadius(radius);
        setBackground(pillBg);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radius);
            }
        });
        setClipToOutline(true);

        expandedLayer = new FrameLayout(c);
        expandedLayer.setFocusable(false);
        expandedLayer.setClickable(false);
        expandedLayer.setBackgroundColor(Ui.SURFACE);
        expandedLayer.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radius);
            }
        });
        expandedLayer.setClipToOutline(true);
        expandedLayer.setForeground(ring);
        expandedLayer.setAlpha(0f);
        expandedLayer.setVisibility(INVISIBLE);

        for (int i = 0; i < 2; i++) {
            ImageView v = new ImageView(c);
            v.setScaleType(ImageView.ScaleType.CENTER_CROP);
            v.setAlpha(0f);
            images[i] = v;
            expandedLayer.addView(v, new LayoutParams(MATCH, MATCH));
        }

        View side = new View(c);
        side.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[] {0xD0000000, 0x60000000, 0x00000000}));
        expandedLayer.addView(side, new LayoutParams(MATCH, MATCH));
        View bottom = new View(c);
        bottom.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[] {0xB0000000, 0x00000000}));
        expandedLayer.addView(bottom, new LayoutParams(MATCH, MATCH));

        caption = new LinearLayout(c);
        caption.setOrientation(LinearLayout.VERTICAL);
        title = Ui.text(c, 28, Ui.TEXT, Ui.MEDIUM);
        title.setSingleLine();
        title.setShadowLayer(dp(6), 0, 0, 0x99000000);
        sub = Ui.text(c, 13, Ui.MUTED, Ui.MEDIUM);
        sub.setLetterSpacing(0.06f);
        sub.setPadding(0, dp(8), 0, 0);
        caption.addView(title, new LinearLayout.LayoutParams(WRAP, WRAP));
        caption.addView(sub, new LinearLayout.LayoutParams(WRAP, WRAP));
        LayoutParams capLp = new LayoutParams(dp(520), WRAP, Gravity.BOTTOM | Gravity.START);
        capLp.leftMargin = dp(28);
        capLp.bottomMargin = dp(22);
        expandedLayer.addView(caption, capLp);

        dots = new LinearLayout(c);
        LayoutParams dotLp = new LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.END);
        dotLp.rightMargin = dp(24);
        dotLp.bottomMargin = dp(26);
        expandedLayer.addView(dots, dotLp);

        // Collapsed sleek frosted pill shown while browsing the Apps dock, leaving the painting open.
        pillLayer = new LinearLayout(c);
        pillLayer.setOrientation(LinearLayout.HORIZONTAL);
        pillLayer.setGravity(Gravity.CENTER_VERTICAL);
        pillLayer.setPadding(dp(20), 0, dp(20), 0);
        pillTag = Ui.text(c, 10, Ui.TEXT, Ui.MEDIUM);
        pillTag.setText("\u2726 " + c.getString(R.string.hero_picks));
        pillTag.setLetterSpacing(0.14f);
        pillTag.setPadding(dp(10), dp(4), dp(10), dp(4));
        tagBg.setColor(0x26FFFFFF);
        tagBg.setCornerRadius(dp(9));
        pillTag.setBackground(tagBg);
        pillTag.setShadowLayer(dp(3), 0, dp(1), 0x88000000);
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        tagLp.rightMargin = dp(14);
        pillLayer.addView(pillTag, tagLp);

        pillTitle = Ui.text(c, 15, Ui.TEXT, Ui.MEDIUM);
        pillTitle.setSingleLine();
        pillTitle.setEllipsize(TextUtils.TruncateAt.END);
        pillTitle.setShadowLayer(dp(4), 0, dp(1), 0xCC000000);
        LinearLayout.LayoutParams ptLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        ptLp.rightMargin = dp(10);
        pillLayer.addView(pillTitle, ptLp);

        pillApp = Ui.text(c, 12, Ui.CHIP_TEXT, Ui.MEDIUM);
        pillApp.setSingleLine();
        pillApp.setLetterSpacing(0.08f);
        pillApp.setShadowLayer(dp(4), 0, dp(1), 0xBB000000);
        pillLayer.addView(pillApp, new LinearLayout.LayoutParams(0, WRAP, 1f));

        pillDots = new LinearLayout(c);
        pillDots.setGravity(Gravity.CENTER_VERTICAL);
        pillLayer.addView(pillDots, new LinearLayout.LayoutParams(WRAP, WRAP));
        addView(pillLayer, new LayoutParams(MATCH, MATCH));

        ring.setColor(0x00000000);
        ring.setCornerRadius(radius);
        setVisibility(GONE);
    }

    /** Attaches the GPU-animated expanded card into the root overlay so Apps row never moves. */
    void attachOverlay(FrameLayout root) {
        this.overlayHost = root;
        LayoutParams lp = new LayoutParams(MATCH, dp(EXPANDED_DP), Gravity.BOTTOM);
        lp.leftMargin = dp(56);
        lp.rightMargin = dp(56);
        root.addView(expandedLayer, lp);
    }

    void setAccent(int accent) {
        this.baseAccent = accent;
        ring.setStroke(dp(3), classicsStyle ? Ui.CLASSICS_GOLD : accent);
        refreshDots();
        expandedLayer.invalidate();
        invalidate();
    }

    /** Updates the collapsed pill's mode badge, palette (cool white vs dark espresso & burnished gold), and flip animation. */
    void setMode(String label, boolean classics, boolean animate) {
        this.classicsStyle = classics;
        String glyph = classics ? "\u2605 " : "\u2726 ";
        if (label != null && !label.isEmpty()) pillTag.setText(glyph + label);
        if (classics) {
            pillBg.setColor(Ui.CLASSICS_GLASS);
            pillBg.setStroke(dp(1), 0x55C99A49);
            tagBg.setColor(0x33C99A49);
            tagBg.setStroke(dp(1), 0x66C99A49);
            pillTag.setTextColor(Ui.CLASSICS_GOLD_LIGHT);
            pillTitle.setTextColor(Ui.CLASSICS_CREAM);
            pillApp.setTextColor(Ui.CLASSICS_MUTED);
            title.setTextColor(Ui.CLASSICS_CREAM);
            sub.setTextColor(Ui.CLASSICS_GOLD_LIGHT);
        } else {
            pillBg.setColor(Ui.CHIP_IDLE);
            pillBg.setStroke(0, 0);
            tagBg.setColor(0x26FFFFFF);
            tagBg.setStroke(0, 0);
            pillTag.setTextColor(Ui.TEXT);
            pillTitle.setTextColor(Ui.TEXT);
            pillApp.setTextColor(Ui.CHIP_TEXT);
            title.setTextColor(Ui.TEXT);
            sub.setTextColor(Ui.MUTED);
        }
        ring.setStroke(dp(3), classics ? Ui.CLASSICS_GOLD : baseAccent);
        refreshDots();
        if (animate && getVisibility() == VISIBLE && !hasFocus()) {
            pillLayer.animate().cancel();
            pillLayer.setAlpha(0f);
            pillLayer.setTranslationY(dp(9));
            pillLayer.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(240)
                    .setInterpolator(EASE_OUT)
                    .start();
        }
        expandedLayer.invalidate();
        invalidate();
    }

    /** Swaps in a new list; nothing reloads when the titles and pictures are the same. */
    void setEntries(List<Library.Entry> list) {
        StringBuilder k = new StringBuilder();
        for (Library.Entry e : list) k.append(e.key()).append('\n');
        String key = k.toString();
        if (key.equals(entriesKey)) return;
        entriesKey = key;
        allEntries = new ArrayList<>(list);
        entries = Library.selectSubset(allEntries, null, MAX_VISIBLE, rng);
        lastShuffledAt = SystemClock.elapsedRealtime();
        generation++;
        rebuildDots();
        if (entries.isEmpty()) {
            setVisibility(GONE);
            expandedLayer.animate().cancel();
            expandedLayer.setVisibility(INVISIBLE);
            expandedLayer.setAlpha(0f);
            for (ImageView v : images) v.setImageDrawable(null);
            top = -1;
            return;
        }
        setVisibility(VISIBLE);
        index = 0;
        show(0, false);
        reschedule(INTERVAL_MS);
    }

    boolean hasEntries() {
        return !entries.isEmpty();
    }

    /** Currently shown recommendation entry, or null when empty. */
    Library.Entry current() {
        return entries.isEmpty() || index < 0 || index >= entries.size() ? null : entries.get(index);
    }

    /** Immediately drops a watched/skipped entry from the live Hero banner and shows the next one. */
    void removeEntry(Library.Entry target) {
        if (target == null) return;
        String ck = Library.clickKey(target.pkg, target.title);
        allEntries.removeIf(e -> Library.clickKey(e.pkg, e.title).equals(ck));
        entries.removeIf(e -> Library.clickKey(e.pkg, e.title).equals(ck));
        // Top up visible subset from remaining pool if available
        if (entries.size() < MAX_VISIBLE && allEntries.size() > entries.size()) {
            List<Library.Entry> extra = Library.selectSubset(allEntries, entries, MAX_VISIBLE, rng);
            for (Library.Entry cand : extra) {
                if (entries.size() >= MAX_VISIBLE) break;
                boolean exists = false;
                for (Library.Entry cur : entries) {
                    if (cur.key().equals(cand.key())) { exists = true; break; }
                }
                if (!exists) entries.add(cand);
            }
        }
        StringBuilder k = new StringBuilder();
        for (Library.Entry e : allEntries) k.append(e.key()).append('\n');
        entriesKey = k.toString();
        generation++;
        rebuildDots();
        if (entries.isEmpty()) {
            setVisibility(GONE);
            expandedLayer.animate().cancel();
            expandedLayer.setVisibility(INVISIBLE);
            expandedLayer.setAlpha(0f);
            for (ImageView v : images) v.setImageDrawable(null);
            top = -1;
            return;
        }
        if (index >= entries.size()) index = 0;
        show(index, true);
        reschedule(INTERVAL_MS);
    }

    void start() {
        running = true;
        if (!maybeShuffle() && top >= 0) zoom(top);
        reschedule(INTERVAL_MS);
    }

    /** Picks a fresh shuffled subset (max 8) from the full pool every 30 minutes without disturbing focus. */
    private boolean maybeShuffle() {
        if (allEntries.size() < 2 || hasFocus()) return false;
        long now = SystemClock.elapsedRealtime();
        if (lastShuffledAt != 0 && now - lastShuffledAt < SHUFFLE_MS) return false;
        List<Library.Entry> next = Library.selectSubset(allEntries, entries, MAX_VISIBLE, rng);
        lastShuffledAt = now;
        if (next.isEmpty()) return false;
        entries = next;
        rebuildDots();
        index = 0;
        show(0, false);
        return true;
    }

    /** Immediately draws a fresh unseen 8-item subset on user request from the Bento menu. */
    boolean shuffleNow() {
        if (allEntries.size() < 2) return false;
        List<Library.Entry> next = Library.selectSubset(allEntries, entries, MAX_VISIBLE, rng);
        if (next.isEmpty()) return false;
        lastShuffledAt = SystemClock.elapsedRealtime();
        entries = next;
        rebuildDots();
        index = 0;
        show(0, true);
        pillLayer.animate().cancel();
        pillLayer.setAlpha(0f);
        pillLayer.setTranslationY(dp(6));
        pillLayer.animate().alpha(1f).translationY(0f).setDuration(220).setInterpolator(EASE_OUT).start();
        reschedule(INTERVAL_MS);
        return true;
    }

    void stop() {
        running = false;
        ui.removeCallbacks(advance);
        for (ObjectAnimator z : zooms) if (z != null) z.cancel();
    }

    void openCurrent() {
        if (entries.isEmpty()) return;
        Library.Entry e = entries.get(index);
        // As for the tile: the Guard would cover Amazon's home again the moment it opened (#215).
        if (Guard.AMAZON.equals(e.pkg)) Guard.pause();
        Library.open(getContext(), e);
    }

    private void reschedule(long delay) {
        ui.removeCallbacks(advance);
        if (running && entries.size() > 1) ui.postDelayed(advance, delay);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (entries.size() > 1
                && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            show(index + (code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1), true);
            reschedule(AFTER_KEY_MS);
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    protected void onFocusChanged(boolean has, int direction, Rect previous) {
        super.onFocusChanged(has, direction, previous);
        setExpanded(has);
        updateCaption();
    }

    private void alignOverlay() {
        if (overlayHost == null || overlayHost.getHeight() <= 0 || getHeight() <= 0) return;
        int[] rootLoc = new int[2], selfLoc = new int[2];
        overlayHost.getLocationInWindow(rootLoc);
        getLocationInWindow(selfLoc);
        int bottomFromRoot = Math.max(0, overlayHost.getHeight() - (selfLoc[1] - rootLoc[1] + getHeight()));
        LayoutParams lp = (LayoutParams) expandedLayer.getLayoutParams();
        if (lp.bottomMargin != bottomFromRoot) {
            lp.bottomMargin = bottomFromRoot;
            expandedLayer.setLayoutParams(lp);
        }
    }

    private void setExpanded(boolean expand) {
        expandedLayer.animate().cancel();
        pillLayer.animate().cancel();
        if (expand) {
            alignOverlay();
            int ew = expandedLayer.getWidth() > 0 ? expandedLayer.getWidth() : getWidth();
            int eh = expandedLayer.getHeight() > 0 ? expandedLayer.getHeight() : dp(EXPANDED_DP);
            expandedLayer.setPivotX(ew * 0.5f);
            expandedLayer.setPivotY(eh);
            if (expandedLayer.getVisibility() != VISIBLE) {
                expandedLayer.setAlpha(0f);
                expandedLayer.setScaleX(0.985f);
                expandedLayer.setScaleY(0.88f);
                expandedLayer.setTranslationY(dp(14));
                expandedLayer.setVisibility(VISIBLE);
            }
            expandedLayer.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationY(0f)
                    .setDuration(260)
                    .setInterpolator(EASE_OUT)
                    .withEndAction(null)
                    .start();
            pillLayer.animate().alpha(0f).setDuration(140).start();
        } else {
            int ew = expandedLayer.getWidth() > 0 ? expandedLayer.getWidth() : getWidth();
            int eh = expandedLayer.getHeight() > 0 ? expandedLayer.getHeight() : dp(EXPANDED_DP);
            expandedLayer.setPivotX(ew * 0.5f);
            expandedLayer.setPivotY(eh);
            expandedLayer.animate()
                    .alpha(0f)
                    .scaleX(0.985f)
                    .scaleY(0.90f)
                    .translationY(dp(12))
                    .setDuration(200)
                    .setInterpolator(EASE_IN_OUT)
                    .withEndAction(() -> expandedLayer.setVisibility(INVISIBLE))
                    .start();
            pillLayer.animate().alpha(1f).setDuration(200).setInterpolator(EASE_OUT).start();
        }
    }

    private void show(int i, boolean animate) {
        int n = entries.size();
        if (n == 0) return;
        index = ((i % n) + n) % n;
        final Library.Entry e = entries.get(index);
        final int g = ++generation;
        final int w = Math.max(getWidth(), getResources().getDisplayMetrics().widthPixels - dp(112));
        final int h = Math.max(getHeight(), dp(220));
        updateCaption();
        refreshDots();
        try {
            io.execute(() -> {
                final Bitmap b = decode(e.file, w, h);
                ui.post(() -> {
                    if (g == generation) present(b, animate);
                });
            });
        } catch (RejectedExecutionException closing) {
            // the activity is going away
        }
    }

    private void present(Bitmap b, boolean animate) {
        int next = top < 0 ? 0 : 1 - top;
        final ImageView in = images[next];
        final ImageView out = top < 0 ? null : images[top];
        in.setImageBitmap(b);
        // The incoming picture is drawn over the outgoing one while it fades in.
        expandedLayer.removeView(in);
        expandedLayer.addView(in, 1, new LayoutParams(MATCH, MATCH));
        if (out != null && expandedLayer.indexOfChild(out) != 0) {
            expandedLayer.removeView(out);
            expandedLayer.addView(out, 0, new LayoutParams(MATCH, MATCH));
        }
        top = next;
        if (fade != null) fade.cancel();
        if (!animate || out == null) {
            in.setAlpha(1f);
            if (out != null) {
                out.setAlpha(0f);
                out.setImageDrawable(null);
            }
        } else {
            // A fade cut short by a quick key press leaves the picture below half see-through.
            out.setAlpha(1f);
            in.setAlpha(0f);
            fade = ObjectAnimator.ofFloat(in, View.ALPHA, 0f, 1f);
            fade.setDuration(FADE_MS);
            fade.setInterpolator(new DecelerateInterpolator());
            fade.addListener(new AnimatorListenerAdapter() {
                private boolean cancelled;

                @Override
                public void onAnimationCancel(Animator a) {
                    cancelled = true;
                }

                @Override
                public void onAnimationEnd(Animator a) {
                    if (cancelled) return;
                    out.setAlpha(0f);
                    out.setImageDrawable(null);
                    if (zooms[1 - indexOf(in)] != null) zooms[1 - indexOf(in)].cancel();
                }
            });
            fade.start();
        }
        zoom(next);
    }

    private int indexOf(ImageView v) {
        return v == images[0] ? 0 : 1;
    }

    /** The slow push-in on the picture that is showing, alternating its direction. */
    private void zoom(int i) {
        ImageView v = images[i];
        if (zooms[i] != null) zooms[i].cancel();
        v.setPivotX(index % 2 == 0 ? v.getWidth() * 0.35f : v.getWidth() * 0.65f);
        v.setPivotY(v.getHeight() * 0.5f);
        if (!running) {
            v.setScaleX(1f);
            v.setScaleY(1f);
            return;
        }
        ObjectAnimator z = ObjectAnimator.ofPropertyValuesHolder(v,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, ZOOM),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, ZOOM));
        z.setDuration(INTERVAL_MS + FADE_MS * 2);
        z.setInterpolator(new LinearInterpolator());
        zooms[i] = z;
        z.start();
    }

    private void updateCaption() {
        if (entries.isEmpty()) return;
        Library.Entry e = entries.get(index);
        title.setText(e.title);
        String app = e.appLabel == null ? e.pkg : e.appLabel.toString();
        String appUpper = app.toUpperCase(java.util.Locale.ROOT);
        sub.setText(appUpper + "   ·   " + getContext().getString(R.string.hero_rate_hint));
        pillTitle.setText(e.title);
        pillApp.setText("·  " + appUpper);
        caption.setAlpha(0f);
        caption.animate().alpha(1f).setDuration(350).start();
    }

    private void rebuildDots() {
        dots.removeAllViews();
        pillDots.removeAllViews();
        if (entries.size() < 2) return;
        for (int i = 0; i < entries.size(); i++) {
            View d = new View(getContext());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(7), dp(7));
            lp.leftMargin = dp(7);
            dots.addView(d, lp);

            View pd = new View(getContext());
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(5), dp(5));
            plp.leftMargin = dp(5);
            pillDots.addView(pd, plp);
        }
        refreshDots();
    }

    private void refreshDots() {
        int activeDot = classicsStyle ? Ui.CLASSICS_GOLD : 0xFFFFFFFF;
        int idleDot = classicsStyle ? 0x55C99A49 : 0x55FFFFFF;
        int idlePillDot = classicsStyle ? 0x4CC99A49 : 0x44FFFFFF;
        for (int i = 0; i < dots.getChildCount(); i++) {
            boolean on = i == index;
            dots.getChildAt(i).setBackground(Ui.round(on ? activeDot : idleDot, dp(4)));
        }
        for (int i = 0; i < pillDots.getChildCount(); i++) {
            boolean on = i == index;
            pillDots.getChildAt(i).setBackground(Ui.round(on ? activeDot : idlePillDot, dp(3)));
        }
    }

    /** Decodes at about the size shown, without alpha: half the memory of a full-colour bitmap. */
    private static Bitmap decode(File f, int w, int h) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        o.inSampleSize = 1;
        while (o.outWidth / (o.inSampleSize * 2) >= w && o.outHeight / (o.inSampleSize * 2) >= h) {
            o.inSampleSize *= 2;
        }
        o.inJustDecodeBounds = false;
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(f.getPath(), o);
    }

    private int dp(float v) {
        return Ui.dp(getContext(), v);
    }
}
