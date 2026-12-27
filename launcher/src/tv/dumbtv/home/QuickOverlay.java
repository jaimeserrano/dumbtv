package tv.dumbtv.home;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * In-window gallery-themed overlay hosting:
 *  - Bento Quick Menu (3×2 grid: Classics/Picks, TV Timer, Art Mode, Options, Settings, Sleep)
 *  - TV Timer preset picker (Off, 20m, 30m, 45m, 60m, 90m, 2h)
 *  - Whole-TV "Time's up — Are you still watching?" screen (default focus on Stop & Stay Home,
 *    +15m / +30m extend, and 2-minute idle fallback into Art Mode).
 */
final class QuickOverlay extends FrameLayout {
    enum Mode { NONE, BENTO, TIMER, TIME_UP }

    interface Callbacks {
        boolean isClassics();
        boolean hasClassics();
        boolean isArtEnabled();
        int accent();
        void onToggleClassics();
        void onShuffleHero();
        void onOpenArt();
        void onOpenOptions();
        void onOpenSettings();
        void onOpenSleep();
        void onTimerSet(int minutes);
        void onTimeUpStop();
        void onTimeUpExtend(int minutes);
        void onTimeUpRest();
        void onClosed();
    }

    private final Handler ui;
    private final Callbacks cb;
    private final FrameLayout card;
    private final List<View> gridTiles = new ArrayList<>();
    private final List<TextView> presetBtns = new ArrayList<>();
    private Mode mode = Mode.NONE;
    private int expiredMinutes = TvTimer.DEFAULT_PRESET_MIN;
    private long restDeadlineMs;
    private TextView restCountdown;

    private final Runnable restTick = new Runnable() {
        @Override
        public void run() {
            if (mode != Mode.TIME_UP) return;
            long left = restDeadlineMs - System.currentTimeMillis();
            if (left <= 0L) {
                hide(false);
                cb.onTimeUpRest();
                return;
            }
            if (restCountdown != null) {
                restCountdown.setText(getContext().getString(
                        R.string.time_up_rest_countdown, TvTimer.formatClock(left)));
            }
            ui.postDelayed(this, 1000L);
        }
    };

    QuickOverlay(Context c, Handler ui, Callbacks cb) {
        super(c);
        this.ui = ui;
        this.cb = cb;
        setVisibility(View.GONE);
        setClickable(true);
        setFocusable(false);

        card = new FrameLayout(c);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        addView(card, lp);
    }

    boolean isOpen() {
        return mode != Mode.NONE;
    }

    Mode mode() {
        return mode;
    }

    void showBento() {
        mode = Mode.BENTO;
        ui.removeCallbacks(restTick);
        renderBento();
        reveal();
    }

    void showTimerPicker() {
        mode = Mode.TIMER;
        ui.removeCallbacks(restTick);
        renderTimerPicker();
        reveal();
    }

    void showTimeUp(int durationMin) {
        expiredMinutes = durationMin > 0 ? durationMin : TvTimer.DEFAULT_PRESET_MIN;
        mode = Mode.TIME_UP;
        renderTimeUp();
        reveal();
        resetRestTimer();
    }

    void hide() {
        hide(true);
    }

    private void hide(boolean notify) {
        if (mode == Mode.NONE) return;
        mode = Mode.NONE;
        ui.removeCallbacks(restTick);
        animate().cancel();
        setVisibility(View.GONE);
        card.removeAllViews();
        gridTiles.clear();
        presetBtns.clear();
        restCountdown = null;
        if (notify) cb.onClosed();
    }

