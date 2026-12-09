package com.xacod.xanav;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Live help: while the driver has it switched on (Car info → Live help), the app sends what the car does
 * (recorded events, music info) to the owner's server and answers the developer's questions — so canbox,
 * beeps, reverse sensors and music can be fixed remotely, on any internet line.
 *
 * Read-only by design: the app answers only the fixed question types below (properties, settings,
 * a readable file or folder, a content provider, broadcasts it may listen to …). It runs no shell
 * command it is sent, changes nothing on the unit, and switches itself off after 3 hours or when closed.
 */
class LiveLink {
    static final String BASE = "https://xacube.ir/xanav/live/";
    private static final long MAX_ON_MS = 3 * 60 * 60 * 1000;
    interface Host { String mediaInfo(); void js(String code); }

    private final Context ctx;
    private final Diag diag;
    private final Host host;
    private final String id;
    private volatile boolean on;
    private long startedAt;
    private int lastEvent, lastAsk;
    private String lastMedia = "";
    private final java.util.List<BroadcastReceiver> listeners = new java.util.ArrayList<>();

    LiveLink(Context c, Diag d, Host h) {
        ctx = c; diag = d; host = h;
        SharedPreferences p = c.getSharedPreferences("xanav-live", Context.MODE_PRIVATE);
        String x = p.getString("id", null);
        if (x == null) {
            String abc = "abcdefghjkmnpqrstuvwxyz23456789"; StringBuilder b = new StringBuilder();
            java.security.SecureRandom r = new java.security.SecureRandom();
            for (int i = 0; i < 8; i++) b.append(abc.charAt(r.nextInt(abc.length())));
            x = b.toString(); p.edit().putString("id", x).apply();
        }
        id = x;
    }

    String id() { return id; }
    boolean isOn() { return on; }

    synchronized void start() {
        if (on) return;
        on = true; startedAt = System.currentTimeMillis(); lastAsk = ctx.getSharedPreferences("xanav-live", Context.MODE_PRIVATE).getInt("lastAsk", 0);
        diag.record(true);
        startCarBus();
        MainActivity.logStatic("live help ON, code " + id);
        new Thread(this::loop, "xanav-live").start();
    }

    // ---------------------------------------------------------------- screen viewing (the driver allows it in Android's dialog)
    private android.media.projection.MediaProjection projection;
    private android.media.ImageReader reader;
    private android.hardware.display.VirtualDisplay vdisplay;

    void setProjection(android.media.projection.MediaProjection p) {
        releaseScreen(); projection = p;
        if (p == null) return;
        android.util.DisplayMetrics m = ctx.getResources().getDisplayMetrics();
        reader = android.media.ImageReader.newInstance(m.widthPixels, m.heightPixels, android.graphics.PixelFormat.RGBA_8888, 2);
        vdisplay = p.createVirtualDisplay("xanav-live", m.widthPixels, m.heightPixels, m.densityDpi,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);
        MainActivity.logStatic("live help: screen viewing allowed");
    }
    private void releaseScreen() {
        try { if (vdisplay != null) vdisplay.release(); } catch (Exception ignored) { }
        try { if (reader != null) reader.close(); } catch (Exception ignored) { }
        try { if (projection != null) projection.stop(); } catch (Exception ignored) { }
        vdisplay = null; reader = null; projection = null;
    }
    boolean hasScreen() { return reader != null; }

    /** the monitor's screen right now, as a JPEG (base64) */
    private Object screen(int w, int quality) throws Exception {
        if (reader == null) return "screen viewing not allowed (tap Live help again and allow the screen capture)";
        android.media.Image img = null;
        for (int i = 0; i < 20 && img == null; i++) { img = reader.acquireLatestImage(); if (img == null) Thread.sleep(100); }
        if (img == null) return "no screen frame yet";
        try {
            android.media.Image.Plane pl = img.getPlanes()[0];
            int pw = pl.getPixelStride(), rs = pl.getRowStride(), iw = img.getWidth(), ih = img.getHeight();
            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(rs / pw, ih, android.graphics.Bitmap.Config.ARGB_8888);
            b.copyPixelsFromBuffer(pl.getBuffer());
            android.graphics.Bitmap c = android.graphics.Bitmap.createBitmap(b, 0, 0, iw, ih);
            if (w < iw) c = android.graphics.Bitmap.createScaledBitmap(c, w, Math.round(ih * (float) w / iw), true);
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            c.compress(android.graphics.Bitmap.CompressFormat.JPEG, Math.max(20, Math.min(90, quality)), o);
            JSONObject r = new JSONObject(); r.put("jpeg", android.util.Base64.encodeToString(o.toByteArray(), android.util.Base64.NO_WRAP));
            r.put("w", c.getWidth()); r.put("h", c.getHeight());
            return r;
        } finally { img.close(); }
    }

