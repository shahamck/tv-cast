package com.b1t.tvcast.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;

/**
 * LAN server that runs on the TV: serves the sender web app and the receiver page,
 * accepts uploads, streams media with Range support, and relays WebSocket messages
 * between senders (phones / laptops) and the receiver page (the TV's WebView).
 *
 * Plain Java (no Android APIs) so the same code also runs on a Mac for development.
 */
public final class CastServer {

    /** Where the web app files come from (APK assets on the TV, a folder on the Mac). */
    public interface Assets {
        /** @return the file's stream, or null if there is no such file. */
        InputStream open(String path) throws IOException;
    }

    public interface Listener {
        /** A sender wants to play something but no receiver page is connected: bring the TV app up. */
        void wakeReceiver();

        void log(String msg);
    }

    public static final String VERSION = "1.0";
    private static final int MAX_CONNECTIONS = 96;
    private static final long MAX_UPLOAD = 16L * 1024 * 1024 * 1024;
    private static final long KEEP_FREE = 400L * 1024 * 1024;
    private static final int KEEP_UPLOADS = 24;
    private static final long KEEP_BYTES = 3L * 1024 * 1024 * 1024;
    private static final Pattern PIN_IN_BODY = Pattern.compile("\"pin\"\\s*:\\s*\"?(\\d{4})");
    private static final Pattern NAME_IN_BODY = Pattern.compile("\"name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.){0,60})\"");