    boolean onBack() {
        if (mode == Mode.NONE) return false;
        if (mode == Mode.TIMER) {
            showBento();
            return true;
        }
        if (mode == Mode.TIME_UP) {
            hide(false);
            cb.onTimeUpStop();
            return true;
        }
        hide(true);
        return true;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (mode == Mode.TIME_UP && e.getAction() == KeyEvent.ACTION_DOWN) {
            resetRestTimer();
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public View focusSearch(View focused, int direction) {
        if (mode == Mode.BENTO && !gridTiles.isEmpty()) {
            int idx = gridTiles.indexOf(focused);
            if (idx >= 0) {
                int cols = 3;
                int count = gridTiles.size();
                int next = idx;
                if (direction == View.FOCUS_LEFT) {
                    next = (idx % cols > 0) ? idx - 1 : idx;
                } else if (direction == View.FOCUS_RIGHT) {
                    next = (idx % cols < cols - 1 && idx + 1 < count) ? idx + 1 : idx;
                } else if (direction == View.FOCUS_UP) {
                    next = idx >= cols ? idx - cols : idx;
                } else if (direction == View.FOCUS_DOWN) {
                    next = idx + cols < count ? idx + cols : idx;
                }
                return gridTiles.get(next);
            }
            return gridTiles.get(0);
        }
        View found = super.focusSearch(focused, direction);
        if (found != null && isDescendant(found)) return found;
        return focused;
    }

    private boolean isDescendant(View v) {
        View cur = v;
        while (cur != null) {
            if (cur == this) return true;
            if (!(cur.getParent() instanceof View)) break;
            cur = (View) cur.getParent();
        }
        return false;
    }

    private void resetRestTimer() {
        restDeadlineMs = System.currentTimeMillis() + TvTimer.REST_IDLE_MS;
        ui.removeCallbacks(restTick);
        restTick.run();
    }

    private void reveal() {
        boolean firstShow = getVisibility() != View.VISIBLE;
        setVisibility(View.VISIBLE);
        if (firstShow) {
            setAlpha(0f);
            card.setScaleX(0.95f);
            card.setScaleY(0.95f);
            animate().alpha(1f).setDuration(160).start();
            card.animate().scaleX(1f).scaleY(1f).setDuration(180).start();
        }
    }

    private void applyBackdropAndCard(boolean classics) {
        setBackgroundColor(classics ? 0xC80E0905 : 0xBC08090C);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(classics ? 0xE616100A : 0xE615171C);
        bg.setCornerRadius(dp(24));
        bg.setStroke(dp(1), classics ? 0x55C99A49 : 0x26FFFFFF);
        card.setBackground(bg);
        card.setPadding(dp(34), dp(28), dp(34), dp(30));
    }

    private void renderBento() {
        Context c = getContext();
        boolean classics = cb.isClassics();
        int accent = classics ? Ui.CLASSICS_GOLD : cb.accent();
        int titleCol = classics ? Ui.CLASSICS_CREAM : Ui.TEXT;
        int mutedCol = classics ? Ui.CLASSICS_MUTED : Ui.MUTED;
        applyBackdropAndCard(classics);

        card.removeAllViews();
        gridTiles.clear();

        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);

        // Header bar
        LinearLayout header = new LinearLayout(c);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = Ui.text(c, 13, mutedCol, Ui.MEDIUM);
        heading.setText(c.getString(R.string.bento_title).toUpperCase());
        heading.setLetterSpacing(0.16f);
        TextView hint = Ui.text(c, 12, classics ? 0x99BFA06A : 0x77FFFFFF, Ui.MEDIUM);
        hint.setText(c.getString(R.string.bento_back_hint));
        header.addView(heading, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(hint);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hLp.bottomMargin = dp(20);
        root.addView(header, hLp);

        // 3×2 tile specs
        long leftMs = TvTimer.remainingMs(c);
        String timerSub = leftMs > 0
                ? c.getString(R.string.timer_status_left, TvTimer.formatBadge(leftMs))
                : c.getString(R.string.timer_off);

        int modeShape = classics ? R.drawable.chip_picks : R.drawable.chip_classics;
        int modeMark = classics ? R.drawable.chip_picks_mark : R.drawable.chip_classics_mark;
        String modeLabel = c.getString(classics ? R.string.picks : R.string.classics);
        String modeSub = c.getString(classics ? R.string.bento_to_picks : R.string.bento_to_classics);
        boolean hasClassics = cb.hasClassics();

        LinearLayout row1 = new LinearLayout(c);
        LinearLayout row2 = new LinearLayout(c);
        LinearLayout.LayoutParams r2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2Lp.topMargin = dp(14);

        View tMode = bentoTile(modeLabel, modeSub, modeShape, modeMark, accent, classics,
                hasClassics, false, () -> {
                    hide(true);
                    cb.onToggleClassics();
                });
        tMode.setLongClickable(true);
        tMode.setOnLongClickListener(v -> {
            hide(true);
            cb.onShuffleHero();
            return true;
        });
        View tTimer = bentoTile(c.getString(R.string.bento_timer), timerSub,
                R.drawable.chip_timer, R.drawable.chip_timer_mark, accent, classics,
                true, leftMs > 0, this::showTimerPicker);
        View tArt = bentoTile(c.getString(R.string.bento_art_mode), c.getString(R.string.bento_art_sub),
                R.drawable.chip_art, R.drawable.chip_art_mark, accent, classics,
                cb.isArtEnabled(), false, () -> {
                    hide(true);
                    cb.onOpenArt();
                });
        View tOpt = bentoTile(c.getString(R.string.options), c.getString(R.string.bento_options_sub),
                R.drawable.chip_options, R.drawable.chip_options_mark, accent, classics,
                true, false, () -> {
                    hide(true);
                    cb.onOpenOptions();
                });
        View tSet = bentoTile(c.getString(R.string.settings), c.getString(R.string.bento_settings_sub),
                R.drawable.chip_settings, R.drawable.chip_settings_mark, accent, classics,
                true, false, () -> {
                    hide(true);
                    cb.onOpenSettings();
                });
        View tSleep = bentoTile(c.getString(R.string.bento_sleep), c.getString(R.string.bento_sleep_sub),
                R.drawable.chip_sleep, R.drawable.chip_sleep_mark, accent, classics,
                true, false, () -> {
                    hide(true);
                    cb.onOpenSleep();
                });

        addRowTile(row1, tMode, false);
        addRowTile(row1, tTimer, true);
        addRowTile(row1, tArt, true);
        addRowTile(row2, tOpt, false);
        addRowTile(row2, tSet, true);
        addRowTile(row2, tSleep, true);

        root.addView(row1);
        root.addView(row2, r2Lp);
        card.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Default focus: Classics/Picks toggle (muscle memory: Up -> OK -> OK)
        View focusTarget = hasClassics ? tMode : tTimer;
        focusTarget.post(focusTarget::requestFocus);
    }

    private void addRowTile(LinearLayout row, View tile, boolean gapLeft) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(236), dp(124));
        if (gapLeft) lp.leftMargin = dp(14);
        row.addView(tile, lp);
        gridTiles.add(tile);
    }

