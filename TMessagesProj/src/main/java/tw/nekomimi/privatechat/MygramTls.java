package tw.nekomimi.privatechat;

import android.content.Context;

import java.io.InputStream;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import okhttp3.OkHttpClient;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;

/**
 * Certificate pinning for the self-hosted Mygram server.
 * Only the bundled Mygram CA (raw/mygram_ca.pem) is trusted, so a public CA or
 * a network attacker cannot MITM the HTTP API / WebSocket traffic.
 */
public final class MygramTls {
    private static volatile boolean initialized = false;
    private static volatile javax.net.ssl.SSLSocketFactory socketFactory;
    private static volatile X509TrustManager trustManager;

    private MygramTls() {}

    public static synchronized void applyTo(OkHttpClient.Builder builder) {
        if (builder == null) return;
        if (!initialized) init();
        if (socketFactory != null && trustManager != null) {
            builder.sslSocketFactory(socketFactory, trustManager);
        }
    }

    private static void init() {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) {
                FileLog.e("MygramTls: application context is null");
                return;
            }
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            X509Certificate ca;
            try (InputStream in = context.getResources().openRawResource(R.raw.mygram_ca)) {
                ca = (X509Certificate) cf.generateCertificate(in);
            }
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(null, null);
            keyStore.setCertificateEntry("mygram-ca", ca);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(keyStore);
            X509TrustManager tm = null;
            for (TrustManager t : tmf.getTrustManagers()) {
                if (t instanceof X509TrustManager) {
                    tm = (X509TrustManager) t;
                    break;
                }
            }
            if (tm == null) {
                FileLog.e("MygramTls: no X509TrustManager found");
                return;
            }
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[]{tm}, new SecureRandom());
            socketFactory = sslContext.getSocketFactory();
            trustManager = tm;
            initialized = true;
            FileLog.d("MygramTls: pinned Mygram CA loaded, subject=" + ca.getSubjectDN());
        } catch (Throwable t) {
            socketFactory = null;
            trustManager = null;
            FileLog.e("MygramTls init failed: " + t);
        }
    }
}