    private final Assets assets;
    private final File dataDir;
    private final File mediaDir;
    private final Listener listener;
    public final int httpPort;
    /** Actual HTTPS port (the requested one may be taken, e.g. by the TV's Cast service on 8443). */
    public volatile int httpsPort;
    private final String receiverKey = Util.token(16);
    private volatile String pin = Util.pin();
    private volatile String ip = Util.lanIp();
    private volatile boolean httpsReady;

    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "tvcast");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tvcast-timer");
        t.setDaemon(true);
        return t;
    });
    private final List<ServerSocket> listeners = new ArrayList<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicInteger senderSeq = new AtomicInteger();

    // Paired sender tokens (persisted so phones stay paired across TV restarts).
    private final Map<String, String> tokens = new LinkedHashMap<>();
    // Pairing brute-force protection.
    private final Map<String, int[]> failures = new HashMap<>(); // ip -> {count, lockedUntilSec}
    private int failuresSincePin;

    // WebSocket hub.
    private final List<WebSocket> receivers = new ArrayList<>();
    private final Map<String, WebSocket> senders = new LinkedHashMap<>();
    private final ArrayDeque<String> pending = new ArrayDeque<>();

    // Live file streams: the file stays on the sender's device and the TV pulls byte
    // ranges from its browser tab over the WebSocket, so nothing is stored on the TV.
    // Players probe (start, end, start again…) before they play, so fetched blocks are cached
    // and read-ahead ramps up only while a request keeps reading.
    private static final int STREAM_BLOCK = 256 * 1024;
    private static final int STREAM_AHEAD = 12;     // max blocks requested ahead (3 MB)
    private static final int STREAM_CACHE = 64;     // blocks kept per stream (16 MB)
    private static final int STREAM_TIMEOUT_S = 20;

    private static final class StreamFile {
        final String sid, senderId, name;
        final long size;
        final Map<Long, CompletableFuture<byte[]>> blocks = new LinkedHashMap<Long, CompletableFuture<byte[]>>(32, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<Long, CompletableFuture<byte[]>> e) {
                return size() > STREAM_CACHE;
            }
        };

        StreamFile(String sid, String senderId, String name, long size) {
            this.sid = sid;
            this.senderId = senderId;
            this.name = name;
            this.size = size;
        }
    }

    private static final class Read {
        final String senderId;
        final CompletableFuture<byte[]> data = new CompletableFuture<>();

        Read(String senderId) {
            this.senderId = senderId;
        }
    }

    private final Map<String, StreamFile> streams = new HashMap<>();
    private final Map<Integer, Read> reads = new ConcurrentHashMap<>();
    private final AtomicInteger readSeq = new AtomicInteger();

    public CastServer(Assets assets, File dataDir, Listener listener, int httpPort, int httpsPort) {
        this.assets = assets;
        this.dataDir = dataDir;
        this.mediaDir = new File(dataDir, "media");
        this.listener = listener;
        this.httpPort = httpPort;
        this.httpsPort = httpsPort;
    }

    public String ip() {
        return ip;
    }

    public String pin() {
        return pin;
    }

    public String receiverKey() {
        return receiverKey;
    }

    public String senderUrl() {
        return "http://" + ip + ":" + httpPort + "/";
    }

    public synchronized void start() throws IOException {
        dataDir.mkdirs();
        mediaDir.mkdirs();
        File[] old = mediaDir.listFiles();
        if (old != null) for (File f : old) Util.deleteQuietly(f);
        loadTokens();

        ServerSocket http = new ServerSocket();
        http.setReuseAddress(true);
        http.bind(new InetSocketAddress(httpPort), 64);
        listen(http, false);

        if (httpsPort > 0) {
            try {
                SSLContext ctx = Tls.context(dataDir, ip);
                int[] candidates = {httpsPort, 8444, 8445, 8446, 9443, 9444};
                IOException last = null;
                for (int port : candidates) {
                    ServerSocket https = ctx.getServerSocketFactory().createServerSocket();
                    try {
                        https.setReuseAddress(true);
                        https.bind(new InetSocketAddress(port), 64);
                    } catch (IOException e) {
                        last = e;
                        https.close();
                        continue;
                    }
                    httpsPort = port;
                    listen(https, true);
                    httpsReady = true;
                    break;
                }
                if (!httpsReady) throw last;
            } catch (Exception e) {
                log("HTTPS disabled: " + e);
            }
        }
        timer.scheduleAtFixedRate(this::keepAlive, 20, 20, TimeUnit.SECONDS);
        timer.scheduleAtFixedRate(this::refreshIp, 30, 30, TimeUnit.SECONDS);
        log("TV Cast on " + senderUrl() + "  PIN " + pin + (httpsReady ? "  https :" + httpsPort : ""));
    }

    public synchronized void stop() {
        for (ServerSocket s : listeners) {
            try { s.close(); } catch (IOException ignored) {}
        }
        listeners.clear();
        synchronized (this) {
            for (WebSocket w : new ArrayList<>(receivers)) w.close();
            for (WebSocket w : new ArrayList<>(senders.values())) w.close();
        }
        timer.shutdownNow();
        pool.shutdownNow();
    }

    private void listen(ServerSocket ss, boolean secure) {
        listeners.add(ss);
        Thread t = new Thread(() -> {
            while (!ss.isClosed()) {
                try {
                    Socket s = ss.accept();
                    if (connections.incrementAndGet() > MAX_CONNECTIONS) {
                        connections.decrementAndGet();
                        s.close();
                        continue;
                    }
                    pool.execute(() -> {
                        try {
                            serve(s, secure);
                        } finally {
                            connections.decrementAndGet();
                            try { s.close(); } catch (IOException ignored) {}
                        }
                    });
                } catch (IOException e) {
                    if (ss.isClosed()) break;
                }
            }
        }, secure ? "tvcast-https" : "tvcast-http");
        t.setDaemon(true);
        t.start();
    }

    private void log(String s) {
        if (listener != null) listener.log(s);
    }

    private void refreshIp() {
        String now = Util.lanIp();
        if (!now.equals(ip)) {
            ip = now;
            log("IP changed to " + now);
            toReceivers(serverMsg("{\"type\":\"info\"}"));
        }
    }

    // ------------------------------------------------------------------ HTTP

    private static final class Req {
        String method, path;
        Map<String, String> query = new HashMap<>();
        Map<String, String> headers = new HashMap<>();
        String remoteIp;
        boolean secure;

        String q(String k) {
            String v = query.get(k);
            return v == null ? "" : v;
        }

        String h(String k) {
            String v = headers.get(k);
            return v == null ? "" : v;
        }
    }

    private void serve(Socket s, boolean secure) {
        try {
            s.setSoTimeout(30000);
            s.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(s.getInputStream(), 65536);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 65536);
            String remote = s.getInetAddress().getHostAddress();
            while (true) {
                Req r = readRequest(in);
                if (r == null) return;
                r.remoteIp = remote;
                r.secure = secure;
                boolean keep = !"close".equalsIgnoreCase(r.h("connection"));
                if (!hostAllowed(r.h("host"))) {
                    text(out, 421, "Misdirected request", false);
                    return;
                }
                if ("/ws".equals(r.path) && "websocket".equalsIgnoreCase(r.h("upgrade"))) {
                    upgrade(s, in, out, r);
                    return;
                }
                if (!route(r, in, out, keep)) return;
                if (!keep) return;
            }
        } catch (IOException ignored) {
            // client went away
        } catch (Exception e) {
            log("request error: " + e);
        }
    }

    private static Req readRequest(InputStream in) throws IOException {
        String line = readLine(in);
        while (line != null && line.isEmpty()) line = readLine(in);
        if (line == null) return null;
        String[] parts = line.split(" ");
        if (parts.length < 3) return null;
        Req r = new Req();
        r.method = parts[0].toUpperCase(Locale.US);
        String target = parts[1];
        int qi = target.indexOf('?');
        r.path = decode(qi >= 0 ? target.substring(0, qi) : target);
        if (qi >= 0) {
            for (String kv : target.substring(qi + 1).split("&")) {
                int eq = kv.indexOf('=');
                if (eq > 0) r.query.put(decode(kv.substring(0, eq)), decode(kv.substring(eq + 1)));
                else if (!kv.isEmpty()) r.query.put(decode(kv), "");
            }
        }
        int total = 0;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            total += line.length();
            if (total > 32768) throw new IOException("headers too large");
            int c = line.indexOf(':');
            if (c > 0) r.headers.put(line.substring(0, c).trim().toLowerCase(Locale.US), line.substring(c + 1).trim());
        }
        return r;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') break;
            if (b != '\r') sb.append((char) b);
            if (sb.length() > 8192) throw new IOException("line too long");
        }
        if (b < 0 && sb.length() == 0) return null;
        return sb.toString();
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    /** Blocks DNS-rebinding: only IP literals, localhost and mDNS names may address us. */
    private static boolean hostAllowed(String host) {
        if (host.isEmpty()) return true;
        String h = host.toLowerCase(Locale.US);
        if (h.startsWith("[")) return true; // IPv6 literal
        int c = h.indexOf(':');
        if (c >= 0) h = h.substring(0, c);
        return h.matches("\\d{1,3}(\\.\\d{1,3}){3}") || h.equals("localhost") || h.endsWith(".local");
    }

    private boolean route(Req r, InputStream in, OutputStream out, boolean keep) throws IOException {
        String p = r.path;
        boolean get = "GET".equals(r.method) || "HEAD".equals(r.method);

        if (p.equals("/api/pair") && "POST".equals(r.method)) return pair(r, in, out, keep);
        if (p.equals("/api/upload") && ("PUT".equals(r.method) || "POST".equals(r.method))) return upload(r, in, out, keep);
        if (!skipBody(r, in)) return false;

        if (get && p.equals("/api/check")) {
            boolean ok = tokenOk(r.h("x-token")) || tokenOk(r.q("t"));
            json(out, ok ? 200 : 401, "{\"ok\":" + ok + ",\"https\":" + (httpsReady ? httpsPort : 0) + ",\"ip\":" + Util.json(ip) + "}", keep, r);
            return true;
        }
        if (get && p.equals("/api/info")) {
            if (!receiverKey.equals(r.q("k"))) {
                json(out, 403, "{\"error\":\"forbidden\"}", keep, r);
                return true;
            }
            int n;
            synchronized (this) { n = senders.size(); }
            json(out, 200, "{\"ip\":" + Util.json(ip) + ",\"http\":" + httpPort + ",\"https\":" + (httpsReady ? httpsPort : 0)
                    + ",\"pin\":" + Util.json(pin) + ",\"senders\":" + n + ",\"paired\":" + tokenCount()
                    + ",\"version\":" + Util.json(VERSION) + "}", keep, r);
            return true;
        }
        if (p.equals("/api/stream") && "POST".equals(r.method)) return registerStream(r, out, keep);
        if (get && p.startsWith("/media/")) return media(r, out, keep);
        if (get && p.startsWith("/stream/")) return stream(r, out, keep);
        if (get) return staticFile(r, out, keep);
        text(out, 405, "Method not allowed", keep);
        return true;
    }

    /** Discard a request body we are not going to use, so keep-alive stays in sync. */
    private static boolean skipBody(Req r, InputStream in) throws IOException {
        String cl = r.h("content-length");
        if (cl.isEmpty()) return !"chunked".equalsIgnoreCase(r.h("transfer-encoding"));
        long n = Long.parseLong(cl.trim());
        if (n > 1 << 20) return false;
        while (n > 0) {
            long k = in.skip(n);
            if (k <= 0) {
                if (in.read() < 0) return false;
                k = 1;
            }
            n -= k;
        }
        return true;
    }

    private boolean pair(Req r, InputStream in, OutputStream out, boolean keep) throws IOException {
        long len;
        try { len = Long.parseLong(r.h("content-length").trim()); } catch (NumberFormatException e) { len = -1; }
        if (len < 0 || len > 4096) {
            json(out, 400, "{\"error\":\"bad request\"}", false, r);
            return false;
        }
        byte[] body = new byte[(int) len];
        int off = 0;
        while (off < len) {
            int n = in.read(body, off, (int) len - off);
            if (n < 0) return false;
            off += n;
        }
        String b = new String(body, StandardCharsets.UTF_8);
        long nowSec = System.currentTimeMillis() / 1000;
        String result;
        int status;
        synchronized (this) {
            int[] f = failures.get(r.remoteIp);
            if (f != null && f[1] > nowSec) {
                status = 429;
                result = "{\"error\":\"locked\",\"wait\":" + (f[1] - nowSec) + "}";
            } else {
                Matcher m = PIN_IN_BODY.matcher(b);
                if (m.find() && m.group(1).equals(pin)) {
                    failures.remove(r.remoteIp);
                    Matcher nm = NAME_IN_BODY.matcher(b);
                    String name = nm.find() ? nm.group(1) : "Device";
                    String t = Util.token(24);
                    tokens.put(t, name);
                    while (tokens.size() > 64) tokens.remove(tokens.keySet().iterator().next());
                    saveTokens();
                    status = 200;
                    result = "{\"token\":" + Util.json(t) + "}";
                    log("paired " + name + " from " + r.remoteIp);
                } else {
                    if (f == null) failures.put(r.remoteIp, f = new int[2]);
                    f[0]++;
                    if (f[0] >= 5) {
                        f[0] = 0;
                        f[1] = (int) nowSec + 60;
                    }
                    // Many wrong guesses overall: show a new PIN on the TV.
                    if (++failuresSincePin >= 12) {
                        failuresSincePin = 0;
                        pin = Util.pin();
                        toReceivers(serverMsg("{\"type\":\"info\"}"));
                    }
                    status = 401;
                    result = "{\"error\":\"wrong pin\"}";
                }
            }
        }
        json(out, status, result, keep, r);
        return true;
    }

    private synchronized boolean tokenOk(String t) {
        return t != null && !t.isEmpty() && tokens.containsKey(t);
    }

    private synchronized int tokenCount() {
        return tokens.size();
    }

    /** Forget every paired device (called from the TV). */
    public synchronized void resetPairing() {
        tokens.clear();
        saveTokens();
        pin = Util.pin();
        for (WebSocket w : new ArrayList<>(senders.values())) w.close();
        toReceivers(serverMsg("{\"type\":\"info\"}"));
    }

    private void loadTokens() {
        String s = Util.readText(new File(dataDir, "tokens.txt"));
        if (s == null) return;
        synchronized (this) {
            for (String line : s.split("\n")) {
                String[] p = line.split("\t", 2);
                if (p[0].matches("[0-9a-f]{48}")) tokens.put(p[0], p.length > 1 ? p[1] : "Device");
            }
        }
    }

    private void saveTokens() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : tokens.entrySet()) sb.append(e.getKey()).append('\t').append(e.getValue().replace('\n', ' ')).append('\n');
        Util.writeText(new File(dataDir, "tokens.txt"), sb.toString());
    }

    private boolean upload(Req r, InputStream in, OutputStream out, boolean keep) throws IOException {
        if (!tokenOk(r.h("x-token"))) {
            json(out, 401, "{\"error\":\"not paired\"}", false, r);
            return false;
        }
        long len;
        try { len = Long.parseLong(r.h("content-length").trim()); } catch (NumberFormatException e) { len = -1; }
        if (len <= 0) {
            json(out, 411, "{\"error\":\"length required\"}", false, r);
            return false;
        }
        if (len > MAX_UPLOAD || mediaDir.getUsableSpace() - len < KEEP_FREE) {
            json(out, 507, "{\"error\":\"not enough space on the TV\"}", false, r);
            return false;
        }
        String name = r.q("name");
        if (name.isEmpty()) name = "upload";
        File f = new File(mediaDir, Util.token(8) + "." + Util.safeExt(name));
        byte[] buf = new byte[256 * 1024];
        long left = len;
        boolean ok = false;
        try (OutputStream fo = new FileOutputStream(f)) {
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                fo.write(buf, 0, n);
                left -= n;
            }
            ok = left == 0;
        } finally {
            if (!ok) Util.deleteQuietly(f);
        }
        if (!ok) return false;
        pruneUploads();
        json(out, 200, "{\"src\":" + Util.json("/media/" + f.getName()) + ",\"name\":" + Util.json(name)
                + ",\"type\":" + Util.json(Util.contentType(f.getName())) + ",\"size\":" + len + "}", keep, r);
        return true;
    }

    private void pruneUploads() {
        // Keep the newest uploads (so a phone can flip back through its photos) within a size budget.
        File[] files = mediaDir.listFiles();
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        long total = 0;
        for (int i = 0; i < files.length; i++) {
            total += files[i].length();
            if (i > 0 && (i >= KEEP_UPLOADS || total > KEEP_BYTES)) Util.deleteQuietly(files[i]);
        }
    }

    private boolean media(Req r, OutputStream out, boolean keep) throws IOException {
        if (!receiverKey.equals(r.q("k")) && !tokenOk(r.q("t"))) {
            text(out, 403, "Forbidden", keep);
            return true;
        }
        String n = r.path.substring("/media/".length());
        File f = new File(mediaDir, n);
        if (!n.matches("[0-9a-f]{16}\\.[a-z0-9]{1,5}") || !f.isFile()) {
            text(out, 404, "Not found", keep);
            return true;
        }
        long size = f.length();
        long[] range = rangeHead(r, out, keep, size, n);
        if (range == null) return keep;
        long start = range[0], count = range[1] - range[0] + 1;
        if (!"HEAD".equals(r.method)) {
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                raf.seek(start);
                byte[] buf = new byte[256 * 1024];
                long left = count;
                while (left > 0) {
                    int k = raf.read(buf, 0, (int) Math.min(buf.length, left));
                    if (k < 0) break;
                    out.write(buf, 0, k);
                    left -= k;
                }
            }
        }
        out.flush();
        return true;
    }

    /**
     * Parses the Range header and writes the 200/206 response head.
     * @return {start, end} inclusive, or null after answering 416.
     */
    private static long[] rangeHead(Req r, OutputStream out, boolean keep, long size, String name) throws IOException {
        long start = 0, end = size - 1;
        boolean partial = false;
        String range = r.h("range");
        if (range.startsWith("bytes=") && !range.contains(",")) {
            String[] se = range.substring(6).split("-", -1);
            try {
                if (se[0].isEmpty()) {
                    start = Math.max(0, size - Long.parseLong(se[1]));
                } else {
                    start = Long.parseLong(se[0]);
                    if (se.length > 1 && !se[1].isEmpty()) end = Math.min(end, Long.parseLong(se[1]));
                }
                partial = true;
            } catch (NumberFormatException ignored) {
            }
            if (start > end || start >= size) {
                String h = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + size + "\r\nContent-Length: 0\r\n\r\n";
                out.write(h.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return null;
            }
        }
        StringBuilder h = new StringBuilder();
        h.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: ").append(Util.contentType(name)).append("\r\n");
        h.append("Accept-Ranges: bytes\r\n");
        if (partial) h.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size).append("\r\n");
        h.append("Content-Length: ").append(end - start + 1).append("\r\n");
        h.append("Cache-Control: no-store\r\n");
        h.append(keep ? "Connection: keep-alive\r\n" : "Connection: close\r\n");
        h.append("\r\n");
        out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
        return new long[]{start, end};
    }

    /** POST /api/stream?ws=<sender id>&size=<bytes>&name=<file name>  → a /stream/ URL for the TV. */
    private boolean registerStream(Req r, OutputStream out, boolean keep) throws IOException {
        if (!tokenOk(r.h("x-token"))) {
            json(out, 401, "{\"error\":\"not paired\"}", keep, r);
            return true;
        }
        long size;
        try { size = Long.parseLong(r.q("size")); } catch (NumberFormatException e) { size = -1; }
        String wsId = r.q("ws");
        String name = r.q("name").isEmpty() ? "video" : r.q("name");
        String sid = Util.token(8);
        synchronized (this) {
            WebSocket w = senders.get(wsId);
            // The stream must belong to a socket opened from the same address.
            if (size <= 0 || w == null || !w.ip.equals(r.remoteIp)) {
                json(out, 400, "{\"error\":\"bad stream\"}", keep, r);
                return true;
            }
            int mine = 0;
            for (StreamFile f : streams.values()) if (f.senderId.equals(wsId)) mine++;
            if (mine >= 64) {
                json(out, 429, "{\"error\":\"too many streams\"}", keep, r);
                return true;
            }
            streams.put(sid, new StreamFile(sid, wsId, name, size));
        }
        String path = "/stream/" + sid + "/file." + Util.safeExt(name);
        json(out, 200, "{\"sid\":" + Util.json(sid) + ",\"src\":" + Util.json(path) + "}", keep, r);
        return true;
    }

    /** GET /stream/<sid>/file.ext — byte ranges are pulled from the sender's browser as the player asks. */
    private boolean stream(Req r, OutputStream out, boolean keep) throws IOException {
        if (!receiverKey.equals(r.q("k")) && !tokenOk(r.q("t"))) {
            text(out, 403, "Forbidden", keep);
            return true;
        }
        String[] parts = r.path.split("/");
        String sid = parts.length > 2 ? parts[2] : "";
        StreamFile sf;
        WebSocket sender;
        synchronized (this) {
            sf = streams.get(sid);
            sender = sf == null ? null : senders.get(sf.senderId);
        }
        if (sf == null || sender == null || sender.isClosed()) {
            text(out, 410, "The device that shared this file is gone", keep);
            return true;
        }
        log("stream " + sid + " " + r.method + " " + (r.h("range").isEmpty() ? "(whole file)" : r.h("range"))
                + " · " + r.h("user-agent"));
        long[] range = rangeHead(r, out, keep, sf.size, sf.name);
        if (range == null) return keep;
        if ("HEAD".equals(r.method)) {
            out.flush();
            return true;
        }
        long pos = range[0], end = range[1];
        long first = pos / STREAM_BLOCK, last = end / STREAM_BLOCK;
        int ahead = 1;
        for (long b = first; b <= last; b++) {
            for (long k = b + 1; k <= Math.min(last, b + ahead); k++) block(sf, sender, k);
            CompletableFuture<byte[]> f = block(sf, sender, b);
            byte[] data;
            try {
                data = f.get(STREAM_TIMEOUT_S, TimeUnit.SECONDS);
            } catch (Exception e) {
                data = null;
            }
            long bStart = b * STREAM_BLOCK;
            int expect = (int) Math.min(STREAM_BLOCK, sf.size - bStart);
            if (data == null || data.length != expect) {
                synchronized (sf) { sf.blocks.remove(b); }
                log("stream " + sid + ": the sending device stopped answering");
                throw new IOException("stream source stopped");
            }
            int from = (int) Math.max(0, pos - bStart);
            int to = (int) Math.min(expect, end - bStart + 1);
            out.write(data, from, to - from);
            pos = bStart + to;
            if (ahead < STREAM_AHEAD) ahead++;
        }
        out.flush();
        return true;
    }

    /** The cached or in-flight block, or a new request to the sender for it. */
    private CompletableFuture<byte[]> block(StreamFile sf, WebSocket sender, long b) {
        Read rd;
        int rid;
        synchronized (sf) {
            CompletableFuture<byte[]> f = sf.blocks.get(b);
            if (f != null && !(f.isDone() && f.getNow(null) == null)) return f;
            rid = readSeq.incrementAndGet();
            rd = new Read(sf.senderId);
            reads.put(rid, rd);
            sf.blocks.put(b, rd.data);
        }
        rd.data.whenComplete((d, e) -> reads.remove(rid));
        long start = b * STREAM_BLOCK;
        int len = (int) Math.min(STREAM_BLOCK, sf.size - start);
        sender.send("{\"type\":\"read\",\"rid\":" + rid + ",\"sid\":" + Util.json(sf.sid)
                + ",\"start\":" + start + ",\"len\":" + len + "}");
        return rd.data;
    }

    /** Binary frames from a sender: 4-byte big-endian read id, then the bytes. */
    private void onChunk(WebSocket ws, byte[] msg) {
        if (msg.length < 4) return;
        int rid = ((msg[0] & 0xff) << 24) | ((msg[1] & 0xff) << 16) | ((msg[2] & 0xff) << 8) | (msg[3] & 0xff);
        Read rd = reads.get(rid);
        if (rd != null && rd.senderId.equals(ws.id)) rd.data.complete(Arrays.copyOfRange(msg, 4, msg.length));
    }

    private boolean staticFile(Req r, OutputStream out, boolean keep) throws IOException {
        String p = r.path;
        if (p.equals("/")) p = "/index.html";
        else if (p.equals("/receiver")) p = "/receiver.html";
        String rel = p.substring(1);
        if (!rel.matches("[A-Za-z0-9_\\-][A-Za-z0-9_\\-./]*") || rel.contains("..")) {
            text(out, 404, "Not found", keep);
            return true;
        }
        InputStream in = assets.open(rel);
        if (in == null) {
            text(out, 404, "Not found", keep);
            return true;
        }
        byte[] body;
        try {
            body = Util.readAll(in, 4 << 20);
        } finally {
            in.close();
        }
        String head = "HTTP/1.1 200 OK\r\nContent-Type: " + Util.contentType(rel) + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-cache\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n"
                + (keep ? "Connection: keep-alive" : "Connection: close") + "\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        if (!"HEAD".equals(r.method)) out.write(body);
        out.flush();
        return true;
    }

    private static void json(OutputStream out, int status, String body, boolean keep, Req r) throws IOException {
        respond(out, status, "application/json", body.getBytes(StandardCharsets.UTF_8), keep);
    }

    private static void text(OutputStream out, int status, String body, boolean keep) throws IOException {
        respond(out, status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8), keep);
    }

    private static void respond(OutputStream out, int status, String type, byte[] body, boolean keep) throws IOException {
        String head = "HTTP/1.1 " + status + " " + reason(status) + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n"
                + (keep ? "Connection: keep-alive" : "Connection: close") + "\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String reason(int s) {
        switch (s) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 411: return "Length Required";
            case 421: return "Misdirected Request";
            case 429: return "Too Many Requests";
            case 507: return "Insufficient Storage";
            default: return "Status";
        }
    }

    // ------------------------------------------------------------- WebSocket hub

    private void upgrade(Socket s, InputStream in, OutputStream out, Req r) throws Exception {
        String role;
        String name = r.q("name").replaceAll("[\\p{Cntrl}]", "");
        if (name.length() > 40) name = name.substring(0, 40);
        if ("receiver".equals(r.q("role")) && receiverKey.equals(r.q("k"))) {
            role = "receiver";
        } else if (tokenOk(r.q("t"))) {
            role = "sender";
        } else {
            text(out, 401, "Not paired", false);
            return;
        }
        String key = r.h("sec-websocket-key");
        String head = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                + WebSocket.acceptKey(key) + "\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        s.setSoTimeout(0);

        String id = "receiver".equals(role) ? "rx" + senderSeq.incrementAndGet() : "s" + senderSeq.incrementAndGet();
        WebSocket ws = new WebSocket(s, in, out, id, role, r.remoteIp, name.isEmpty() ? "Device" : name);
        if ("receiver".equals(role)) onReceiverOpen(ws);
        else onSenderOpen(ws);
        try {
            WebSocket.Msg msg;
            while ((msg = ws.read()) != null) {
                if ("receiver".equals(role)) {
                    if (!msg.binary) fromReceiver(msg.text());
                } else if (msg.binary) {
                    onChunk(ws, msg.data);
                } else {
                    fromSender(ws, msg.text());
                }
            }
        } finally {
            ws.close();
            if ("receiver".equals(role)) onReceiverClose(ws);
            else onSenderClose(ws);
        }
    }

    private static String serverMsg(String inner) {
        return "{\"from\":\"server\",\"msg\":" + inner + "}";
    }

    private static String joinMsg(WebSocket w) {
        return serverMsg("{\"type\":\"join\",\"id\":" + Util.json(w.id) + ",\"name\":" + Util.json(w.name) + ",\"ip\":" + Util.json(w.ip) + "}");
    }

    private synchronized void onReceiverOpen(WebSocket ws) {
        receivers.add(ws);
        for (WebSocket s : senders.values()) ws.send(joinMsg(s));
        while (!pending.isEmpty()) ws.send(pending.poll());
        for (WebSocket s : senders.values()) s.send("{\"type\":\"receiver\",\"online\":true}");
    }

    private synchronized void onReceiverClose(WebSocket ws) {
        receivers.remove(ws);
        if (receivers.isEmpty()) for (WebSocket s : senders.values()) s.send("{\"type\":\"receiver\",\"online\":false}");
    }

    private synchronized void onSenderOpen(WebSocket ws) {
        senders.put(ws.id, ws);
        ws.send("{\"type\":\"hello\",\"id\":" + Util.json(ws.id) + ",\"ip\":" + Util.json(ws.ip) + ",\"receiver\":" + !receivers.isEmpty()
                + ",\"https\":" + (httpsReady ? httpsPort : 0) + ",\"tvIp\":" + Util.json(ip) + "}");
        toReceivers(joinMsg(ws));
    }

    private synchronized void onSenderClose(WebSocket ws) {
        if (senders.get(ws.id) == ws) senders.remove(ws.id);
        streams.values().removeIf(f -> f.senderId.equals(ws.id));
        for (Read rd : reads.values()) if (rd.senderId.equals(ws.id)) rd.data.complete(null);
        toReceivers(serverMsg("{\"type\":\"leave\",\"id\":" + Util.json(ws.id) + "}"));
    }

    private synchronized void fromSender(WebSocket ws, String msg) {
        String m = msg.trim();
        if (!m.startsWith("{") || !m.endsWith("}")) return;
        String env = "{\"from\":" + Util.json(ws.id) + ",\"msg\":" + m + "}";
        if (receivers.isEmpty()) {
            // Signalling for a live stream is useless later; content requests are worth keeping.
            if (m.contains("\"type\":\"rtc-")) return;
            pending.add(env);
            while (pending.size() > 16) pending.poll();
            if (listener != null) listener.wakeReceiver();
            return;
        }
        toReceivers(env);
    }

    /** Receiver frames are "target\njson" where target is a sender id or "*". */
    private synchronized void fromReceiver(String msg) {
        int nl = msg.indexOf('\n');
        String target = nl > 0 ? msg.substring(0, nl) : "*";
        String body = nl > 0 ? msg.substring(nl + 1) : msg;
        if ("*".equals(target)) {
            for (WebSocket s : senders.values()) s.send(body);
        } else {
            WebSocket s = senders.get(target);
            if (s != null) s.send(body);
        }
    }

    private synchronized void toReceivers(String env) {
        for (WebSocket r : receivers) r.send(env);
    }

    private void keepAlive() {
        List<WebSocket> all;
        synchronized (this) {
            all = new ArrayList<>(receivers);
            all.addAll(senders.values());
            long now = System.currentTimeMillis() / 1000;
            failures.values().removeIf(f -> f[1] < now && f[0] == 0);
        }
        for (WebSocket w : all) w.ping();
    }

    /** True while a receiver page is connected. */
    public synchronized boolean hasReceiver() {
        return !receivers.isEmpty();
    }

    /** Lets the host (TV app) push an event to the receiver page, e.g. remote-control keys. */
    public void notifyReceivers(String typeJson) {
        toReceivers(serverMsg(typeJson));
    }

}
