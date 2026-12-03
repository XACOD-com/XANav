package com.xacod.xanav;

import android.content.Context;

import java.io.InputStream;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * Older head units do not trust the Let's Encrypt roots (ISRG Root X1/X2) that search, routing and weather use.
 * The app ships those two roots and trusts them next to the unit's own certificates — full checking stays on.
 */
final class Tls {
    private static SSLSocketFactory factory;

    static synchronized void init(Context c) {
        if (factory != null) return;
        try {
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            KeyStore sys = KeyStore.getInstance("AndroidCAStore");          // the unit's own trusted roots
            sys.load(null, null);
            java.util.Enumeration<String> a = sys.aliases(); int n = 0;
            while (a.hasMoreElements()) { String al = a.nextElement(); Certificate x = sys.getCertificate(al); if (x != null) ks.setCertificateEntry("sys" + n++, x); }
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            int[] extra = { R.raw.isrg_root_x1, R.raw.isrg_root_x2 };
            for (int i = 0; i < extra.length; i++) {
                try (InputStream in = c.getResources().openRawResource(extra[i])) {
                    X509Certificate x = (X509Certificate) cf.generateCertificate(in); ks.setCertificateEntry("isrg" + i, x);
                }
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            factory = ctx.getSocketFactory();
            HttpsURLConnection.setDefaultSSLSocketFactory(factory);           // also used by the updater and map cache
        } catch (Exception e) { MainActivity.logStatic("tls setup failed: " + e); }
    }
}
