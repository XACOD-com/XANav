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

    interface Callback { void js(String code); }

    Diag(Context c, Callback out) { this.ctx = c; this.out = out; }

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

    // ---------------------------------------------------------------- open a hidden screen / developer options
    String open(String pkg, String cls) {
        try {
            Intent i = new Intent(); i.setComponent(new ComponentName(pkg, cls)); i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i); return "ok";
        } catch (Exception e) { return e.getClass().getSimpleName() + ": " + e.getMessage(); }
    }

    String openSettings(String which) {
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

    private void send(String kind, String key, String from, String to) {
        try {
            JSONObject j = new JSONObject();
            j.put("kind", kind); j.put("key", key); j.put("from", from == null ? JSONObject.NULL : from); j.put("to", to == null ? JSONObject.NULL : to);
            out.js("window.diagEvent&&diagEvent(" + j + ")");
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- send the report (Telegram, Gmail, Drive …)
    void share(String text) { share(text, null); }

    /** With an address: opens Gmail with the report written in (one tap on Send). Otherwise the normal share menu. */
    void share(String text, String to) {
        try {
            File f = new File(ctx.getExternalFilesDir(null), "xanav-car-report.txt");
            try (FileWriter w = new FileWriter(f)) { w.write(text); }
        } catch (Exception ignored) { }
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_SUBJECT, "XANav car report " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(new java.util.Date()));
        i.putExtra(Intent.EXTRA_TEXT, text.length() > 400_000 ? text.substring(0, 400_000) : text);
        if (to != null && to.contains("@")) {
            i.putExtra(Intent.EXTRA_EMAIL, new String[]{ to.trim() });
            Intent g = new Intent(i).setPackage("com.google.android.gm").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { ctx.startActivity(g); return; } catch (Exception ignored) { }        // no Gmail app: any mail app via the menu
        }
        Intent c = Intent.createChooser(i, "Send car report");
        c.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(c);
    }
}
