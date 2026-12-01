package com.xacod.xanav;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Disk cache for the map (style, tiles, fonts, icons). Every area you have seen once keeps working
 * without internet. Tiles: cache first. Style/TileJSON: internet first, cache when offline.
 */
class TileCache {
    private static final long MAX_BYTES = 800L * 1024 * 1024;
    private static final Pattern VECTOR_TILE = Pattern.compile("/(?:backup_)?planet/[^/]+/(\\d+)/(\\d+)/(\\d+)\\.pbf");
    private final File dir;
    private final AssetManager assets;
    private final ConnectivityManager net;
    private PmTiles iran;                     // full offline map of Iran (null if not installed)

    TileCache(Context c) {
        dir = new File(c.getFilesDir(), "mapcache");
        dir.mkdirs();
        assets = c.getAssets();
        net = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        iran = openIranMap(c);
        new Thread(this::trim).start();
    }

    /** A newer iran.pmtiles copied to the unit wins over the one inside the APK. */
    private static PmTiles openIranMap(Context c) {
        File[] files = { c.getExternalFilesDir(null) == null ? null : new File(c.getExternalFilesDir(null), "iran.pmtiles"),
                         new File(c.getFilesDir(), "iran.pmtiles") };
        for (File f : files) {
            try { if (f != null && f.exists()) return new PmTiles(new java.io.FileInputStream(f).getChannel(), 0); } catch (Exception ignored) { }
        }
        try {
            AssetFileDescriptor afd = c.getAssets().openFd("iran.pmtiles");
            return new PmTiles(new java.io.FileInputStream(afd.getFileDescriptor()).getChannel(), afd.getStartOffset());
        } catch (Exception e) { return null; }
    }

    boolean hasOfflineIran() { return iran != null; }

    private boolean online() {
        try { NetworkInfo i = net.getActiveNetworkInfo(); return i != null && i.isConnected(); } catch (Exception e) { return true; }
    }

    static boolean handles(String host) {
        return host != null && host.endsWith("openfreemap.org");
    }

    WebResourceResponse get(String url) {
        boolean immutable = url.matches(".*\\.(pbf|mvt|png|webp|jpg)(\\?.*)?$") || url.contains("/fonts/") || url.contains("/sprites/");
        // 1) Iran vector tiles straight from the offline map file
        if (iran != null) {
            Matcher m = VECTOR_TILE.matcher(url);
            if (m.find()) {
                try {
                    byte[] t = iran.tile(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
                    if (t != null) return response(t, "application/x-protobuf", url);
                } catch (Exception ignored) { }
            }
        }
        File f = new File(dir, hash(url));
        File meta = new File(dir, hash(url) + ".t");
        if (immutable && f.exists()) return serve(f, meta);
        if (immutable) { WebResourceResponse s = seed(url); if (s != null) return s; }   // 2) bundled icons / fonts
        if (!online()) {                                                              // offline: no waiting on timeouts
            if (f.exists()) return serve(f, meta);
            WebResourceResponse s = seed(url); return s != null ? s : empty(404);
        }
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(immutable ? 8000 : 4000);
            c.setReadTimeout(12000);
            c.setRequestProperty("User-Agent", "XANav/1.0");
            int code = c.getResponseCode();
            if (code == 200) {
                byte[] body = read(c.getInputStream());
                String type = c.getContentType();
                write(f, body);
                write(meta, (type == null ? "" : type).getBytes("UTF-8"));
                return response(body, type, url);
            }
            if (code == 204 || code == 404) return empty(code);
        } catch (Exception ignored) { /* offline: fall through to the cache */ }
        if (f.exists()) return serve(f, meta);
        WebResourceResponse s = seed(url);
        return s != null ? s : empty(404);
    }

    /** Style, tile index, icons and fonts shipped inside the APK (tools/fetch_offline_seed.py). */
    private WebResourceResponse seed(String url) {
        String h = hash(url);
        try {
            byte[] body = read(assets.open("seed/" + h));
            String type = null;
            try { type = new String(read(assets.open("seed/" + h + ".t")), "UTF-8"); } catch (Exception ignored) { }
            return response(body, type, url);
        } catch (Exception e) { return null; }
    }

    private WebResourceResponse serve(File f, File meta) {
        try {
            String type = meta.exists() ? new String(read(new FileInputStream(meta)), "UTF-8") : null;
            f.setLastModified(System.currentTimeMillis());          // keep recently used tiles
            return response(read(new FileInputStream(f)), type, f.getName());
        } catch (Exception e) { return empty(404); }
    }

    private static WebResourceResponse response(byte[] body, String type, String url) {
        String mime = type != null && !type.isEmpty() ? type.split(";")[0].trim() : MainActivity.mime(url);
        WebResourceResponse r = new WebResourceResponse(mime, null, new ByteArrayInputStream(body));
        Map<String, String> h = new HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        r.setResponseHeaders(h);
        return r;
    }

    private static WebResourceResponse empty(int code) {
        WebResourceResponse r = new WebResourceResponse("application/octet-stream", null, code, code == 204 ? "No Content" : "Not Found",
                null, new ByteArrayInputStream(new byte[0]));
        Map<String, String> h = new HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        r.setResponseHeaders(h);
        return r;
    }

    private void trim() {                                           // keep the cache under MAX_BYTES, oldest first
        File[] all = dir.listFiles(); if (all == null) return;
        long total = 0; for (File x : all) total += x.length();
        if (total < MAX_BYTES) return;
        Arrays.sort(all, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File x : all) { if (total < MAX_BYTES * 0.8) break; total -= x.length(); x.delete(); }
    }

    private static byte[] read(InputStream in) throws Exception {
        try (InputStream i = in) {
            ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[16384]; int n;
            while ((n = i.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        }
    }

    private static void write(File f, byte[] data) throws Exception {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(data); }
        tmp.renameTo(f);
    }

    private static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes("UTF-8"));
            StringBuilder b = new StringBuilder(); for (byte x : d) b.append(String.format("%02x", x)); return b.toString();
        } catch (Exception e) { return Integer.toHexString(s.hashCode()); }
    }
}
