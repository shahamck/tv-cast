package com.b1t.tvcast;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the server when the TV boots, so phones can cast without opening the app first. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            context.startForegroundService(new Intent(context, CastService.class));
        }
    }
}