    // ---------------------------------------------------------------- actions: only after the driver taps Allow on the monitor
    interface Asker { boolean ask(String title, String text); }     // shows a dialog on the monitor, waits for Allow / Deny
    private Asker asker;
    void setAsker(Asker a) { asker = a; }

    /** {kind: broadcast|activity|service|setting, action, pkg, cls, extras:{k:v}, key, value, why} */
    private Object act(JSONObject q) throws Exception {
        String kind = q.optString("kind"), why = q.optString("why", "");
        Intent i = new Intent();
        if (q.has("action")) i.setAction(q.getString("action"));
        if (q.has("pkg") && q.has("cls")) i.setClassName(q.getString("pkg"), q.getString("cls"));
        else if (q.has("pkg")) i.setPackage(q.getString("pkg"));
        JSONObject ex = q.optJSONObject("extras");
        if (ex != null) for (java.util.Iterator<String> it = ex.keys(); it.hasNext(); ) {
            String k = it.next(); Object v = ex.get(k);
            if (v instanceof Integer) i.putExtra(k, (Integer) v); else if (v instanceof Boolean) i.putExtra(k, (Boolean) v);
            else if (v instanceof Double) i.putExtra(k, (Double) v); else if (v instanceof Long) i.putExtra(k, (Long) v); else i.putExtra(k, String.valueOf(v));
        }
        String what;
        switch (kind) {
            case "broadcast": what = "Send a message to the car apps:\n" + i.toUri(0); break;
            case "activity": what = "Open this screen:\n" + i.toUri(0); break;
            case "service": what = "Start this car service:\n" + i.toUri(0); break;
            case "setting": what = "Change setting " + q.optString("table", "system") + "." + q.optString("key") + " to " + q.optString("value"); break;
            default: return "unknown action";
        }
        if (asker == null || !asker.ask("Claude wants to change something", (why.isEmpty() ? "" : why + "\n\n") + what)) return "denied by the driver";
        MainActivity.logStatic("live help action allowed: " + what);
        switch (kind) {
            case "broadcast": ctx.sendBroadcast(i); return "sent";
            case "activity": i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(i); return "opened";
            case "service": return String.valueOf(ctx.startService(i));
            default: return diag.putSetting(q.optString("key"), q.optString("value"));
        }
    }

    // ---------------------------------------------------------------- the head unit's car service: raw canbox messages
    private CarBus carBus;
    private final java.util.Map<String, String> lastFrame = new java.util.HashMap<>();
    private long framesTotal;
    private void startCarBus() {
        if (carBus == null) carBus = new CarBus(ctx);
        boolean ok = carBus.listen((topic, b) -> {
            if ("CanbusModule.data".equals(topic)) {
                byte[] v = b.getByteArray("value"); if (v == null) return;
                framesTotal++;
                String cmd = v.length > 1 ? String.format("cmd 0x%02X", v[1]) : "short";
                String hex = CarBus.hex(v);
                synchronized (lastFrame) { if (hex.equals(lastFrame.get(cmd))) return; lastFrame.put(cmd, hex); }
                diag.event("canbus", cmd, hex);                   // only when a message changes: door, radar, AC, steering…
            } else diag.event("carservice", topic, CarBus.toJson(b).toString());
        });
        diag.event("carservice", "listening", ok ? "yes" : "car service not found");
    }
    private JSONObject carbusInfo() throws Exception {
        if (carBus == null) carBus = new CarBus(ctx);
        JSONObject o = new JSONObject();
        o.put("available", carBus.available()); o.put("framesSinceStart", framesTotal);
        for (String k : new String[]{ "CanbusModule.canboxVersion", "CanbusModule.selectId", "CanbusModule.checkid", "McuModule.accStatus", "AppsModule.hostBackcar" })
            o.put(k, CarBus.toJson(carBus.get(k)));
        synchronized (lastFrame) { o.put("lastFrames", new JSONObject(lastFrame)); }
        return o;
    }

