package com.b1t.tvcast;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.b1t.tvcast.core.CastServer;

import java.util.Locale;

/**
 * Full-screen receiver. The UI and players live in a WebView showing the receiver
 * page served by {@link CastService}; this class adds what a web page can't do:
 * TV volume, handing YouTube links to the YouTube app, a full-screen browser
 * layer for web pages, and a native video layer ({@link NativePlayer}, ExoPlayer with
 * the TV's AC3 / DTS / HEVC decoders and audio-track switching) behind the transparent page.
 */
public class MainActivity extends Activity {
    private FrameLayout root;
    private WebView receiver;
    private WebView overlay; // arbitrary web pages; never gets the Native bridge
    private AudioManager audio;
    private boolean resumed;
    private int receiverPort;

    private NativePlayer nativePlayer;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        TextView hint = new TextView(this);
        hint.setText("Starting TV Cast…");
        hint.setTextColor(0xff8b8b88);
        hint.setTextSize(18);
        hint.setPadding(64, 48, 64, 48);
        root.addView(hint);
        setContentView(root);
        hideSystemUi();
        nativePlayer = new NativePlayer(this, root);

        startForegroundService(new Intent(this, CastService.class));
        new Thread(() -> {
            try {
                CastServer s = CastService.ensure(this);
                runOnUiThread(() -> showReceiver(s));
            } catch (Exception e) {
                Log.e(CastService.TAG, "start failed", e);
                runOnUiThread(() -> hint.setText("TV Cast couldn't start its server:\n" + e.getMessage()));
            }
        }, "tvcast-ui-start").start();
    }

    private void showReceiver(CastServer s) {
        if (isFinishing() || isDestroyed()) return;
        receiverPort = s.httpPort;
        receiver = new WebView(this);
        receiver.setBackgroundColor(Color.TRANSPARENT); // the page paints black; transparent over native video
        WebSettings ws = receiver.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        WebView.setWebContentsDebuggingEnabled(true); // chrome://inspect over adb
        receiver.setWebChromeClient(new WebChromeClient() {
            @Override public Bitmap getDefaultVideoPoster() {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888); // no grey play icon
            }
        });
        receiver.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return !isLocal(r.getUrl()); // the receiver page never navigates away
            }
        });
        receiver.addJavascriptInterface(new Bridge(), "Native");
        receiver.loadUrl("http://127.0.0.1:" + s.httpPort + "/receiver#k=" + s.receiverKey());
        root.removeAllViews();
        root.addView(receiver, new FrameLayout.LayoutParams(-1, -1));
        receiver.requestFocus();
    }

    private boolean isLocal(Uri u) {
        return "127.0.0.1".equals(u.getHost()) && u.getPort() == receiverPort;
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    // ------------------------------------------------------------ web page layer

    private void openOverlay(String url) {
        closeOverlay();
        overlay = new WebView(this);
        overlay.setBackgroundColor(Color.WHITE);
        WebSettings s = overlay.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        overlay.setWebChromeClient(new WebChromeClient());
        overlay.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String scheme = r.getUrl().getScheme();
                return !"http".equals(scheme) && !"https".equals(scheme); // no intent://, market:// …
            }
        });
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        overlay.loadUrl(url);
        overlay.requestFocus();
    }

    private void closeOverlay() {
        if (overlay == null) return;
        root.removeView(overlay);
        overlay.destroy();
        overlay = null;
        if (receiver != null) receiver.requestFocus();
    }

    // ------------------------------------------------------------ keys

    @Override
    public void onBackPressed() {
        if (overlay != null) {
            closeOverlay();
            if (receiver != null) receiver.evaluateJavascript("window.tvWebClosed && window.tvWebClosed()", null);
            return;
        }
        if (receiver == null) {
            super.onBackPressed();
            return;
        }
        receiver.evaluateJavascript("window.tvBack ? window.tvBack() : false", v -> {
            if (!"true".equals(v)) finish();
        });
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // Menu on the idle screen: forget every paired phone and show a new PIN.
        if (keyCode == KeyEvent.KEYCODE_MENU && overlay == null) {
            if (receiver != null) {
                receiver.evaluateJavascript("window.tvMenu ? window.tvMenu() : false", v -> {
                    if (!"true".equals(v)) showForgetDialog();
                });
            } else {
                showForgetDialog();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void showForgetDialog() {
        {
            new AlertDialog.Builder(this)
                    .setTitle("Forget paired devices?")
                    .setMessage("Every phone and computer will need the new PIN to connect again.")
                    .setPositiveButton("Forget all", (d, w) -> {
                        CastServer s = CastService.get();
                        if (s != null) s.resetPairing();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        hideSystemUi();
    }

    @Override protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override protected void onDestroy() {
        closeOverlay();
        nativePlayer.stop();
        if (receiver != null) {
            receiver.destroy();
            receiver = null;
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------ bridge for receiver.js

    private boolean startView(Uri uri, String mime, String pkg) {
        Intent i = new Intent(Intent.ACTION_VIEW);
        if (mime != null) i.setDataAndType(uri, mime);
        else i.setData(uri);
        if (pkg != null) i.setPackage(pkg);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    final class Bridge {
        @JavascriptInterface
        public boolean openExternal(String url) {
            Uri u = Uri.parse(url);
            String scheme = u.getScheme();
            if (!"http".equals(scheme) && !"https".equals(scheme)) return false;
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
            if (host.contains("youtube.com") || host.equals("youtu.be")) {
                if (startView(u, null, "com.google.android.youtube.tv")) return true;
                if (startView(u, null, "com.google.android.youtube")) return true;
            }
            return startView(u, null, null);
        }

        @JavascriptInterface
        public boolean playExternal(String url, String mime) {
            Uri u = Uri.parse(url);
            // Prefer the TV's own Mi player (plays MKV, AC3, DTS); otherwise any player that can.
            return startView(u, mime, "com.mitv.videoplayer") || startView(u, mime, null);
        }

        @JavascriptInterface
        public void openWeb(String url) {
            Uri u = Uri.parse(url);
            if (!"http".equals(u.getScheme()) && !"https".equals(u.getScheme())) return;
            runOnUiThread(() -> openOverlay(url));
        }

        @JavascriptInterface
        public void nativePlay(String url) {
            Uri u = Uri.parse(url);
            if (!"http".equals(u.getScheme()) && !"https".equals(u.getScheme())) return;
            runOnUiThread(() -> {
                nativePlayer.start(url);
                if (receiver != null) receiver.requestFocus(); // keep remote keys going to the page
            });
        }

        @JavascriptInterface
        public void nativeControl(String action, double value) {
            runOnUiThread(() -> nativePlayer.control(action, value));
        }

        /** {"state":"idle|preparing|playing|paused|buffering|ended|error","t":seconds,"d":seconds} */
        @JavascriptInterface
        public String nativeState() {
            return nativePlayer.stateJson();
        }

        @JavascriptInterface
        public String nativeTracks() {
            return nativePlayer.tracksJson();
        }

        @JavascriptInterface
        public void nativeSelectAudio(int index) {
            runOnUiThread(() -> nativePlayer.selectAudio(index));
        }

        @JavascriptInterface
        public void closeWeb() {
            runOnUiThread(MainActivity.this::closeOverlay);
        }

        @JavascriptInterface
        public void webBack() {
            runOnUiThread(() -> {
                if (overlay != null && overlay.canGoBack()) overlay.goBack();
            });
        }

        @JavascriptInterface
        public String getVolume() {
            return audio.getStreamVolume(AudioManager.STREAM_MUSIC) + "/" + audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        }

        @JavascriptInterface
        public void setVolume(int pct) {
            int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int v = Math.round(Math.max(0, Math.min(100, pct)) * max / 100f);
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, AudioManager.FLAG_SHOW_UI);
        }

        @JavascriptInterface
        public void stepVolume(int dir) {
            // Mi TVs have 100 volume steps; one remote-style step is barely audible, so move ~5%.
            int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            int step = Math.max(1, Math.round(max / 20f));
            int v = Math.max(0, Math.min(max, cur + (dir > 0 ? step : -step)));
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, AudioManager.FLAG_SHOW_UI);
        }

        @JavascriptInterface
        public void toFront() {
            if (resumed) return;
            Intent i = new Intent(MainActivity.this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            try {
                startActivity(i);
            } catch (Exception e) {
                Log.w(CastService.TAG, "toFront blocked", e);
            }
        }
    }
}
