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
        MainActivity.logStatic("live help ON, code " + id);
        new Thread(this::loop, "xanav-live").start();
    }

    synchronized void stop() {
        if (!on) return;
        on = false;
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