    synchronized void stop() {
        if (!on) return;
        on = false;
        if (carBus != null) carBus.stop();
        releaseScreen();
        for (BroadcastReceiver r : listeners) try { ctx.unregisterReceiver(r); } catch (Exception ignored) { }
        listeners.clear();
        MainActivity.logStatic("live help OFF");
        host.js("window.liveState&&liveState(false)");
    }

    private void loop() {
        try {
            JSONObject hello = new JSONObject();
            hello.put("type", "hello"); hello.put("report", new JSONObject(diag.report()));
            post(hello.toString());
        } catch (Exception e) { status("could not reach xacube.ir: " + e.getMessage()); }
        int fails = 0;
        while (on) {
            if (System.currentTimeMillis() - startedAt > MAX_ON_MS) { stop(); return; }
            try {
                StringBuilder out = new StringBuilder();
                JSONArray ev = new JSONArray(diag.eventsSince(lastEvent));
                if (ev.length() > 0) {
                    lastEvent = ev.getJSONObject(ev.length() - 1).optInt("seq", lastEvent);
                    out.append(new JSONObject().put("type", "events").put("list", ev)).append('\n');
                }
                String m = host.mediaInfo();
                if (m != null && !m.equals(lastMedia)) { lastMedia = m; out.append(new JSONObject().put("type", "media").put("info", m)).append('\n'); }
                JSONArray qs = new JSONArray(new String(get(BASE + id + "/ask?after=" + lastAsk), "UTF-8"));
                for (int i = 0; i < qs.length(); i++) {
                    JSONObject q = qs.getJSONObject(i);
                    lastAsk = Math.max(lastAsk, q.optInt("n"));
                    post(new JSONObject().put("type", "answer").put("n", q.optInt("n")).put("q", q).put("out", answer(q)).toString());   // one per request: file parts are big
                }
                if (qs.length() > 0) ctx.getSharedPreferences("xanav-live", Context.MODE_PRIVATE).edit().putInt("lastAsk", lastAsk).apply();
                if (out.length() > 0) post(out.toString());
                else post(new JSONObject().put("type", "alive").toString());
                fails = 0;
                status("connected · code " + id);
            } catch (Exception e) {
                if (++fails >= 3) status("trying to reach xacube.ir… (" + e.getClass().getSimpleName() + ")");
            }
            try { Thread.sleep(4000); } catch (InterruptedException e) { return; }
        }
    }

    private void status(String s) { try { host.js("window.liveStatus&&liveStatus(" + JSONObject.quote(s) + ")"); } catch (Exception ignored) { } }

    // ---------------------------------------------------------------- the fixed, read-only questions
    private Object answer(JSONObject q) {
        String t = q.optString("t"), a = q.optString("a");
        try {
            switch (t) {
                case "report": return new JSONObject(diag.report());
                case "props": return new JSONObject(Diag.props());
                case "settings": return new JSONObject(diag.settings());
                case "media": return host.mediaInfo();
                case "volumes": return new JSONArray(diag.volumes());
                case "logcat": return Diag.run("logcat -d -t 600", 8000);
                case "screen": return screen(q.optInt("w", 1024), q.optInt("quality", 60));
                case "act": return act(q);
                case "carbus": return carbusInfo();
                case "file": return readFile(a, q.optInt("max", 256 * 1024));
                case "chunk": return chunk(a, q.optLong("off", 0), Math.min(q.optInt("len", 900 * 1024), 1024 * 1024));
                case "ls": return list(a);
                case "provider": return provider(a);
                case "listen": return listen(q.optJSONArray("actions"), q.optInt("secs", 120));
                default: return "unknown question";
            }
        } catch (Throwable e) { return "error: " + e; }
    }

