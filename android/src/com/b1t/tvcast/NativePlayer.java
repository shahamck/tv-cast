package com.b1t.tvcast;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceView;
import android.widget.FrameLayout;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The TV-side video player (ExoPlayer), drawn on a SurfaceView behind the transparent
 * receiver page. ExoPlayer reads MKV/MP4 itself, so it sees every audio track and can
 * switch between them while playing, and it decodes with the TV's hardware codecs
 * (AC3, E-AC3, DTS, HEVC …) through MediaCodec.
 *
 * Main thread only. The JS bridge reads the volatile snapshots (state, position, tracks).
 */
final class NativePlayer {
    private static final String NO_TRACKS = "{\"audio\":[],\"selected\":-1}";

    private final Context ctx;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private ExoPlayer player;
    private SurfaceView surface;
    private boolean readyOnce;
    private final List<Tracks.Group> audioGroups = new ArrayList<>();

    private volatile String status = "idle";
    private volatile long pos, dur;
    private volatile String tracksJson = NO_TRACKS;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (player == null) return;
            pos = Math.max(0, player.getCurrentPosition());
            long d = player.getDuration();
            if (d != C.TIME_UNSET && d > 0) dur = d;
            ui.postDelayed(this, 100); // fine enough for subtitle timing
        }
    };

    private final Player.Listener listener = new Player.Listener() {
        @Override public void onPlaybackStateChanged(int state) {
            refreshStatus();
        }

        @Override public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            refreshStatus();
        }

        @Override public void onPlayerError(PlaybackException e) {
            Log.w(CastService.TAG, "player error: " + e.getErrorCodeName(), e);
            status = "error";
        }

        @Override public void onTracksChanged(Tracks tracks) {
            readTracks(tracks);
        }

        @Override public void onVideoSizeChanged(VideoSize size) {
            fit(size);
        }
    };

    NativePlayer(Context ctx, FrameLayout root) {
        this.ctx = ctx;
        this.root = root;
    }

    void start(String url) {
        stop();
        surface = new SurfaceView(ctx);
        root.addView(surface, 0, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)); // behind the page
        player = new ExoPlayer.Builder(ctx, new DefaultRenderersFactory(ctx).setEnableDecoderFallback(true)).build();
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true);
        player.setVideoSurfaceView(surface);
        player.addListener(listener);
        readyOnce = false;
        pos = 0;
        dur = 0;
        tracksJson = NO_TRACKS;
        audioGroups.clear();
        status = "preparing";
        player.setMediaItem(MediaItem.fromUri(Uri.parse(url)));
        player.setPlayWhenReady(true);
        player.prepare();
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    void stop() {
        ui.removeCallbacks(tick);
        if (player != null) {
            player.removeListener(listener);
            player.release();
            player = null;
        }
        if (surface != null) {
            root.removeView(surface);
            surface = null;
        }
        audioGroups.clear();
        tracksJson = NO_TRACKS;
        status = "idle";
    }

    void control(String action, double value) {
        ExoPlayer p = player;
        if (p == null) return;
        switch (action) {
            case "toggle":
                if (p.getPlaybackState() == Player.STATE_ENDED) p.seekTo(0);
                p.setPlayWhenReady(!p.getPlayWhenReady() || p.getPlaybackState() == Player.STATE_ENDED);
                break;
            case "play": p.setPlayWhenReady(true); break;
            case "pause": p.setPlayWhenReady(false); break;
            case "seek": p.seekTo((long) Math.max(0, value * 1000)); break;
            case "skip": p.seekTo(Math.max(0, p.getCurrentPosition() + (long) (value * 1000))); break;
            case "stop": stop(); return;
            default: return;
        }
        refreshStatus();
    }

    /** Switches to the k-th audio track (as listed by {@link #tracksJson()}) without stopping. */
    void selectAudio(int k) {
        ExoPlayer p = player;
        if (p == null || k < 0 || k >= audioGroups.size()) return;
        Tracks.Group g = audioGroups.get(k);
        p.setTrackSelectionParameters(p.getTrackSelectionParameters().buildUpon()
                .setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), 0))
                .build());
    }

    String stateJson() {
        return "{\"state\":\"" + status + "\",\"t\":" + pos / 1000.0 + ",\"d\":" + dur / 1000.0 + "}";
    }

    /** {"audio":[{"i":k,"lang":"hin","label":"Hindi Dub","mime":"audio/ac3","ch":6,"ok":true}],"selected":k} */
    String tracksJson() {
        return tracksJson;
    }

    private void refreshStatus() {
        ExoPlayer p = player;
        if (p == null || "error".equals(status)) return;
        switch (p.getPlaybackState()) {
            case Player.STATE_BUFFERING: status = readyOnce ? "buffering" : "preparing"; break;
            case Player.STATE_READY:
                readyOnce = true;
                status = p.getPlayWhenReady() ? "playing" : "paused";
                break;
            case Player.STATE_ENDED: status = "ended"; break;
            default: break;
        }
    }

    private void readTracks(Tracks tracks) {
        audioGroups.clear();
        StringBuilder sb = new StringBuilder("{\"audio\":[");
        int selected = -1;
        for (Tracks.Group g : tracks.getGroups()) {
            if (g.getType() != C.TRACK_TYPE_AUDIO || g.length == 0) continue;
            int k = audioGroups.size();
            audioGroups.add(g);
            if (g.isSelected()) selected = k;
            Format f = g.getTrackFormat(0);
            if (k > 0) sb.append(',');
            sb.append("{\"i\":").append(k)
                    .append(",\"lang\":").append(json(f.language))
                    .append(",\"label\":").append(json(f.label))
                    .append(",\"mime\":").append(json(f.sampleMimeType))
                    .append(",\"ch\":").append(f.channelCount == Format.NO_VALUE ? 0 : f.channelCount)
                    .append(",\"ok\":").append(g.isSupported())
                    .append('}');
        }
        tracksJson = sb.append("],\"selected\":").append(selected).append('}').toString();
    }

    /** Letterbox: keep the video's shape inside the screen. */
    private void fit(VideoSize v) {
        if (surface == null || v.width == 0 || v.height == 0) return;
        float aspect = v.width * v.pixelWidthHeightRatio / v.height;
        int w = root.getWidth(), h = root.getHeight();
        if (w == 0 || h == 0) return;
        int sw = w, sh = h;
        if ((float) w / h > aspect) sw = Math.round(h * aspect);
        else sh = Math.round(w / aspect);
        surface.setLayoutParams(new FrameLayout.LayoutParams(sw, sh, Gravity.CENTER));
    }

    private static String json(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length() && i < 120; i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20 || c == '<' || c == 0x2028 || c == 0x2029) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }
}
