package com.b1t.tvcast;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.IBinder;
import android.util.Log;

import com.b1t.tvcast.core.CastServer;

import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * Keeps the LAN server running while other apps (e.g. YouTube) are in front, so a
 * phone can always send the next thing. Started by the activity and at boot.
 */
public class CastService extends Service {
    static final String TAG = "TVCast";
    private static final String CHANNEL = "tvcast";
    private static final int[][] PORTS = {{8080, 8443}, {8090, 8453}, {8180, 8543}};

    private static volatile CastServer server;
    private WifiManager.WifiLock wifiLock;

    /** Starts the server if needed. Slow the first time (TLS key generation): call off the UI thread. */
    static synchronized CastServer ensure(Context ctx) throws IOException {
        if (server != null) return server;
        final Context app = ctx.getApplicationContext();
        IOException last = null;
        for (int[] p : PORTS) {
            CastServer s = new CastServer(path -> {
                try {
                    return app.getAssets().open("web/" + path);
                } catch (FileNotFoundException e) {
                    return null;
                }
            }, app.getFilesDir(), new CastServer.Listener() {
                @Override public void wakeReceiver() {
                    Intent i = new Intent(app, MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                    try {
                        app.startActivity(i);
                    } catch (Exception e) {
                        Log.w(TAG, "could not bring receiver up", e);
                    }
                }

                @Override public void log(String msg) {
                    Log.i(TAG, msg);
                }
            }, p[0], p[1]);
            try {
                s.start();
                server = s;
                return s;
            } catch (IOException e) {
                last = e;
                s.stop();
            }
        }
        throw last;
    }

    static CastServer get() {
        return server;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "TV Cast", NotificationManager.IMPORTANCE_MIN));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("TV Cast is ready")
                .setContentText("Open the TV Cast app to see the address and PIN")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        startForeground(1, n);

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tvcast");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
        new Thread(() -> {
            try {
                ensure(this);
            } catch (IOException e) {
                Log.e(TAG, "server failed to start", e);
            }
        }, "tvcast-start").start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
