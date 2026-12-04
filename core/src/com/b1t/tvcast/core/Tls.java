package com.b1t.tvcast.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * Self-signed TLS for the HTTPS port. Browsers only allow screen/camera capture
 * (getDisplayMedia / getUserMedia) on secure origins, so the sender needs HTTPS for
 * mirroring. The cert is generated once per device + IP and kept, so a browser's
 * "proceed anyway" exception keeps working. It follows Apple's rules for TLS server
 * certs (RSA 2048, SHA-256, SAN, serverAuth EKU, validity under 825 days), otherwise
 * iOS Safari refuses it outright.
 */
final class Tls {
    private static final char[] PASS = "tvcast".toCharArray();
    private static final String ALIAS = "tvcast";

    static SSLContext context(File dir, String ip) throws Exception {
        File ksFile = new File(dir, "tls.p12");
        File ipFile = new File(dir, "tls.ip");
        KeyStore ks = null;
        if (ksFile.exists() && ip.equals(Util.readText(ipFile))) {
            try (InputStream in = new FileInputStream(ksFile)) {
                ks = KeyStore.getInstance("PKCS12");
                ks.load(in, PASS);
                X509Certificate c = (X509Certificate) ks.getCertificate(ALIAS);
                // Regenerate a month before expiry.
                if (c == null || c.getNotAfter().getTime() - System.currentTimeMillis() < 30L * 86400000L) ks = null;
            } catch (Exception e) {
                ks = null;
            }
        }
        if (ks == null) {
            ks = create(ip);
            try (OutputStream out = new FileOutputStream(ksFile)) {
                ks.store(out, PASS);
            }
            Util.writeText(ipFile, ip);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, PASS);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, new SecureRandom());
        return ctx;
    }

    static KeyStore create(String ip) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();

        byte[] sigAlg = seq(oid("1.2.840.113549.1.1.11"), new byte[]{0x05, 0x00}); // sha256WithRSA, NULL
        byte[] name = seq(set(seq(oid("2.5.4.3"), tlv(0x0C, ("TV Cast " + ip).getBytes(StandardCharsets.UTF_8)))));
        long now = System.currentTimeMillis();
        byte[] validity = seq(utc(new Date(now - 86400000L)), utc(new Date(now + 800L * 86400000L)));

        byte[] serial = new byte[16];
        new SecureRandom().nextBytes(serial);
        serial[0] = (byte) ((serial[0] & 0x3f) | 0x40); // positive, no leading zero

        byte[] san = seq(
                tlv(0x87, InetAddress.getByName(ip).getAddress()),          // iPAddress
                tlv(0x82, "localhost".getBytes(StandardCharsets.US_ASCII))); // dNSName
        byte[] exts = seq(
                seq(oid("2.5.29.19"), tlv(0x04, seq())),                                       // basicConstraints: not a CA
                seq(oid("2.5.29.15"), new byte[]{0x01, 0x01, (byte) 0xFF},                     // keyUsage (critical)
                        tlv(0x04, new byte[]{0x03, 0x02, 0x05, (byte) 0xA0})),                 // digitalSignature, keyEncipherment
                seq(oid("2.5.29.37"), tlv(0x04, seq(oid("1.3.6.1.5.5.7.3.1")))),             // extKeyUsage: serverAuth
                seq(oid("2.5.29.17"), tlv(0x04, san)));                                        // subjectAltName

        byte[] tbs = seq(
                tlv(0xA0, tlv(0x02, new byte[]{2})), // version v3
                tlv(0x02, serial),
                sigAlg, name, validity, name,
                kp.getPublic().getEncoded(),         // SubjectPublicKeyInfo
                tlv(0xA3, exts));

        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(kp.getPrivate());
        sig.update(tbs);
        byte[] s = sig.sign();
        byte[] bits = new byte[s.length + 1];
        System.arraycopy(s, 0, bits, 1, s.length);
        byte[] der = seq(tbs, sigAlg, tlv(0x03, bits));

        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry(ALIAS, kp.getPrivate(), PASS, new Certificate[]{cert});
        return ks;
    }

    // --- minimal DER encoding ---

    static byte[] tlv(int tag, byte[] value) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(value.length + 6);
        o.write(tag);
        int n = value.length;
        if (n < 0x80) {
            o.write(n);
        } else if (n < 0x100) {
            o.write(0x81);
            o.write(n);
        } else if (n < 0x10000) {
            o.write(0x82);
            o.write(n >> 8);
            o.write(n);
        } else {
            o.write(0x83);
            o.write(n >> 16);
            o.write(n >> 8);
            o.write(n);
        }
        o.write(value, 0, n);
        return o.toByteArray();
    }

    static byte[] seq(byte[]... parts) {
        return tlv(0x30, cat(parts));
    }

    static byte[] set(byte[]... parts) {
        return tlv(0x31, cat(parts));
    }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    static byte[] oid(String dotted) {
        String[] p = dotted.split("\\.");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(Integer.parseInt(p[0]) * 40 + Integer.parseInt(p[1]));
        for (int i = 2; i < p.length; i++) {
            long v = Long.parseLong(p[i]);
            byte[] tmp = new byte[10];
            int k = 0;
            do {
                tmp[k++] = (byte) (v & 0x7f);
                v >>= 7;
            } while (v > 0);
            for (int j = k - 1; j >= 0; j--) o.write(tmp[j] | (j > 0 ? 0x80 : 0));
        }
        return tlv(0x06, o.toByteArray());
    }

    static byte[] utc(Date d) {
        SimpleDateFormat f = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(0x17, f.format(d).getBytes(StandardCharsets.US_ASCII));
    }

    private Tls() {}
}
