package com.b1t.tvcast.core;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/** Minimal RFC 6455 server-side connection: text messages, ping/pong, close. */
final class WebSocket {
    private static final int MAX_MESSAGE = 2 * 1024 * 1024;

    final Socket socket;
    final String id;
    final String role; // "receiver" or "sender"
    final String ip;
    final String name;
    private final InputStream in;
    private final OutputStream out;
    private volatile boolean closed;

    WebSocket(Socket socket, InputStream in, OutputStream out, String id, String role, String ip, String name) {
        this.socket = socket;
        this.in = in;
        this.out = out;
        this.id = id;
        this.role = role;
        this.ip = ip;
        this.name = name;
    }

    static String acceptKey(String key) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] d = sha1.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
        return Base64.getEncoder().encodeToString(d);
    }

    boolean isClosed() {
        return closed;
    }

    void send(String text) {
        if (closed) return;
        try {
            writeFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            close();
        }
    }

    void ping() {
        if (closed) return;
        try {
            writeFrame(0x9, new byte[0]);
        } catch (IOException e) {
            close();
        }
    }

    private synchronized void writeFrame(int opcode, byte[] payload) throws IOException {
        int n = payload.length;
        byte[] head;
        if (n < 126) {
            head = new byte[]{(byte) (0x80 | opcode), (byte) n};
        } else if (n < 65536) {
            head = new byte[]{(byte) (0x80 | opcode), 126, (byte) (n >> 8), (byte) n};
        } else {
            head = new byte[10];
            head[0] = (byte) (0x80 | opcode);
            head[1] = 127;
            for (int i = 0; i < 8; i++) head[9 - i] = (byte) (((long) n) >> (8 * i));
        }
        out.write(head);
        out.write(payload);
        out.flush();
    }

    /** A complete message: text, or binary when {@code binary} is set. */
    static final class Msg {
        final boolean binary;
        final byte[] data;

        Msg(boolean binary, byte[] data) {
            this.binary = binary;
            this.data = data;
        }

        String text() {
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    /** Blocks for the next complete message; returns null when the connection ends. */
    Msg read() {
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        boolean binary = false;
        try {
            while (!closed) {
                int b0 = readByte();
                int b1 = readByte();
                boolean fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0f;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7f;
                if (len == 126) len = (readByte() << 8) | readByte();
                else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
                }
                if (len > MAX_MESSAGE || !masked) throw new IOException("bad frame");
                byte[] mask = new byte[4];
                readFully(mask);
                byte[] data = new byte[(int) len];
                readFully(data);
                for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];

                if (op == 0x8) { // close
                    try { writeFrame(0x8, new byte[0]); } catch (IOException ignored) {}
                    close();
                    return null;
                } else if (op == 0x9) { // ping
                    writeFrame(0xA, data);
                } else if (op == 0xA) { // pong
                    // keep-alive answered
                } else if (op == 0x1 || op == 0x2 || op == 0x0) {
                    if (op != 0x0) binary = op == 0x2;
                    msg.write(data, 0, data.length);
                    if (msg.size() > MAX_MESSAGE) throw new IOException("message too large");
                    if (fin) return new Msg(binary, msg.toByteArray());
                }
            }
        } catch (IOException e) {
            close();
        }
        return null;
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException();
        return b;
    }

    private void readFully(byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
    }

    void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
