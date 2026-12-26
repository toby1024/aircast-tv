package com.aircast.tv;

import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.Socket;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/** Shared by CastV2 and WebCast. Each connection retains its own TLS identity during renewal. */
final class CastTls {
    private static final String PASSWORD = "aircasttv";
    private static final long MAX_LIFETIME = TimeUnit.DAYS.toMillis(4);
    private static final long RENEW_BEFORE = TimeUnit.HOURS.toMillis(6);
    private final File file;
    private final String name;
    private final String ip;
    private Identity current;

    CastTls(File directory, String name, String ip) throws Exception {
        this.file = new File(directory, "cast_cert.p12");
        this.name = name;
        this.ip = ip;
        current = loadOrRenew();
    }

    synchronized Identity identity() throws Exception {
        if (!current.isFresh()) {
            current = loadOrRenew();
        }
        return current;
    }

    private Identity loadOrRenew() throws Exception {
        // Multiple activity starts can overlap while the TV generates an RSA key.
        synchronized (CastTls.class) {
            if (file.isFile()) {
                try {
                    Identity cached = new Identity(file);
                    if (cached.isFresh() && cached.matchesIp(ip)) {
                        return cached;
                    }
                } catch (Exception e) {
                    Log.w("CastTls", "Cannot load cached TLS identity, regenerating", e);
                }
            }
            File temp = new File(file.getParentFile(), file.getName() + ".tmp");
            if (!AirCastNative.generateCastCert(temp.getPath(), name, ip, PASSWORD)) {
                throw new IOException("Cannot generate Cast TLS certificate");
            }
            Identity generated = new Identity(temp);
            if (!generated.isFresh() || !generated.matchesIp(ip) || !temp.renameTo(file)) {
                throw new IOException("Cannot validate or save Cast TLS certificate");
            }
            return generated;
        }
    }

    static final class Identity {
        private final SSLContext context;
        private final X509Certificate certificate;
        final PrivateKey privateKey;
        final byte[] der;

        private Identity(File file) throws Exception {
            char[] pass = PASSWORD.toCharArray();
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (FileInputStream in = new FileInputStream(file)) {
                store.load(in, pass);
            }
            String alias = store.aliases().nextElement();
            privateKey = (PrivateKey) store.getKey(alias, pass);
            if (privateKey == null) throw new IOException("Missing Cast TLS private key");
            certificate = (X509Certificate) store.getCertificate(alias);
            der = certificate.getEncoded();
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(store, pass);
            context = SSLContext.getInstance("TLS");
            context.init(kmf.getKeyManagers(), null, null);
        }

        private boolean isFresh() {
            long now = System.currentTimeMillis();
            long start = certificate.getNotBefore().getTime();
            long end = certificate.getNotAfter().getTime();
            return start <= now && end - start <= MAX_LIFETIME && end - now > RENEW_BEFORE;
        }

        private boolean matchesIp(String ip) throws Exception {
            if ("0.0.0.0".equals(ip)) return true;
            Collection<List<?>> names = certificate.getSubjectAlternativeNames();
            if (names != null) {
                for (List<?> entry : names) {
                    if (Integer.valueOf(7).equals(entry.get(0)) && ip.equals(entry.get(1))) return true;
                }
            }
            return false;
        }

        SSLSocket wrap(Socket client) throws IOException {
            SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(
                    client, client.getInetAddress().getHostAddress(), client.getPort(), true);
            tls.setUseClientMode(false);
            tls.setSoTimeout(client.getSoTimeout());
            return tls;
        }
    }
}