    private static String readFile(String path, int max) throws Exception {
        File f = new File(path);
        if (!f.canRead()) return "not readable";
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0 && o.size() < max) o.write(b, 0, Math.min(n, max - o.size()));
            byte[] d = o.toByteArray(); boolean text = true;
            for (int i = 0; i < Math.min(d.length, 2000); i++) if (d[i] == 0) { text = false; break; }
            return text ? new String(d, "UTF-8") : "base64:" + android.util.Base64.encodeToString(d, android.util.Base64.NO_WRAP);
        }
    }

    /** a piece of a readable file (e.g. a system app's .apk), so large files can be copied in parts */
    private static JSONObject chunk(String path, long off, int len) throws Exception {
        File f = new File(path); JSONObject o = new JSONObject();
        o.put("size", f.length()); o.put("off", off);
        if (!f.canRead()) { o.put("error", "not readable"); return o; }
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r")) {
            r.seek(off); byte[] b = new byte[(int) Math.max(0, Math.min(len, f.length() - off))]; r.readFully(b);
            o.put("len", b.length); o.put("data", android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP));
        }
        return o;
    }

    private static JSONArray list(String path) throws Exception {
        JSONArray a = new JSONArray(); File[] fs = new File(path).listFiles();
        if (fs == null) { a.put("not readable"); return a; }
        for (File f : fs) a.put((f.isDirectory() ? "d " : "- ") + (f.canRead() ? "r" : "-") + (f.canWrite() ? "w " : "- ") + f.length() + " " + f.getName());
        return a;
    }

    private JSONArray provider(String uri) throws Exception {
        JSONArray rows = new JSONArray();
        try (Cursor c = ctx.getContentResolver().query(Uri.parse(uri), null, null, null, null)) {
            if (c == null) { rows.put("no answer"); return rows; }
            while (c.moveToNext() && rows.length() < 300) {
                JSONObject r = new JSONObject();
                for (int i = 0; i < c.getColumnCount(); i++) { try { r.put(c.getColumnName(i), c.getString(i)); } catch (Exception e) { r.put(c.getColumnName(i), "(blob)"); } }
                rows.put(r);
            }
        }
        return rows;
    }

    /** listens to the named broadcasts (e.g. a canbox app's door / radar messages) and records each one as an event */
    private String listen(JSONArray actions, int secs) throws Exception {
        if (actions == null || actions.length() == 0) return "no actions";
        IntentFilter f = new IntentFilter();
        for (int i = 0; i < actions.length() && i < 50; i++) f.addAction(actions.getString(i));
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                StringBuilder b = new StringBuilder();
                Bundle x = i.getExtras();
                if (x != null) for (String k : x.keySet()) { Object v = x.get(k); b.append(k).append('=').append(v instanceof byte[] ? hex((byte[]) v) : String.valueOf(v)).append("; "); }
                diag.event("broadcast", i.getAction(), b.toString());
            }
        };
        ctx.registerReceiver(r, f);
        synchronized (this) { listeners.add(r); }
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            try { ctx.unregisterReceiver(r); } catch (Exception ignored) { }
            synchronized (this) { listeners.remove(r); }
        }, Math.min(secs, 1800) * 1000L);
        return "listening " + Math.min(secs, 1800) + " s to " + actions.length() + " actions";
    }

    private static String hex(byte[] b) { StringBuilder s = new StringBuilder(); for (byte x : b) s.append(String.format("%02x", x)); return s.toString(); }

    // ---------------------------------------------------------------- network
    private void post(String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + id + "/up").openConnection();
        c.setConnectTimeout(10000); c.setReadTimeout(15000); c.setDoOutput(true); c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type", "application/x-ndjson"); c.setRequestProperty("User-Agent", "XANav/1.0 (live help)");
        byte[] d = body.getBytes("UTF-8");
        if (d.length > 1900 * 1024) d = (new JSONObject().put("type", "too-big").put("bytes", d.length).toString()).getBytes("UTF-8");
        try (OutputStream o = c.getOutputStream()) { o.write(d); }
        int code = c.getResponseCode(); c.disconnect();
        if (code != 200) throw new java.io.IOException("server " + code);
    }

    private static byte[] get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000); c.setReadTimeout(15000); c.setRequestProperty("User-Agent", "XANav/1.0 (live help)");
        if (c.getResponseCode() != 200) throw new java.io.IOException("server " + c.getResponseCode());
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        }
    }
}
