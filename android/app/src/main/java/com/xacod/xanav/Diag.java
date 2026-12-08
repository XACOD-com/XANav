package com.xacod.xanav;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.hardware.input.InputManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.InputDevice;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * "Car info" screen: everything a normal app may read about the head unit (no root, no developer options),
 * plus a recorder that shows which system values change when a door opens or reverse gear is selected.
 */
final class Diag {
    /** Package / activity names that belong to canbox, MCU, radar, camera and factory-settings software. */
    private static final Pattern CAR = Pattern.compile("(?i)can|car|syu|mcu|radar|park|revers|backcar|avm|camera|cam\\b|hct|microntek|"
            + "fyt|zxw|ts\\.|tw\\.|factory|vehicle|obd|steer|swc|keyboard|bt|bluetooth|launcher|settings|setting|navi|carplay|zlink|easy");
    private final Context ctx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Callback out;
    private boolean recording;
    private Map<String, String> lastProps, lastSettings;
    private ContentObserver observer;
    private Object soundCb;

    interface Callback { void js(String code); }

    private static volatile Diag instance;
    private final java.util.ArrayList<JSONObject> buffer = new java.util.ArrayList<>();   // for remote help
    private int seq;

    Diag(Context c, Callback out) { this.ctx = c; this.out = out; instance = this; }

    static void onNotification(String what, String text) {
        Diag d = instance; if (d != null && d.recording) d.send("notification", what, null, text);
    }

    synchronized String eventsSince(int after) {
        JSONArray a = new JSONArray();
        for (JSONObject j : buffer) if (j.optInt("seq") > after) a.put(j);
        return a.toString();
    }
    boolean isRecording() { return recording; }

