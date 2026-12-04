package com.b1t.tvcast.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Locale;

final class Util {
    static final SecureRandom RNG = new SecureRandom();

    static String token(int bytes) {
        byte[] b = new byte[bytes];
        RNG.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xff));
        return sb.toString();
    }

    static String pin() {
        return String.format(Locale.US, "%04d", RNG.nextInt(10000));
    }

    static String readText(File f) {
        if (!f.exists()) return null;
        try (InputStream in = new FileInputStream(f)) {
            return new String(readAll(in, 1 << 20), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return null;
        }
    }

    static void writeText(File f, String s) {
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    static byte[] readAll(InputStream in, int max) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            o.write(buf, 0, n);
            if (o.size() > max) throw new IOException("too large");
        }
        return o.toByteArray();
    }

    /** JSON string literal, quotes included. */
    static String json(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20 || c == 0x2028 || c == 0x2029 || c == '<') sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    /** First non-loopback private IPv4 address, preferring Wi-Fi / Ethernet. */
    static String lanIp() {
        String best = null;
        int bestScore = -1;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                String n = ni.getName().toLowerCase(Locale.US);
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    int score = a.isSiteLocalAddress() ? 1 : 0;
                    if (n.startsWith("wlan") || n.startsWith("eth") || n.equals("en0") || n.equals("en1")) score += 2;
                    if (n.startsWith("utun") || n.startsWith("tun") || n.startsWith("bridge") || n.startsWith("docker")) score -= 3;
                    if (score > bestScore) {
                        bestScore = score;
                        best = a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return best != null ? best : "127.0.0.1";
    }

    static String contentType(String name) {
        String n = name.toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 ? n.substring(dot + 1) : "";
        switch (ext) {
            case "html": return "text/html; charset=utf-8";
            case "js": return "text/javascript; charset=utf-8";
            case "css": return "text/css; charset=utf-8";
            case "json": case "webmanifest": return "application/json";
            case "svg": return "image/svg+xml";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "avif": return "image/avif";
            case "heic": case "heif": return "image/heic";
            case "ico": return "image/x-icon";
            // .mov from iPhones is usually H.264/HEVC in an ISO-BMFF container; browsers
            // play it far more often when it is labelled video/mp4.
            case "mp4": case "m4v": case "mov": return "video/mp4";
            case "webm": return "video/webm";
            case "mkv": return "video/x-matroska";
            case "avi": return "video/x-msvideo";
            case "ts": case "m2ts": return "video/mp2t";
            case "mp3": return "audio/mpeg";
            case "m4a": case "aac": return "audio/mp4";
            case "wav": return "audio/wav";
            case "ogg": case "oga": return "audio/ogg";
            case "flac": return "audio/flac";
            case "woff2": return "font/woff2";
            default: return "application/octet-stream";
        }
    }

    static String safeExt(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 ? n.substring(dot + 1) : "";
        return ext.matches("[a-z0-9]{1,5}") ? ext : "bin";
    }

    static void deleteQuietly(File f) {
        if (f != null && f.exists() && !f.delete()) f.deleteOnExit();
    }

    private Util() {}
}
