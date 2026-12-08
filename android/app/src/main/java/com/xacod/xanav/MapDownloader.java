package com.xacod.xanav;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Downloads the offline map of all Iran (iran.pmtiles, built by tools/build_iran_map.sh) from the owner's server.
 * Resumable: an interrupted download continues where it stopped. When done, the map is used at once —
 * every street in Iran then draws from the file, with no internet and no blocked servers.
 */
class MapDownloader {
    static final String BASE = "https://xacube.ir/xanav/map/";
    interface Js { void run(String code); }

    private final Context ctx;
    private final TileCache tiles;
    private final Js js;
    private final SharedPreferences prefs;
    private volatile boolean busy, stop;
    private volatile long done, total;
    private volatile String remoteVersion = "";
    private volatile long remoteSize;

    MapDownloader(Context c, TileCache tiles, Js js) {
        this.ctx = c; this.tiles = tiles; this.js = js;
        this.prefs = c.getSharedPreferences("xanav-map", Context.MODE_PRIVATE);
    }

    private File dir() { File d = ctx.getExternalFilesDir(null); return d != null ? d : ctx.getFilesDir(); }
    private File target() { return new File(dir(), "iran.pmtiles"); }
    private File part() { return new File(dir(), "iran.pmtiles.part"); }

    /** {"installed":true,"version":"…","remote":"…","size":…,"busy":false,"done":…,"total":…,"free":…} */
    String status() {
        try {
            JSONObject o = new JSONObject();
            o.put("installed", tiles.hasOfflineIran());
            o.put("version", prefs.getString("version", target().exists() ? "?" : ""));
            o.put("remote", remoteVersion); o.put("size", remoteSize);
            o.put("busy", busy); o.put("done", busy ? done : part().length()); o.put("total", total);
            o.put("free", dir().getUsableSpace());
            return o.toString();
        } catch (Exception e) { return "{}"; }
    }

    /** looks at the server for the map's version and size, then tells the page (window.mapInfo). */
    void check() {
        new Thread(() -> {
            try {
                JSONObject j = new JSONObject(new String(get(BASE + "iran.json"), "UTF-8"));
                remoteVersion = j.optString("version", ""); remoteSize = j.optLong("size", 0);
            } catch (Exception e) { MainActivity.logStatic("map info: " + e); }
            js.run("window.mapInfo&&mapInfo(" + status() + ")");
        }).start();
    }

    void cancel() { stop = true; }

    void start() {
        if (busy) return;
        busy = true; stop = false;
        new Thread(() -> {
            try {
                if (remoteSize == 0) {
                    JSONObject j = new JSONObject(new String(get(BASE + "iran.json"), "UTF-8"));
                    remoteVersion = j.optString("version", ""); remoteSize = j.optLong("size", 0);
                }
                File p = part();
                // a half-finished file from an older map version cannot be continued
                if (!remoteVersion.equals(prefs.getString("partVersion", ""))) { p.delete(); prefs.edit().putString("partVersion", remoteVersion).apply(); }
                long have = p.length();
                if (dir().getUsableSpace() < remoteSize - have + 50L * 1024 * 1024)
                    throw new Exception("not enough free space: need " + (remoteSize - have) / 1048576 + " MB, have " + dir().getUsableSpace() / 1048576 + " MB");
                HttpURLConnection c = (HttpURLConnection) new URL(BASE + "iran.pmtiles").openConnection();
                c.setConnectTimeout(15000); c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", "XANav/1.0 (car navigation)");
                if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
                int code = c.getResponseCode();
                if (code == 200) have = 0;                       // server ignored the range: start over
                else if (code != 206) throw new Exception("server answered " + code);
                total = remoteSize > 0 ? remoteSize : have + c.getContentLengthLong(); done = have;
                long t0 = System.currentTimeMillis(), lastAt = 0, start = have; int last = -1;
                try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(p, have > 0)) {
                    byte[] b = new byte[65536]; int n;
                    while ((n = in.read(b)) > 0) {
                        if (stop) throw new InterruptedException("stopped");
                        out.write(b, 0, n); done += n;
                        int pct = total > 0 ? (int) (done * 100 / total) : -1;
                        long now = System.currentTimeMillis();
                        if (pct != last || now - lastAt > 1000) {
                            last = pct; lastAt = now;
                            long speed = (done - start) * 1000 / Math.max(1, now - t0);
                            js.run("window.mapProgress&&mapProgress(" + pct + "," + done + "," + total + "," + speed + ")");
                        }
                    }
                }
                if (remoteSize > 0 && p.length() != remoteSize) throw new Exception("download incomplete (" + p.length() / 1048576 + " of " + remoteSize / 1048576 + " MB) — tap again to continue");
                File t = target();
                if (t.exists() && !t.delete()) throw new Exception("could not replace the old map");
                if (!p.renameTo(t)) throw new Exception("could not save the map");
                prefs.edit().putString("version", remoteVersion).apply();
                tiles.reloadIran(ctx);
                MainActivity.logStatic("offline Iran map installed: " + remoteVersion + " " + t.length() / 1048576 + " MB");
                js.run("window.mapDone&&mapDone(true,'Offline Iran map ready')");
            } catch (InterruptedException e) {
                js.run("window.mapDone&&mapDone(false,'Paused — tap Download to continue')");
            } catch (Exception e) {
                MainActivity.logStatic("map download: " + e);
                js.run("window.mapDone&&mapDone(false," + JSONObject.quote("Map download stopped: " + e.getMessage()) + ")");
            } finally { busy = false; }
        }).start();
    }

    private static byte[] get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "XANav/1.0 (car navigation)");
        if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[16384]; int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        }
    }
}
