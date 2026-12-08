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
    /** after MapDownloader finished a new iran.pmtiles: start using it right away */
    void reloadIran(Context c) { PmTiles n = openIranMap(c); if (n != null) iran = n; }

    private boolean online() {
        try { NetworkInfo i = net.getActiveNetworkInfo(); return i != null && i.isConnected(); } catch (Exception e) { return true; }
    }

    /** Map servers this cache answers for: OpenFreeMap (main) + free backup servers used when it is unreachable. */
    static boolean handles(String host) {
        return host != null && (host.endsWith("openfreemap.org") || host.endsWith("openstreetmap.fr")
                || host.equals("tile.openstreetmap.org") || host.endsWith("tile.opentopomap.org"));
    }

    // ---------------------------------------------------------------- per-server health + live counters
    private static final class Stat { int net, cache, fail; long bytes; String err = ""; int streak; long blockedUntil; }
    private final Map<String, Stat> stats = new java.util.LinkedHashMap<>();
    private volatile int version;
    private final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();

    private synchronized Stat stat(String host) { Stat x = stats.get(host); if (x == null) { x = new Stat(); stats.put(host, x); } return x; }
    private synchronized void hit(String host, boolean fromNet, long bytes) {
        Stat x = stat(host); if (fromNet) { x.net++; x.bytes += bytes; x.streak = 0; } else x.cache++; version++;
    }
    private synchronized void miss(String host, String why) {
        Stat x = stat(host); x.fail++; x.err = why; version++;
        // a server that keeps failing is skipped for 20 s, so stuck requests never pile up (and never block the app's own files)
        if (++x.streak >= 4) { x.blockedUntil = System.currentTimeMillis() + 20000; x.streak = 2; }
    }
    private synchronized boolean blocked(String host) { Stat x = stats.get(host); return x != null && x.blockedUntil > System.currentTimeMillis(); }

    int version() { return version; }

    /** {"online":true,"type":"WIFI","hosts":{"tiles.openfreemap.org":{"net":3,"cache":10,"fail":0,"kb":120,"err":""}}} */
    synchronized String statsJson() {
        try {
            org.json.JSONObject o = new org.json.JSONObject(), h = new org.json.JSONObject();
            NetworkInfo i = null; try { i = net.getActiveNetworkInfo(); } catch (Exception ignored) { }
            o.put("online", i != null && i.isConnected());
            o.put("type", i == null ? "" : i.getTypeName());
            for (Map.Entry<String, Stat> e : stats.entrySet()) {
                Stat x = e.getValue(); org.json.JSONObject j = new org.json.JSONObject();
                j.put("net", x.net); j.put("cache", x.cache); j.put("fail", x.fail); j.put("kb", x.bytes / 1024); j.put("err", x.err);
                j.put("blocked", x.blockedUntil > System.currentTimeMillis());
                h.put(e.getKey(), j);
            }
            o.put("hosts", h);
            return o.toString();
        } catch (Exception e) { return "{}"; }
    }

    private static String host(String url) { try { return new URL(url).getHost(); } catch (Exception e) { return "?"; } }

    // ---------------------------------------------------------------- relay on the owner's server (xacube.ir/xanav/...)
    // for internet lines that block a server: the same request goes through xacube.ir, which passes it on unchanged
    static final String RELAY = "https://xacube.ir/xanav/";
    static final String RELAY_STAT = "xacube.ir relay";
    private static String relayKey(String host) {
        switch (host) {
            case "tiles.openfreemap.org": return "ofm";
            case "router.project-osrm.org": return "osrm";
            case "routing.openstreetmap.de": return "osmde";
            case "valhalla1.openstreetmap.de": return "valhalla";
            case "photon.komoot.io": return "photon";
            case "api.open-meteo.com": return "meteo";
            case "overpass-api.de": return "overpass";
            default: return null;
        }
    }
    static String relayUrl(String url) {
        try {
            URL u = new URL(url); String k = relayKey(u.getHost()); if (k == null) return null;
            String path = u.getFile(); if (path.startsWith("/")) path = path.substring(1);
            return RELAY + k + "/" + path;
        } catch (Exception e) { return null; }
    }
    // a server that failed directly goes through the relay first for the next 30 minutes
    private final Map<String, Long> viaRelay = new java.util.concurrent.ConcurrentHashMap<>();
    private boolean preferRelay(String host) { Long t = viaRelay.get(host); return t != null && t > System.currentTimeMillis(); }
    private void useRelay(String host, String why) {
        if (!preferRelay(host)) MainActivity.logStatic(host + " unreachable (" + why + ") — using the xacube.ir relay");
        viaRelay.put(host, System.currentTimeMillis() + 30 * 60 * 1000);
    }
    /** direct first (or relay first when the direct way failed recently); the other way on failure. */
    private byte[][] downloadAny(String url, boolean immutable) throws Exception {
        String host = host(url), r = relayUrl(url);
        if (r != null && preferRelay(host)) {
            try { byte[][] got = download(r, immutable); relayHit(got); return got; }
            catch (Exception e) { synchronized (this) { stat(RELAY_STAT).fail++; stat(RELAY_STAT).err = shortErr(e); version++; } }
            return download(url, immutable);
        }
        try { return download(url, immutable); }
        catch (Exception e) {
            if (r == null) throw e;
            useRelay(host, shortErr(e));
            byte[][] got = download(r, immutable); relayHit(got); return got;
        }
    }
    private void relayHit(byte[][] got) { hit(RELAY_STAT, true, got == null ? 0 : got[0].length); }

    private WebResourceResponse offlineTile(String url, String host) {
        if (iran == null) return null;
        Matcher m = VECTOR_TILE.matcher(url);
        if (!m.find()) return null;
        try {
            byte[] t = iran.tile(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
            if (t != null) { hit(host, false, 0); return response(t, "application/x-protobuf", url); }
        } catch (Exception ignored) { }
        return null;
    }

    WebResourceResponse get(String url) {
        String host = host(url);
        boolean immutable = url.matches(".*\\.(pbf|mvt|png|webp|jpg)(\\?.*)?$") || url.contains("/fonts/") || url.contains("/sprites/");
        boolean style = url.contains("/styles/");
        // the online map's own tiles come first (the owner prefers its look); the offline Iran file is the fallback
        // when there is no internet, the server is blocked / failing, or a tile does not arrive in time
        if (!online() || blocked(host)) { WebResourceResponse o = offlineTile(url, host); if (o != null) return o; }
        File f = new File(dir, hash(url));
        File meta = new File(dir, hash(url) + ".t");
        // 2) saved copy first for tiles, fonts, icons and the style itself (style is refreshed in the background)
        if ((immutable || style) && f.exists()) { hit(host, false, 0); if (style) refreshLater(url, f, meta); return serve(f, meta); }
        if (immutable || style) { WebResourceResponse s = seed(url); if (s != null) { hit(host, false, 0); if (style) refreshLater(url, f, meta); return s; } }
        if (!online() || (blocked(host) && relayUrl(url) == null)) {                                             // offline / server not answering: no waiting
            if (!online()) miss(host, "no internet"); else synchronized (this) { stat(host).fail++; version++; }
            if (f.exists()) { hit(host, false, 0); return serve(f, meta); }
            WebResourceResponse s = seed(url); return s != null ? s : empty(404);
        }
        // 3) internet, with a hard deadline (covers slow DNS and filtered connections that just hang)
        try {
            byte[][] got = pool.submit(() -> downloadAny(url, immutable)).get(iran != null && VECTOR_TILE.matcher(url).find() ? 5 : immutable ? 12 : 9, java.util.concurrent.TimeUnit.SECONDS);   // offline file waiting: do not wait long
            if (got != null) {
                String type = new String(got[1], "UTF-8");
                write(f, got[0]); write(meta, got[1]);
                hit(host, true, got[0].length);
                return response(got[0], type, url);
            }
            synchronized (this) { stat(host).streak = 0; }
            return empty(404);                                                      // server answered: tile simply does not exist
        } catch (java.util.concurrent.TimeoutException e) { miss(host, "timeout");
        } catch (java.util.concurrent.ExecutionException e) { miss(host, shortErr(e.getCause()));
        } catch (Exception e) { miss(host, shortErr(e)); }
        if (f.exists()) return serve(f, meta);
        { WebResourceResponse o = offlineTile(url, host); if (o != null) return o; }
        WebResourceResponse s = seed(url);
        return s != null ? s : empty(404);
    }

    // ---------------------------------------------------------------- search / routing / weather / speed limits
    // fetched by the app (not the WebView) so they work on units whose WebView cannot reach them
    static boolean isApi(String host) {
        return host != null && (host.equals("photon.komoot.io") || host.equals("router.project-osrm.org") || host.equals("routing.openstreetmap.de") || host.equals("valhalla1.openstreetmap.de")
                || host.equals("api.open-meteo.com") || host.equals("overpass-api.de"));
    }

    // a service the app's own connection cannot reach is left to the WebView's own network for 10 minutes
    private final Map<String, Long> direct = new java.util.concurrent.ConcurrentHashMap<>();
    boolean isDirect(String host) { Long t = direct.get(host); return t != null && t > System.currentTimeMillis(); }

    WebResourceResponse api(String url) {
        String host = host(url);
        if (!online()) { miss(host, "no internet"); return status(503, "Offline", "text/plain", new byte[0]); }
        try {
            Object[] got = pool.submit(() -> {
                String r = relayUrl(url);
                if (r != null && preferRelay(host)) {
                    try { Object[] x = apiCall(r); hit(RELAY_STAT, true, ((byte[]) x[1]).length); return x; } catch (Exception e) { return apiCall(url); }
                }
                try { return apiCall(url); }
                catch (Exception e) {
                    if (r == null) throw e;
                    useRelay(host, shortErr(e));
                    Object[] x = apiCall(r); hit(RELAY_STAT, true, ((byte[]) x[1]).length); return x;
                }
            }).get(25, java.util.concurrent.TimeUnit.SECONDS);
            int code = (Integer) got[0]; byte[] body = (byte[]) got[1];
            String type = got[2] == null ? "application/json" : ((String) got[2]).split(";")[0].trim();
            if (code < 400) hit(host, true, body.length); else miss(host, "HTTP " + code);
            return status(code, code < 400 ? "OK" : "Error", type, body);
        } catch (java.util.concurrent.TimeoutException e) { return failed(host, "timeout");
        } catch (java.util.concurrent.ExecutionException e) { return failed(host, shortErr(e.getCause()) + ": " + e.getCause());
        } catch (Exception e) { return failed(host, shortErr(e) + ": " + e); }
    }

    private static Object[] apiCall(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(7000); c.setReadTimeout(12000);
        c.setRequestProperty("User-Agent", "XANav/1.0 (car navigation)");
        int code = c.getResponseCode();
        if (code >= 500 && url.startsWith(RELAY)) throw new java.io.IOException("relay HTTP " + code);
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        return new Object[]{ code, in == null ? new byte[0] : read(in), c.getContentType() };
    }

    private WebResourceResponse failed(String host, String why) {
        miss(host, why.length() > 80 ? why.substring(0, 80) : why);
        direct.put(host, System.currentTimeMillis() + 10 * 60 * 1000);
        MainActivity.logStatic("api " + host + " failed: " + why + " — next tries go through the WebView");
        try { return status(502, "Bad Gateway", "text/plain", ("XANav: " + why).getBytes("UTF-8")); }
        catch (Exception e) { return status(502, "Bad Gateway", "text/plain", new byte[0]); }
    }

    private static WebResourceResponse status(int code, String reason, String mime, byte[] body) {
        Map<String, String> h = new HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        return new WebResourceResponse(mime, "utf-8", code, reason, h, new ByteArrayInputStream(body));
    }

    private static String shortErr(Throwable t) {
        if (t == null) return "error";
        String msg = String.valueOf(t.getMessage());
        if (msg.contains("Trust anchor") || msg.contains("CertPath")) return "certificate not trusted";
        String n = t.getClass().getSimpleName().replace("Exception", "");
        if (t instanceof java.net.UnknownHostException) return "DNS failed";
        if (t instanceof java.net.SocketTimeoutException) return "timeout";
        if (t instanceof javax.net.ssl.SSLException) return "secure connection cut";
        if (t instanceof java.net.ConnectException) return "connection refused";
        return n.isEmpty() ? "error" : n;
    }

    /** body + content type, null for 204/404; throws for anything else. */
    private static byte[][] download(String url, boolean immutable) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(immutable ? 7000 : 5000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", "XANav/1.0 (car navigation)");
        int code = c.getResponseCode();
        if (code == 200) {
            byte[] body = read(c.getInputStream());
            String type = c.getContentType();
            String mime = type == null ? "" : type;
            if (mime.startsWith("text/html")) throw new java.io.IOException("filtered");   // an ISP block page, not map data
            return new byte[][]{ body, mime.getBytes("UTF-8") };
        }
        if (code == 204 || code == 404) return null;
        throw new java.io.IOException("HTTP " + code);
    }

    private final java.util.Set<String> refreshing = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private void refreshLater(String url, File f, File meta) {
        if (!online() || !refreshing.add(url)) return;
        pool.submit(() -> {
            try { byte[][] got = download(url, false); if (got != null) { write(f, got[0]); write(meta, got[1]); } } catch (Exception ignored) { }
        });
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
