package com.xacod.xanav;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Checks GitHub Releases of XACOD-com/XANav for a newer XANav.apk and installs it in-app
 * (Android shows its normal "Install" screen; no USB or manual download needed).
 */
class Updater {
    static final String LATEST = "https://api.github.com/repos/XACOD-com/XANav/releases/latest";
    interface Js { void run(String code); }

    private final Activity act;
    private final Js js;
    private String apkUrl, version;
    private boolean busy;

    Updater(Activity a, Js js) { this.act = a; this.js = js; }

    static int code(String v) {                          // "1.2.3" -> 10203, same rule as build.gradle
        String[] p = v.replaceFirst("^v", "").split("\\.");
        int[] n = new int[3];
        for (int i = 0; i < 3 && i < p.length; i++) { try { n[i] = Integer.parseInt(p[i].replaceAll("[^0-9]", "")); } catch (Exception ignored) { } }
        return n[0] * 10000 + n[1] * 100 + n[2];
    }

    void check() {
        new Thread(() -> {
            try {
                JSONObject rel = new JSONObject(new String(get(LATEST), "UTF-8"));
                String tag = rel.getString("tag_name");
                PackageInfo me = act.getPackageManager().getPackageInfo(act.getPackageName(), 0);
                if (code(tag) <= me.versionCode) return;
                JSONArray assets = rel.getJSONArray("assets");
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.getJSONObject(i);
                    if (a.getString("name").endsWith(".apk")) apkUrl = a.getString("browser_download_url");
                }
                if (apkUrl == null) return;
                version = tag.replaceFirst("^v", "");
                String notes = rel.optString("body", "");
                JSONObject o = new JSONObject();
                o.put("version", version); o.put("current", me.versionName); o.put("notes", notes.length() > 300 ? notes.substring(0, 300) : notes);
                js.run("window.showUpdate&&showUpdate(" + o + ")");
            } catch (Exception ignored) { /* offline or GitHub unreachable: try again later */ }
        }).start();
    }

    void install() {
        if (busy || apkUrl == null) return;
        if (Build.VERSION.SDK_INT >= 26 && !act.getPackageManager().canRequestPackageInstalls()) {
            js.run("window.updateStatus&&updateStatus('Allow XANav to install updates, then tap Update again')");
            act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.getPackageName())));
            return;
        }
        busy = true;
        new Thread(() -> {
            try {
                PackageInstaller pi = act.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(act.getPackageName());
                int id = pi.createSession(params);
                try (PackageInstaller.Session s = pi.openSession(id)) {
                    HttpURLConnection c = open(apkUrl);
                    long total = c.getContentLengthLong(), done = 0, t0 = System.currentTimeMillis(), lastAt = 0; int last = -1;
                    try (InputStream in = c.getInputStream(); OutputStream out = s.openWrite("XANav.apk", 0, total > 0 ? total : -1)) {
                        byte[] b = new byte[65536]; int n;
                        while ((n = in.read(b)) > 0) {
                            out.write(b, 0, n); done += n;
                            int pct = total > 0 ? (int) (done * 100 / total) : -1;
                            long now = System.currentTimeMillis();
                            if (pct != last || now - lastAt > 500) {                // every 1 % (or twice a second when the size is unknown)
                                last = pct; lastAt = now;
                                long speed = done * 1000 / Math.max(1, now - t0);
                                js.run("window.updateProgress&&updateProgress(" + pct + "," + done + "," + total + "," + speed + ")");
                            }
                        }
                        s.fsync(out);
                    }
                    js.run("window.updateStatus&&updateStatus('Installing…')");
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    PendingIntent done2 = PendingIntent.getBroadcast(act, id, new Intent(act, UpdateReceiver.class), flags);
                    s.commit(done2.getIntentSender());
                }
            } catch (Exception e) {
                js.run("window.updateStatus&&updateStatus('Update failed — check internet and try again')");
            } finally { busy = false; }
        }).start();
    }

    private static HttpURLConnection open(String url) throws Exception {
        for (int i = 0; i < 6; i++) {                       // GitHub sends release files through redirects
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000); c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "XANav-updater");
            c.setRequestProperty("Accept", url.contains("api.github.com") ? "application/vnd.github+json" : "*/*");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) { url = new URL(new URL(url), c.getHeaderField("Location")).toString(); c.disconnect(); continue; }
            if (code != 200) throw new Exception("HTTP " + code);
            return c;
        }
        throw new Exception("too many redirects");
    }

    private static byte[] get(String url) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[16384]; int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        }
    }
}
