package tv.dumbtv.home;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Receives exact alarms from {@link TvTimer} (5m warning, 1m warning, expire) and delegates
 * overlay / home handoff to {@link Guard}.
 */
public final class TimerReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        Guard.handleTimer(context.getApplicationContext(), intent.getAction());
    }
}