    // ---------------------------------------------------------------- full report
    String report() {
        JSONObject o = new JSONObject();
        try {
            JSONObject dev = new JSONObject();
            dev.put("manufacturer", Build.MANUFACTURER); dev.put("brand", Build.BRAND); dev.put("model", Build.MODEL);
            dev.put("device", Build.DEVICE); dev.put("product", Build.PRODUCT); dev.put("board", Build.BOARD); dev.put("hardware", Build.HARDWARE);
            dev.put("android", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"); dev.put("build", Build.DISPLAY);
            dev.put("fingerprint", Build.FINGERPRINT); dev.put("cpu", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?");
            try { dev.put("xanav", ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName); } catch (Exception ignored) { }
            o.put("device", dev);
            o.put("props", new JSONObject(props()));
            o.put("settings", new JSONObject(settings()));
            o.put("carApps", carApps());
            o.put("inputs", inputs());
            o.put("usb", usb());
            o.put("serial", serial());
            o.put("carParts", carParts());
            o.put("sounds", sounds());
            o.put("notifications", notifications());
            o.put("canWriteSettings", Build.VERSION.SDK_INT < 23 || Settings.System.canWrite(ctx));
            o.put("xanavLog", tail(new File(ctx.getExternalFilesDir(null), "xanav-log.txt"), 300));
            o.put("logcat", run("logcat -d -t 400", 8000));
        } catch (Exception e) { try { o.put("error", e.toString()); } catch (Exception ignored) { } }
        String s = o.toString();
        try {                                                // also kept on the unit for later
            File f = new File(ctx.getExternalFilesDir(null), "xanav-car-report.json");
            try (FileWriter w = new FileWriter(f)) { w.write(s); }
        } catch (Exception ignored) { }
        return s;
    }

    /** All system properties (getprop), e.g. MCU version, canbox type, platform. */
    static Map<String, String> props() {
        Map<String, String> m = new TreeMap<>();
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"getprop"});
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    int a = line.indexOf("]: [");
                    if (line.startsWith("[") && a > 0 && line.endsWith("]")) m.put(line.substring(1, a), line.substring(a + 4, line.length() - 1));
                }
            }
        } catch (Exception ignored) { }
        return m;
    }

    /** Settings.System / Global / Secure rows that apps may read (vendors keep canbox options here). */
    Map<String, String> settings() {
        Map<String, String> m = new TreeMap<>();
        Uri[] uris = { Settings.System.CONTENT_URI, Settings.Global.CONTENT_URI, Settings.Secure.CONTENT_URI };
        String[] tag = { "system", "global", "secure" };
        for (int i = 0; i < uris.length; i++) {
            try (Cursor c = ctx.getContentResolver().query(uris[i], new String[]{"name", "value"}, null, null, null)) {
                while (c != null && c.moveToNext()) m.put(tag[i] + "." + c.getString(0), String.valueOf(c.getString(1)));
            } catch (Exception ignored) { }
        }
        return m;
    }

    /** Installed car-related apps and the screens of theirs that can be opened (hidden canbox / factory pages). */
    private JSONArray carApps() throws Exception {
        PackageManager pm = ctx.getPackageManager();
        JSONArray arr = new JSONArray();
        for (PackageInfo pi : pm.getInstalledPackages(PackageManager.GET_ACTIVITIES)) {
            ApplicationInfo ai = pi.applicationInfo;
            String label = ai == null ? "" : String.valueOf(pm.getApplicationLabel(ai));
            boolean match = CAR.matcher(pi.packageName).find() || CAR.matcher(label).find();
            if (!match || pi.packageName.startsWith("com.google.") || pi.packageName.equals(ctx.getPackageName())) continue;
            JSONObject a = new JSONObject();
            a.put("pkg", pi.packageName); a.put("label", label); a.put("version", pi.versionName);
            a.put("system", ai != null && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
            JSONArray acts = new JSONArray();
            if (pi.activities != null) for (ActivityInfo act : pi.activities) {
                if (!act.exported || !act.enabled) continue;
                acts.put(act.name);
            }
            a.put("screens", acts);
            arr.put(a);
        }
        return arr;
    }

    private JSONArray inputs() throws Exception {
        JSONArray arr = new JSONArray();
        InputManager im = (InputManager) ctx.getSystemService(Context.INPUT_SERVICE);
        for (int id : im.getInputDeviceIds()) {
            InputDevice d = im.getInputDevice(id); if (d == null) continue;
            arr.put(d.getName() + " · sources 0x" + Integer.toHexString(d.getSources()) + (d.isVirtual() ? " · virtual" : ""));
        }
        return arr;
    }

    private JSONArray usb() throws Exception {
        JSONArray arr = new JSONArray();
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        if (um != null) for (UsbDevice d : um.getDeviceList().values())
            arr.put(String.format("%04x:%04x %s %s", d.getVendorId(), d.getProductId(),
                    Build.VERSION.SDK_INT >= 21 ? String.valueOf(d.getManufacturerName()) : "", Build.VERSION.SDK_INT >= 21 ? String.valueOf(d.getProductName()) : ""));
        return arr;
    }

    /** Serial ports — the canbox usually talks to the unit's MCU over one of these. */
    private JSONArray serial() {
        JSONArray arr = new JSONArray();
        File[] all = new File("/dev").listFiles();
        if (all != null) for (File f : all) {
            String n = f.getName();
            if (n.startsWith("ttyS") || n.startsWith("ttyMT") || n.startsWith("ttyUSB") || n.startsWith("ttyACM") || n.startsWith("ttyHS") || n.contains("mcu") || n.contains("can"))
                arr.put(n + (f.canRead() ? " · readable" : " · locked"));
        }
        return arr;
    }

    /** Services, receivers and data providers of the car apps (where the canbox logic lives). */
    private JSONArray carParts() {
        JSONArray arr = new JSONArray();
        PackageManager pm = ctx.getPackageManager();
        int flags = PackageManager.GET_SERVICES | PackageManager.GET_RECEIVERS | PackageManager.GET_PROVIDERS;
        for (PackageInfo pi : pm.getInstalledPackages(flags)) {
            ApplicationInfo ai = pi.applicationInfo;
            String label = ai == null ? "" : String.valueOf(pm.getApplicationLabel(ai));
            if (!(CAR.matcher(pi.packageName).find() || CAR.matcher(label).find()) || pi.packageName.startsWith("com.google.")) continue;
            try {
                JSONObject a = new JSONObject(); a.put("pkg", pi.packageName);
                JSONArray sv = new JSONArray(), rc = new JSONArray(), pv = new JSONArray();
                if (pi.services != null) for (android.content.pm.ServiceInfo x : pi.services) sv.put(x.name + (x.exported ? " (open)" : ""));
                if (pi.receivers != null) for (ActivityInfo x : pi.receivers) rc.put(x.name + (x.exported ? " (open)" : ""));
                if (pi.providers != null) for (android.content.pm.ProviderInfo x : pi.providers) pv.put(x.authority + (x.exported ? " (open)" : ""));
                a.put("services", sv); a.put("receivers", rc); a.put("providers", pv);
                arr.put(a);
            } catch (Exception ignored) { }
        }
        return arr;
    }

    /** Sounds playing right now (usage tells a door chime from music / navigation). */
    private JSONArray sounds() {
        JSONArray arr = new JSONArray();
        if (Build.VERSION.SDK_INT < 26) return arr;
        try {
            android.media.AudioManager am = (android.media.AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            for (android.media.AudioPlaybackConfiguration c : am.getActivePlaybackConfigurations()) arr.put(soundText(c));
        } catch (Exception ignored) { }
        return arr;
    }

    private String soundText(Object c) {
        try {
            android.media.AudioAttributes a = ((android.media.AudioPlaybackConfiguration) c).getAudioAttributes();
            String who = "";
            try {                                                // hidden on most units; works on some
                int uid = (Integer) c.getClass().getMethod("getClientUid").invoke(c);
                if (uid > 0) who = " · " + ctx.getPackageManager().getNameForUid(uid);
            } catch (Exception ignored) { }
            return "usage " + a.getUsage() + " (" + usageName(a.getUsage()) + ") · content " + a.getContentType() + who;
        } catch (Exception e) { return String.valueOf(c); }
    }

    private static String usageName(int u) {
        switch (u) {
            case 1: return "media"; case 2: return "call"; case 3: return "call tone"; case 4: return "alarm"; case 5: return "notification";
            case 6: return "ringtone"; case 11: return "accessibility"; case 12: return "navigation voice"; case 13: return "system sound / chime";
            case 14: return "game"; case 16: return "assistant"; default: return "other";
        }
    }

    private JSONArray notifications() {
        JSONArray arr = new JSONArray();
        MediaListener l = MediaListener.live;
        if (l == null) { arr.put("(notification access not given)"); return arr; }
        try { for (android.service.notification.StatusBarNotification n : l.getActiveNotifications()) arr.put(MediaListener.describe(n)); } catch (Exception ignored) { }
        return arr;
    }

    static String tail(File f, int lines) {
            try (BufferedReader r = new BufferedReader(new java.io.FileReader(f))) {
                java.util.ArrayDeque<String> q = new java.util.ArrayDeque<>(); String l;
                while ((l = r.readLine()) != null) { q.addLast(l); if (q.size() > lines) q.removeFirst(); }
                return android.text.TextUtils.join("\n", q);
            } catch (Exception x) { return ""; }
    }

    /** Runs a command as XANav itself (no root): only what this app is allowed to see. */
    static String run(String cmd, long timeoutMs) {
        try {
            Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder b = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String l; while ((l = r.readLine()) != null && b.length() < 300_000) b.append(l).append('\n');
                } catch (Exception ignored) { }
            });
            reader.start(); reader.join(timeoutMs); p.destroy();
            return b.toString();
        } catch (Exception e) { return "error: " + e; }
    }

    /** Change a system setting (needs "modify system settings" allowed for XANav). */
    String putSetting(String key, String value) {
        try {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(ctx)) return "not allowed yet: tap 'Allow setting changes' in Car info";
            return Settings.System.putString(ctx.getContentResolver(), key, value) ? "ok" : "refused";
        } catch (Exception e) { return e.getClass().getSimpleName() + ": " + e.getMessage(); }
    }

    // ---------------------------------------------------------------- sound channels (find and quiet the door chime)
    private static final int[] STREAMS = { 1, 5, 4, 2, 3, 0, 10 };
    private static final String[] STREAM_NAMES = { "System sounds", "Notifications", "Alarms", "Ringtone", "Music & media", "Calls", "Accessibility" };

    String volumes() {
        JSONArray arr = new JSONArray();
        android.media.AudioManager am = (android.media.AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        for (int i = 0; i < STREAMS.length; i++) {
            try {
                JSONObject o = new JSONObject();
                o.put("stream", STREAMS[i]); o.put("name", STREAM_NAMES[i]);
                o.put("vol", am.getStreamVolume(STREAMS[i])); o.put("max", am.getStreamMaxVolume(STREAMS[i]));
                arr.put(o);
            } catch (Exception ignored) { }
        }
        return arr.toString();
    }

    String setVolume(int stream, int vol) {
        try {
            android.media.AudioManager am = (android.media.AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            am.setStreamVolume(stream, Math.max(0, Math.min(vol, am.getStreamMaxVolume(stream))), android.media.AudioManager.FLAG_PLAY_SOUND);
            MainActivity.logStatic("volume stream " + stream + " -> " + am.getStreamVolume(stream));
            return "ok";
        } catch (Exception e) { return e.getClass().getSimpleName() + ": " + e.getMessage(); }
    }

    // ---------------------------------------------------------------- open a hidden screen / developer options
    String open(String pkg, String cls) {
        try {
            Intent i = new Intent(); i.setComponent(new ComponentName(pkg, cls)); i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i); return "ok";
        } catch (Exception e) { return e.getClass().getSimpleName() + ": " + e.getMessage(); }
    }

    String openSettings(String which) {
        if ("write".equals(which) && Build.VERSION.SDK_INT >= 23) {
            try { Intent i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + ctx.getPackageName()));
                  i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(i); return "ok"; } catch (Exception e) { return "not available"; }
        }
        String[] actions = "dev".equals(which)
                ? new String[]{ Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, "com.android.settings.APPLICATION_DEVELOPMENT_SETTINGS" }
                : new String[]{ Settings.ACTION_DEVICE_INFO_SETTINGS };
        for (String a : actions) {
            try { Intent i = new Intent(a); i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(i); return "ok"; } catch (Exception ignored) { }
        }
        if ("dev".equals(which)) {                          // some units only have it as a direct screen
            try {
                Intent i = new Intent(); i.setClassName("com.android.settings", "com.android.settings.DevelopmentSettings");
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(i); return "ok";
            } catch (Exception ignored) { }
        }
        return "not available on this unit";
    }

    // ---------------------------------------------------------------- recorder: what changes when a door opens?
    synchronized void record(boolean on) {
        if (on == recording) return;
        recording = on;
        if (!on) {
            if (observer != null) { try { ctx.getContentResolver().unregisterContentObserver(observer); } catch (Exception ignored) { } observer = null; }
            if (soundCb != null && Build.VERSION.SDK_INT >= 26) {
                try { ((android.media.AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE)).unregisterAudioPlaybackCallback((android.media.AudioManager.AudioPlaybackCallback) soundCb); } catch (Exception ignored) { }
                soundCb = null;
            }
            return;
        }
        lastProps = props(); lastSettings = settings();
        observer = new ContentObserver(ui) {
            @Override public void onChange(boolean self, Uri uri) { new Thread(Diag.this::diffSettings).start(); }
        };
        try {
            ctx.getContentResolver().registerContentObserver(Settings.System.CONTENT_URI, true, observer);
            ctx.getContentResolver().registerContentObserver(Settings.Global.CONTENT_URI, true, observer);
            ctx.getContentResolver().registerContentObserver(Settings.Secure.CONTENT_URI, true, observer);
        } catch (Exception ignored) { }
        if (Build.VERSION.SDK_INT >= 26) try {                 // every sound that starts / stops (door chime, radar beep …)
            android.media.AudioManager am = (android.media.AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            soundCb = new android.media.AudioManager.AudioPlaybackCallback() {
                java.util.Set<String> before = new java.util.HashSet<>();
                @Override public void onPlaybackConfigChanged(java.util.List<android.media.AudioPlaybackConfiguration> list) {
                    java.util.Set<String> now = new java.util.HashSet<>();
                    for (android.media.AudioPlaybackConfiguration c : list) now.add(soundText(c));
                    for (String x : now) if (!before.contains(x)) send("sound", "started", null, x);
                    for (String x : before) if (!now.contains(x)) send("sound", "stopped", x, null);
                    before = now;
                }
            };
            am.registerAudioPlaybackCallback((android.media.AudioManager.AudioPlaybackCallback) soundCb, ui);
        } catch (Exception ignored) { }
        new Thread(() -> {                                   // properties have no change events: check twice a second
            while (recording) {
                try { Thread.sleep(500); } catch (InterruptedException e) { return; }
                Map<String, String> now = props();
                emit("prop", lastProps, now); lastProps = now;
            }
        }).start();
    }

    private void diffSettings() {
        Map<String, String> now = settings();
        synchronized (this) { if (lastSettings != null) emit("setting", lastSettings, now); lastSettings = now; }
    }

    private void emit(String kind, Map<String, String> before, Map<String, String> now) {
        if (before == null) return;
        for (Map.Entry<String, String> e : now.entrySet()) {
            String old = before.get(e.getKey());
            if (old == null || !old.equals(e.getValue())) send(kind, e.getKey(), old, e.getValue());
        }
        for (String k : before.keySet()) if (!now.containsKey(k)) send(kind, k, before.get(k), null);
    }

    /** an event from Live help (e.g. a broadcast it listens to) */
    void event(String kind, String key, String to) { send(kind, key, null, to); }

    private void send(String kind, String key, String from, String to) {
        try {
            JSONObject j = new JSONObject();
            j.put("kind", kind); j.put("key", key); j.put("from", from == null ? JSONObject.NULL : from); j.put("to", to == null ? JSONObject.NULL : to);
            j.put("time", new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(new java.util.Date()));
            synchronized (this) { j.put("seq", ++seq); buffer.add(j); if (buffer.size() > 2000) buffer.remove(0); }
            out.js("window.diagEvent&&diagEvent(" + j + ")");
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- send the report (Telegram, Gmail, Drive …)
    void share(String text) { share(text, null); }

    /**
     * Sends the report as an attached .txt file (big reports cannot go as message text — Android silently drops them)
     * with a short summary in the message. With an address it opens Gmail ready to send. Returns what happened.
     */
    String share(String text, String to) {
        try {
            File dir = ctx.getExternalFilesDir("reports"); if (dir != null) dir.mkdirs();
            String stamp = new java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm", java.util.Locale.US).format(new java.util.Date());
            File f = new File(dir, "xanav-car-report_" + stamp + ".txt");
            try (FileWriter w = new FileWriter(f)) { w.write(text); }
            MainActivity.logStatic("report saved " + f + " (" + f.length() / 1024 + " KB)");
            Uri uri = ReportProvider.uriFor(f);
            int cut = text.indexOf("== Car app parts"); if (cut < 0 || cut > 12000) cut = Math.min(text.length(), 12000);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_SUBJECT, "XANav car report " + stamp.replace('_', ' '));
            i.putExtra(Intent.EXTRA_TEXT, text.substring(0, cut) + "\n\n(full report attached: " + f.getName() + ")");
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.setClipData(android.content.ClipData.newRawUri("report", uri));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            if (to != null && to.contains("@")) {
                i.putExtra(Intent.EXTRA_EMAIL, new String[]{ to.trim() });
                Intent g = new Intent(i).setPackage("com.google.android.gm");
                try { ctx.startActivity(g); return "ok: Gmail opened — tap Send"; } catch (Exception e) { MainActivity.logStatic("gmail: " + e); }
            }
            Intent c = Intent.createChooser(i, "Send car report");
            c.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ctx.startActivity(c);
            return "ok: choose an app to send it";
        } catch (Exception e) {
            MainActivity.logStatic("report send failed: " + e);
            return "failed: " + e.getClass().getSimpleName() + " " + e.getMessage();
        }
    }
}