    private View bentoTile(String title, String subtitle, int shapeRes, int markRes,
                           int accent, boolean classics, boolean enabled,
                           boolean highlightSub, Runnable onClick) {
        Context c = getContext();
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(20), dp(16), dp(20), dp(16));
        box.setFocusable(enabled);
        box.setClickable(enabled);
        box.setAlpha(enabled ? 1f : 0.4f);

        int idleBg = classics ? 0x55221810 : 0x18FFFFFF;
        int idleStroke = classics ? 0x33C99A49 : 0x1AFFFFFF;
        int focusBg = classics ? Ui.CLASSICS_GOLD : accent;
        int focusText = classics ? Ui.CLASSICS_INK : Ui.ink(accent);
        int idleTitle = classics ? Ui.CLASSICS_CREAM : Ui.TEXT;
        int idleSub = highlightSub
                ? (classics ? Ui.CLASSICS_GOLD_LIGHT : accent)
                : (classics ? 0xB3BFA06A : 0x99FFFFFF);

        GradientDrawable idle = new GradientDrawable();
        idle.setColor(idleBg);
        idle.setCornerRadius(dp(16));
        idle.setStroke(dp(1), idleStroke);

        GradientDrawable focused = new GradientDrawable();
        focused.setColor(focusBg);
        focused.setCornerRadius(dp(16));

        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] {android.R.attr.state_focused}, focused);
        bg.addState(new int[0], idle);
        box.setBackground(bg);

        ImageView icon = new ImageView(c);
        int iconSize = dp(26);
        Drawable dIdle = Ui.chipIcon(c.getDrawable(shapeRes), c.getDrawable(markRes),
                accent, classics ? Ui.CLASSICS_GOLD_LIGHT : Ui.CHIP_TEXT, focusText, iconSize);
        icon.setImageDrawable(dIdle);
        icon.setDuplicateParentStateEnabled(true);
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(iconSize, iconSize);
        iLp.bottomMargin = dp(12);
        box.addView(icon, iLp);

        TextView tvTitle = Ui.text(c, 18, idleTitle, Ui.MEDIUM);
        tvTitle.setText(title);
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(tvTitle);

        TextView tvSub = Ui.text(c, 13, idleSub, Ui.MEDIUM);
        tvSub.setText(subtitle);
        tvSub.setSingleLine(true);
        tvSub.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.topMargin = dp(4);
        box.addView(tvSub, sLp);

        box.setOnFocusChangeListener((v, has) -> {
            tvTitle.setTextColor(has ? focusText : idleTitle);
            tvSub.setTextColor(has ? Color.argb(205, Color.red(focusText),
                    Color.green(focusText), Color.blue(focusText)) : idleSub);
            v.animate().scaleX(has ? 1.035f : 1f).scaleY(has ? 1.035f : 1f).setDuration(110).start();
        });
        box.setOnClickListener(v -> {
            if (enabled) onClick.run();
        });
        return box;
    }

    private void renderTimerPicker() {
        Context c = getContext();
        boolean classics = cb.isClassics();
        int accent = classics ? Ui.CLASSICS_GOLD : cb.accent();
        int titleCol = classics ? Ui.CLASSICS_CREAM : Ui.TEXT;
        int mutedCol = classics ? Ui.CLASSICS_MUTED : Ui.MUTED;
        int idleBg = classics ? 0x55221810 : 0x1AFFFFFF;
        int idleText = classics ? Ui.CLASSICS_GOLD_LIGHT : Ui.TEXT;
        int focusText = classics ? Ui.CLASSICS_INK : Ui.ink(accent);
        applyBackdropAndCard(classics);

        card.removeAllViews();
        presetBtns.clear();

        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);

        long leftMs = TvTimer.remainingMs(c);
        TextView heading = Ui.text(c, 13, mutedCol, Ui.MEDIUM);
        heading.setText(c.getString(R.string.bento_timer).toUpperCase());
        heading.setLetterSpacing(0.16f);
        root.addView(heading);

        TextView sub = Ui.text(c, 22, titleCol, Ui.LIGHT);
        sub.setText(leftMs > 0
                ? c.getString(R.string.timer_active_header, TvTimer.formatBadge(leftMs))
                : c.getString(R.string.timer_pick_prompt));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.topMargin = dp(8);
        sLp.bottomMargin = dp(22);
        root.addView(sub, sLp);

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int lastPreset = TvTimer.lastPreset(c);
        TextView defaultFocus = null;
        for (int i = 0; i < TvTimer.PRESETS.length; i++) {
            final int mins = TvTimer.PRESETS[i];
            TextView btn = Ui.text(c, 17, idleText, Ui.MEDIUM);
            btn.setText(mins == 0 ? c.getString(R.string.timer_off) : TvTimer.formatPreset(mins));
            btn.setGravity(Gravity.CENTER);
            btn.setSingleLine(true);
            btn.setMinWidth(dp(80));
            btn.setPadding(dp(18), dp(14), dp(18), dp(14));
            btn.setFocusable(true);
            btn.setClickable(true);
            Ui.focusStyle(btn, accent, idleBg, dp(14), idleText, focusText);
            btn.setOnFocusChangeListener((v, has) ->
                    v.animate().scaleX(has ? 1.06f : 1f).scaleY(has ? 1.06f : 1f).setDuration(110).start());
            btn.setOnClickListener(v -> {
                hide(true);
                cb.onTimerSet(mins);
            });
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) bLp.leftMargin = dp(10);
            row.addView(btn, bLp);
            presetBtns.add(btn);
            if (mins == lastPreset) defaultFocus = btn;
        }
        root.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView footnote = Ui.text(c, 13, classics ? 0xA6BFA06A : 0x88FFFFFF, Ui.MEDIUM);
        footnote.setText(c.getString(R.string.timer_footnote));
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fLp.topMargin = dp(20);
        root.addView(footnote, fLp);

        card.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final View target = defaultFocus != null ? defaultFocus : presetBtns.get(0);
        target.post(target::requestFocus);
    }

    private void renderTimeUp() {
        Context c = getContext();
        boolean classics = cb.isClassics();
        int accent = classics ? Ui.CLASSICS_GOLD : cb.accent();
        int titleCol = classics ? Ui.CLASSICS_CREAM : Ui.TEXT;
        int mutedCol = classics ? Ui.CLASSICS_MUTED : Ui.MUTED;
        int idleBg = classics ? 0x55221810 : 0x1AFFFFFF;
        int idleText = classics ? Ui.CLASSICS_GOLD_LIGHT : Ui.TEXT;
        int focusText = classics ? Ui.CLASSICS_INK : Ui.ink(accent);
        applyBackdropAndCard(classics);

        card.removeAllViews();

        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setMinimumWidth(dp(640));

        ImageView icon = new ImageView(c);
        int iconSize = dp(44);
        icon.setImageDrawable(Ui.chipIcon(c.getDrawable(R.drawable.chip_timer),
                c.getDrawable(R.drawable.chip_timer_mark),
                accent, classics ? Ui.CLASSICS_GOLD_LIGHT : Ui.TEXT, focusText, iconSize));
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(iconSize, iconSize);
        iLp.bottomMargin = dp(16);
        root.addView(icon, iLp);

        TextView headline = Ui.text(c, 36, titleCol, Ui.LIGHT);
        headline.setText(c.getString(R.string.time_up_title));
        root.addView(headline);

        TextView body = Ui.text(c, 18, mutedCol, Ui.MEDIUM);
        body.setText(c.getString(R.string.time_up_body, expiredMinutes));
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = dp(10);
        bLp.bottomMargin = dp(30);
        root.addView(body, bLp);

        LinearLayout btns = new LinearLayout(c);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER);

        TextView stopBtn = actionButton(c.getString(R.string.time_up_stop),
                accent, idleBg, idleText, focusText, () -> {
                    hide(false);
                    cb.onTimeUpStop();
                });
        TextView plus15 = actionButton(c.getString(R.string.time_up_plus_15),
                accent, idleBg, idleText, focusText, () -> {
                    hide(false);
                    cb.onTimeUpExtend(15);
                });
        TextView plus30 = actionButton(c.getString(R.string.time_up_plus_30),
                accent, idleBg, idleText, focusText, () -> {
                    hide(false);
                    cb.onTimeUpExtend(30);
                });

        btns.addView(stopBtn);
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gLp.leftMargin = dp(14);
        btns.addView(plus15, gLp);
        LinearLayout.LayoutParams gLp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gLp2.leftMargin = dp(14);
        btns.addView(plus30, gLp2);
        root.addView(btns, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        restCountdown = Ui.text(c, 13, classics ? 0x99BFA06A : 0x80FFFFFF, Ui.MEDIUM);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = dp(24);
        root.addView(restCountdown, cLp);

        card.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Key UX choice: default focus on "Stop & Stay Home" to gently break autopilot bingeing
        stopBtn.post(stopBtn::requestFocus);
    }

    private TextView actionButton(String label, int accent, int idleBg, int idleText,
                                  int focusText, Runnable onClick) {
        TextView btn = Ui.text(getContext(), 17, idleText, Ui.MEDIUM);
        btn.setText(label);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(26), dp(14), dp(26), dp(14));
        btn.setFocusable(true);
        btn.setClickable(true);
        Ui.focusStyle(btn, accent, idleBg, dp(16), idleText, focusText);
        btn.setOnFocusChangeListener((v, has) ->
                v.animate().scaleX(has ? 1.05f : 1f).scaleY(has ? 1.05f : 1f).setDuration(110).start());
        btn.setOnClickListener(v -> onClick.run());
        return btn;
    }

    private int dp(float v) {
        return Ui.dp(getContext(), v);
    }
}
