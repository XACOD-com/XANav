package com.xacod.xanav;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.content.pm.PackageInfo;
import android.webkit.ConsoleMessage;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * XANav: full-screen landscape navigation for the car head unit.
 * The UI is the bundled web app (assets/web), served from a private https origin so it works offline.
 * The head unit's GPS is read natively and pushed into the page; map tiles are cached on disk.
 */
public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final String START_URL = "https://" + HOST + "/web/index.html";
    private static final int REQ_LOCATION = 7, REQ_SCREEN = 8;

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_SCREEN) return;
        if (res != RESULT_OK || data == null) { log("live help: screen viewing not allowed"); return; }
        try {
            android.media.projection.MediaProjectionManager pm = (android.media.projection.MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            live.setProjection(pm.getMediaProjection(res, data));
        } catch (Exception e) { log("screen viewing: " + e); }
    }

    private WebView web;
    private LocationManager lm;
    private TileCache tiles;
    private Diag diag;
    private Voice voice;
    private Updater updater;
    private MapDownloader mapDl;
    private LiveLink live;
    private NativeMap nmap;                              // native map under the page (null: the page draws the map itself)
    private android.widget.FrameLayout root;
    private volatile float[] hitRects = new float[0];   // page UI areas (device px): touches there go to the page, others to the map
    private Boolean touchToMap;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean pageReady = false, appStarted = false;
    private final java.util.ArrayDeque<String> recentLog = new java.util.ArrayDeque<>();
    private MediaSessionManager msm;
    private MediaController current;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        self = this;
        Tls.init(this);                                     // trust Let's Encrypt on older units (search, routing, weather)
        tiles = new TileCache(this);
        updater = new Updater(this, this::js);
        mapDl = new MapDownloader(this, tiles, this::js);
        voice = new Voice(this);
        diag = new Diag(this, this::js);
        live = new LiveLink(this, diag, new LiveLink.Host() {
            @Override public String mediaInfo() { return MainActivity.this.mediaInfo(); }
            @Override public void js(String code) { MainActivity.this.js(code); }
        });
        live.setAsker((title, text) -> {                    // runs on Live help's thread: show the dialog on screen and wait
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1); final boolean[] ok = { false };
            ui.post(() -> new AlertDialog.Builder(this).setTitle(title).setMessage(text).setCancelable(false)
                    .setPositiveButton("Allow", (d, w) -> { ok[0] = true; done.countDown(); })
                    .setNegativeButton("Deny", (d, w) -> done.countDown()).show());
            try { done.await(120, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            return ok[0];
        });

        root = new android.widget.FrameLayout(this);
        web = new WebView(this);
        web.setBackgroundColor(Color.WHITE);              // same white as the launch screen: no flash
        if (NativeMap.allowed(this)) {
            try {
                nmap = new NativeMap(this, root, tiles, this::js);
                web.setBackgroundColor(Color.TRANSPARENT);    // the page's own white loader covers the map until it is ready
                web.addJavascriptInterface(nmap.new Api(), "XANavMap");
                log("native map on");
            } catch (Throwable e) { log("native map could not start: " + e); nmap = null; NativeMap.setOff(this, true); }
        }
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setTextZoom(100);                                // ignore the unit's font-size setting
        if (Build.VERSION.SDK_INT >= 23) s.setOffscreenPreRaster(true);
        WebView.setWebContentsDebuggingEnabled(true);      // chrome://inspect from a laptop if needed

        web.addJavascriptInterface(new Bridge(), "XANavAndroid");
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                cb.invoke(origin, true, false);
            }
            @Override public boolean onConsoleMessage(ConsoleMessage m) {
                log(m.messageLevel() + " " + m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                String host = req.getUrl().getHost();
                if (HOST.equals(host)) return asset(req.getUrl().getPath());
                if (TileCache.handles(host)) return tiles.get(req.getUrl().toString());
                if (TileCache.isApi(host) && "GET".equals(req.getMethod()) && !tiles.isDirect(host)) return tiles.api(req.getUrl().toString());
                return null;                                // search, routing, weather: straight to the internet
            }
            @Override public void onReceivedError(WebView v, android.webkit.WebResourceRequest r, android.webkit.WebResourceError e) {
                if (Build.VERSION.SDK_INT >= 23) log("load error " + r.getUrl() + " " + e.getDescription());
            }
            @Override public void onPageFinished(WebView view, String url) {
                log("page finished " + url);
                pageReady = true;
                pushNetStats();
                startGps();
                ui.postDelayed(MainActivity.this::startMedia, 4000);
            }
        });
        android.content.IntentFilter mf = new android.content.IntentFilter();
        for (String a : META_ACTIONS) mf.addAction(a);
        try { registerReceiver(metaReceiver, mf); } catch (Exception ignored) { }
        ui.postDelayed(musicWatch, 5000);
        root.addView(web, new android.widget.FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        hideSystemBars();
        web.loadUrl(START_URL);
        askLocationPermission();
        log("start: Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), " + webViewVersion() + ", " + Build.MANUFACTURER + " " + Build.MODEL);
        ui.postDelayed(this::watchdog, 30000);
    }

    // ---------------------------------------------------------------- start-up watchdog + log
    private String webViewVersion() {
        try {
            if (Build.VERSION.SDK_INT >= 26) { PackageInfo p = WebView.getCurrentWebViewPackage(); if (p != null) return "WebView " + p.packageName + " " + p.versionName; }
            return "WebView " + new WebView(this).getSettings().getUserAgentString().replaceAll(".*Chrome/([\\d.]+).*", "$1");
        } catch (Exception e) { return "WebView ?"; }
    }

    private void watchdog() {
        // the page shows its own 'Open anyway / Reload' panel; this dialog only for a page that never loaded at all
        if (appStarted || pageReady || isFinishing()) return;
        StringBuilder b = new StringBuilder();
        b.append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
         .append(webViewVersion()).append("\n").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n\n")
         .append(pageReady ? "Page loaded, map did not start.\n" : "Page did not load.\n");
        for (String l : recentLog) b.append("• ").append(l.length() > 160 ? l.substring(0, 160) : l).append("\n");
        new AlertDialog.Builder(this).setTitle("XANav is taking too long")
                .setMessage(b.toString() + "\nPlease send a photo of this screen.")
                .setPositiveButton("Reload", (d, w) -> web.reload())
                .setNegativeButton("Wait", null).show();
    }

    private static MainActivity self;
    static void logStatic(String line) { MainActivity a = self; if (a != null) a.log(line); }

    private synchronized void log(String line) {
        recentLog.addLast(line); while (recentLog.size() > 12) recentLog.removeFirst();
        try {
            File dir = getExternalFilesDir(null); if (dir == null) return;
            File f = new File(dir, "xanav-log.txt");
            if (f.length() > 300_000) f.delete();
            try (FileWriter w = new FileWriter(f, true)) { w.write(new java.util.Date() + "  " + line + "\n"); }
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- local web app
    private WebResourceResponse asset(String path) {
        if (path == null || path.equals("/")) path = "/web/index.html";
        try {
            InputStream in = getAssets().open(path.substring(1));
            WebResourceResponse r = new WebResourceResponse(mime(path), mime(path).startsWith("text") || path.endsWith(".js") ? "utf-8" : null, in);
            Map<String, String> h = new HashMap<>();
            h.put("Access-Control-Allow-Origin", "*");
            h.put("Cache-Control", "no-cache");
            r.setResponseHeaders(h);
            return r;
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null);
        }
    }

    static String mime(String p) {
        p = p.toLowerCase();
        if (p.endsWith(".html")) return "text/html";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "application/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".glb")) return "model/gltf-binary";
        if (p.endsWith(".pbf")) return "application/x-protobuf";
        if (p.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    // ---------------------------------------------------------------- full screen
    private void hideSystemBars() {
        web.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    // ---------------------------------------------------------------- GPS (head unit chip)
    private void askLocationPermission() {
        if (Build.VERSION.SDK_INT >= 23 && (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)) {   // + music library: song names
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_LOCATION);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        super.onRequestPermissionsResult(code, p, r);
        if (code == REQ_LOCATION) startGps();
    }

    private final LocationListener gpsListener = new LocationListener() {
        @Override public void onLocationChanged(Location l) { pushFix(l); }
        @Override public void onStatusChanged(String p, int s, Bundle b) {}
        @Override public void onProviderEnabled(String p) {}
        @Override public void onProviderDisabled(String p) { js("window.nativeGpsState&&nativeGpsState('off')"); }
    };
    private long lastGpsFix = 0;

    private void startGps() {
        if (!pageReady) return;
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            js("window.nativeGpsState&&nativeGpsState('denied')");
            return;
        }
        try {
            if (lm == null) lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            lm.removeUpdates(gpsListener);
            if (lm.getAllProviders().contains(LocationManager.GPS_PROVIDER))
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500, 0, gpsListener, Looper.getMainLooper());
            if (lm.getAllProviders().contains(LocationManager.NETWORK_PROVIDER))
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000, 0, networkListener, Looper.getMainLooper());
            Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last == null && lm.getAllProviders().contains(LocationManager.NETWORK_PROVIDER))
                last = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            if (last != null) pushFix(last);
        } catch (SecurityException ignored) { }
    }

    // network location only fills in until the GPS chip has a fix
    private final LocationListener networkListener = new LocationListener() {
        @Override public void onLocationChanged(Location l) { if (System.currentTimeMillis() - lastGpsFix > 10000) pushFix(l); }
        @Override public void onStatusChanged(String p, int s, Bundle b) {}
        @Override public void onProviderEnabled(String p) {}
        @Override public void onProviderDisabled(String p) {}
    };

    private void pushFix(Location l) {
        if (LocationManager.GPS_PROVIDER.equals(l.getProvider())) lastGpsFix = System.currentTimeMillis();
        js("window.nativeFix&&nativeFix(" + l.getLatitude() + "," + l.getLongitude() + "," + (l.hasAccuracy() ? l.getAccuracy() : 50)
                + "," + (l.hasSpeed() ? l.getSpeed() : -1) + "," + (l.hasBearing() ? l.getBearing() : -1)
                + "," + (l.hasAltitude() ? l.getAltitude() : -99999) + ")");
    }

    // ---------------------------------------------------------------- Now playing (BT Music, Spotify, ...)
    private boolean mediaAccessGranted() {
        String flat = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        return flat != null && flat.contains(getPackageName());
    }

    private static String firstText(String... v) { for (String x : v) if (x != null && !x.trim().isEmpty()) return x.trim(); return null; }

    private void startMedia() {
        if (Build.VERSION.SDK_INT < 21) return;
        if (!mediaAccessGranted()) { js("window.setNowPlaying&&setNowPlaying({})"); askMediaAccessOnce(); return; }
        // Android sometimes leaves an allowed listener asleep (after an update): wake it so player notifications reach us
        if (MediaListener.live == null) ui.postDelayed(() -> {
            if (MediaListener.live != null) return;
            try {                                                  // turning the listener off and on makes Android connect it again
                ComponentName c = new ComponentName(this, MediaListener.class); PackageManager pm = getPackageManager();
                pm.setComponentEnabledSetting(c, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
                pm.setComponentEnabledSetting(c, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
                if (Build.VERSION.SDK_INT >= 24) android.service.notification.NotificationListenerService.requestRebind(c);
                log("music listener: asked Android to connect it");
            } catch (Exception e) { log("music listener rebind: " + e); }
        }, 3000);
        try {
            msm = (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            ComponentName me = new ComponentName(this, MediaListener.class);
            msm.addOnActiveSessionsChangedListener(this::onSessions, me, ui);
            onSessions(msm.getActiveSessions(me));
        } catch (SecurityException e) { js("window.setNowPlaying&&setNowPlaying({})"); }
    }

    private void askMediaAccessOnce() {
        SharedPreferences sp = getSharedPreferences("xanav", MODE_PRIVATE);
        if (sp.getBoolean("askedMedia", false)) return;
        sp.edit().putBoolean("askedMedia", true).apply();
        new AlertDialog.Builder(this)
                .setTitle("Show the music you play?")
                .setMessage("XANav can show the song playing in BT Music, Spotify or any player, with its cover and controls. Turn on \"XANav\" on the next screen.")
                .setPositiveButton("Open settings", (d, w) -> openMediaSettings())
                .setNegativeButton("Not now", null)
                .show();
    }

    void openMediaSettings() {
        try { startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")); }
        catch (Exception e) { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
    }

    private final MediaController.Callback mediaCb = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata m) { pushMedia(); }
        @Override public void onPlaybackStateChanged(PlaybackState s) { pushMedia(); }
        @Override public void onSessionDestroyed() { current = null; btOk = false; btSession = null; pushMedia(); }
    };

    private void onSessions(List<MediaController> list) {
        MediaController pick = null;
        if (list != null) {
            for (MediaController c : list) {          // prefer the one that is playing
                PlaybackState st = c.getPlaybackState();
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) { pick = c; break; }
            }
            if (pick == null && !list.isEmpty()) pick = list.get(0);
        }
        if (current != null) current.unregisterCallback(mediaCb);
        current = pick;
        if (current != null) current.registerCallback(mediaCb, ui);
        pushMedia();
    }

    private String lastArtKey = null, lastArtData = null;

    // ---- music players that do not use the standard media session: their "song changed" broadcast or their notification
    private String fbTitle, fbArtist, fbSource, fbVia; private boolean fbPlaying; private long fbAt;
    // Bluetooth music on head units (A2DP sink): the phone's song arrives as an AVRCP "track event"
    static final String AVRCP_TRACK = "android.bluetooth.avrcp-controller.profile.action.TRACK_EVENT";
    static final String AVRCP_STATE = "android.bluetooth.avrcp-controller.profile.action.PLAYER_SETTING";
    static final String[] META_ACTIONS = { "com.android.music.metachanged", "com.android.music.playstatechanged", "com.spotify.music.metadatachanged",
            "com.spotify.music.playbackstatechanged", "com.sec.android.app.music.metachanged", "com.miui.player.metachanged", "com.htc.music.metachanged",
            "com.andrew.apollo.metachanged", "com.maxmpz.audioplayer.TRACK_CHANGED", "com.android.bluetooth.a2dpsink.metachanged",
            "com.syu.music.metachanged", "com.syu.bt.metachanged", "com.microntek.music.metachanged", "com.ts.music.metachanged",
            AVRCP_TRACK, AVRCP_STATE };

    private final android.content.BroadcastReceiver metaReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (AVRCP_TRACK.equals(i.getAction())) { onAvrcp(i); return; }
            String t = str(i, "track", "title", "TRACK", "name");
            if (t == null) { if (i.hasExtra("playing")) { fbPlaying = i.getBooleanExtra("playing", fbPlaying); pushMedia(); } return; }
            fbTitle = t; fbArtist = str(i, "artist", "ARTIST"); fbPlaying = i.getBooleanExtra("playing", true);
            fbSource = sourceName(str(i, "package", "pkg"), i.getAction()); fbVia = "broadcast " + i.getAction(); fbAt = System.currentTimeMillis();
            log("music broadcast " + i.getAction() + ": " + t);
            pushMedia();
        }
    };
    private void onAvrcp(Intent i) {
        try {
            Object md = i.getParcelableExtra("android.bluetooth.avrcp-controller.profile.extra.METADATA");
            Object pb = i.getParcelableExtra("android.bluetooth.avrcp-controller.profile.extra.PLAYBACK");
            if (pb instanceof android.media.session.PlaybackState)
                fbPlaying = ((android.media.session.PlaybackState) pb).getState() == android.media.session.PlaybackState.STATE_PLAYING;
            if (md instanceof android.media.MediaMetadata) {
                android.media.MediaMetadata m = (android.media.MediaMetadata) md;
                String t = m.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
                if (t != null && !t.isEmpty()) {
                    fbTitle = t; fbArtist = m.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
                    fbSource = "Bluetooth"; fbVia = "bluetooth avrcp"; fbAt = System.currentTimeMillis();
                    log("music from Bluetooth: " + t);
                }
            }
            pushMedia();
        } catch (Exception e) { log("avrcp: " + e); }
    }

    // the head unit's Bluetooth music service (A2DP sink) has its own media session: connect to it directly
    private android.media.browse.MediaBrowser btBrowser; private MediaController btSession; private boolean btOk;
    // every 3 s: is the unit playing Bluetooth music, and are both ways to its song connected? (the phone often connects after XANav opens)
    private CarBus musicBus; private boolean busOk, btPlaying; private int watchN, quietN; private String lastRaw = "";
    private final Runnable musicWatch = new Runnable() {
        @Override public void run() {
            try {
                if (!busOk && watchN % 10 == 0) {
                    if (musicBus == null) musicBus = new CarBus(MainActivity.this, CarBus.MUSIC);
                    busOk = musicBus.listen((topic, b) -> ui.post(() -> onUnitSong(topic, b)));
                    if (busOk) for (String t : CarBus.MUSIC) { Bundle b = musicBus.get(t); if (b != null) onUnitSong(t, b); }
                } else if (busOk && !musicBus.available()) busOk = false;
                boolean on = "true".equals(prop("sys.btmusic"));
                if (!btOk && (on || watchN % 10 == 0)) connectBluetoothMusic();
                if (on != btPlaying) {
                    btPlaying = on; log("bluetooth music " + (on ? "on" : "off"));
                    if (on && !"Bluetooth".equals(fbSource)) { fbTitle = null; fbArtist = null; }
                    if (on) { fbSource = "Bluetooth"; fbAt = System.currentTimeMillis(); if (busOk) for (String t : CarBus.MUSIC) { Bundle b = musicBus.get(t); if (b != null) onUnitSong(t, b); } }
                    if ("Bluetooth".equals(fbSource)) fbPlaying = on;
                    pushMedia();
                }
            } catch (Throwable e) { log("music watch: " + e); }
            // a song of the unit's own player (USB, not Bluetooth): silent for 6 s = stopped
            boolean sound = ((android.media.AudioManager) getSystemService(AUDIO_SERVICE)).isMusicActive(); quietN = sound ? 0 : quietN + 1;
            if (!btPlaying && "car service".equals(fbVia) && fbPlaying != (quietN < 2)) { fbPlaying = quietN < 2; pushMedia(); }
            watchN++; if (!isFinishing()) ui.postDelayed(this, 3000);
        }
    };
    private static String prop(String k) {
        try { return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, k); } catch (Throwable e) { return ""; }
    }
    /** the unit's own player told the car service about its song */
    void onUnitSong(String topic, Bundle b) {
        String[] s = CarBus.song(b); String raw = topic + " " + CarBus.toJson(b);
        if (raw.length() > 400) raw = raw.substring(0, 400);
        String shape = raw.replaceAll("[0-9]+", "#"); if (!shape.equals(lastRaw)) { lastRaw = shape; log("unit player: " + raw); }   // progress ticks are not logged
        if (s[0] == null || (s[0].equals(fbTitle) && java.util.Objects.equals(s[1], fbArtist))) return;
        fbTitle = s[0]; fbArtist = s[1]; fbSource = "true".equals(prop("sys.btmusic")) ? "Bluetooth" : "Music"; fbVia = "car service"; fbPlaying = true; fbAt = System.currentTimeMillis();
        pushMedia();
    }
    void connectBluetoothMusic() {
        if (btOk) return;
        try {
            if (btBrowser != null) { try { btBrowser.disconnect(); } catch (Exception ignored) { } }
            btBrowser = new android.media.browse.MediaBrowser(this,
                    new android.content.ComponentName("com.android.bluetooth", "com.android.bluetooth.a2dpsink.mbs.A2dpMediaBrowserService"),
                    new android.media.browse.MediaBrowser.ConnectionCallback() {
                        @Override public void onConnected() {
                            try {
                                MediaController c = new MediaController(MainActivity.this, btBrowser.getSessionToken());
                                log("bluetooth music session connected");
                                btSession = c; btOk = true; c.registerCallback(mediaCb, ui); pushMedia();
                            } catch (Exception e) { log("bt music: " + e); }
                        }
                        @Override public void onConnectionFailed() { if (watchN < 2) log("bluetooth music service: not available"); }
                        @Override public void onConnectionSuspended() { btOk = false; btSession = null; }
                    }, null);
            btBrowser.connect();
        } catch (Exception e) { log("bt music: " + e); btBrowser = null; }
    }

    private static String str(Intent i, String... keys) {
        for (String k : keys) { Object v = i.getExtras() == null ? null : i.getExtras().get(k); if (v != null && !String.valueOf(v).isEmpty()) return String.valueOf(v); }
        return null;
    }
    private String sourceName(String pkg, String action) {
        try { if (pkg != null) return getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg, 0)).toString(); } catch (Exception ignored) { }
        if (action != null && action.contains("spotify")) return "Spotify";
        if (action != null && (action.contains("bt") || action.contains("bluetooth") || action.contains("a2dp"))) return "Bluetooth";
        return "Music";
    }

    /** Called by MediaListener for every notification: music players show the song there even without a media session. */
    static void mediaNotification(android.service.notification.StatusBarNotification sbn, boolean removed) {
        MainActivity a = self; if (a == null) return;
        a.ui.post(() -> a.onMediaNotification(sbn, removed));
    }
    private void onMediaNotification(android.service.notification.StatusBarNotification sbn, boolean removed) {
        try {
            android.os.Bundle x = sbn.getNotification().extras;
            Object tok = x.get(android.app.Notification.EXTRA_MEDIA_SESSION);
            if (tok instanceof android.media.session.MediaSession.Token && !removed) {   // a real session we may have missed
                MediaController c = new MediaController(this, (android.media.session.MediaSession.Token) tok);
                if (current == null || !current.getPackageName().equals(c.getPackageName())) {
                    if (current != null) current.unregisterCallback(mediaCb);
                    current = c; current.registerCallback(mediaCb, ui); log("music session from notification: " + c.getPackageName());
                }
                pushMedia(); return;
            }
            String pkg = sbn.getPackageName();
            boolean music = android.app.Notification.CATEGORY_TRANSPORT.equals(sbn.getNotification().category)
                    || pkg.matches("(?i).*(music|player|audio|bt|bluetooth|a2dp|radio|spotify|podcast).*");
            if (!music) return;
            if (removed) { if (fbVia != null && fbVia.endsWith(pkg)) { fbTitle = null; pushMedia(); } return; }
            if (readPlayerNotification(sbn)) pushMedia();
        } catch (Exception e) { log("music notification: " + e); }
    }

    /** song title/artist from a player's notification (standard fields, or the texts of its own layout) */
    private boolean readPlayerNotification(android.service.notification.StatusBarNotification sbn) {
        try {
            android.os.Bundle x = sbn.getNotification().extras; String pkg = sbn.getPackageName();
            CharSequence t = x.getCharSequence(android.app.Notification.EXTRA_TITLE), s2 = x.getCharSequence(android.app.Notification.EXTRA_TEXT);
            if (t == null || t.length() == 0) {                    // older players draw their own notification layout: read its text
                java.util.List<String> texts = viewTexts(sbn);
                if (texts.isEmpty()) return false;
                t = texts.get(0); s2 = texts.size() > 1 ? texts.get(1) : null;
            }
            // "Multimedia is running · Tap for more information…" is Android's notice for a running app, not a song
            String tt = t.toString(), ss = s2 == null ? "" : s2.toString();
            if ("android".equals(pkg) || tt.endsWith(" is running") || ss.startsWith("Tap for more information") || ss.contains("is using battery")) return false;
            fbTitle = t.toString(); fbArtist = s2 == null ? null : s2.toString(); fbPlaying = true;
            String[] tag = songTags(fbTitle);                     // a file name / path: read the song's own title and artist
            if (tag != null) { fbTitle = tag[0]; if (tag[1] != null && !"<unknown>".equals(tag[1])) fbArtist = tag[1]; else if (fbArtist != null && songTags(fbArtist) != null) fbArtist = null; }
            fbSource = sourceName(pkg, null); fbVia = "notification " + pkg; fbAt = System.currentTimeMillis();
            return true;
        } catch (Exception e) { log("music notification: " + e); return false; }
    }

    /** "…/song.mp3" or "song.mp3" -> {title, artist} from the phone's music library (tags), else the name without extension */
    private String[] songTags(String text) {
        if (text == null || !text.matches("(?i).*\\.(mp3|m4a|aac|flac|wav|ogg|wma|amr|opus)$")) return null;
        String name = text.substring(text.lastIndexOf('/') + 1);
        try (android.database.Cursor c = getContentResolver().query(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                new String[]{ android.provider.MediaStore.Audio.Media.TITLE, android.provider.MediaStore.Audio.Media.ARTIST },
                android.provider.MediaStore.Audio.Media.DATA + " LIKE ?", new String[]{ "%/" + name }, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return new String[]{ c.getString(0), c.getString(1) };
        } catch (Exception e) { log("song tags: " + e); }
        return new String[]{ name.replaceAll("\\.[^.]+$", "").replace('_', ' '), null };
    }

    /** texts shown in a notification's own layout (RemoteViews), top to bottom */
    private java.util.List<String> viewTexts(android.service.notification.StatusBarNotification sbn) {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            android.widget.RemoteViews rv = sbn.getNotification().bigContentView != null ? sbn.getNotification().bigContentView : sbn.getNotification().contentView;
            if (rv == null) return out;
            android.widget.FrameLayout host = new android.widget.FrameLayout(this);
            android.view.View v = rv.apply(createPackageContext(sbn.getPackageName(), Context.CONTEXT_RESTRICTED), host);
            collectTexts(v, out);
        } catch (Throwable e) { log("music layout: " + e); }
        return out;
    }
    private static void collectTexts(android.view.View v, java.util.List<String> out) {
        if (v instanceof android.widget.TextView) {
            CharSequence c = ((android.widget.TextView) v).getText();
            if (c != null && c.toString().trim().length() > 0 && v.getVisibility() == android.view.View.VISIBLE) out.add(c.toString().trim());
        } else if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectTexts(g.getChildAt(i), out);
        }
    }

    private void pushFallback() {
        try {
            if (btPlaying && fbTitle == null) {                  // it plays, but this phone / player sends no song name (yet)
                js("window.setNowPlaying&&setNowPlaying({title:'Bluetooth music',source:'Bluetooth'});window.setMusicPlaying&&setMusicPlaying(true)"); return;
            }
            if (fbTitle == null || !btPlaying && System.currentTimeMillis() - fbAt > 30 * 60 * 1000) { js("window.setNowPlaying&&setNowPlaying({})"); return; }
            JSONObject o = new JSONObject();
            o.put("title", fbTitle); if (fbArtist != null) o.put("artist", fbArtist); o.put("source", fbSource == null ? "Music" : fbSource);
            boolean playingNow = fbPlaying;
            if (current != null && fbVia != null && fbVia.endsWith(current.getPackageName()) && current.getPlaybackState() != null)
                playingNow = current.getPlaybackState().getState() == PlaybackState.STATE_PLAYING;   // the player's real state wins
            js("window.setNowPlaying&&setNowPlaying(" + o + ");window.setMusicPlaying&&setMusicPlaying(" + playingNow + ")");
        } catch (Exception ignored) { }
    }

    /** For the car report: why music does / does not show. */
    String mediaInfo() {
        StringBuilder b = new StringBuilder();
        b.append("music access: ").append(mediaAccessGranted() ? "on" : "OFF").append('\n');
        try {
            if (msm != null) for (MediaController c : msm.getActiveSessions(new ComponentName(this, MediaListener.class))) {
                PlaybackState st = c.getPlaybackState(); MediaMetadata m = c.getMetadata();
                b.append("session ").append(c.getPackageName()).append(" state ").append(st == null ? "?" : st.getState())
                 .append(" title ").append(m == null ? "-" : m.getString(MediaMetadata.METADATA_KEY_TITLE)).append('\n');
            } else b.append("sessions: not started\n");
        } catch (Exception e) { b.append("sessions: ").append(e).append('\n'); }
        b.append("bluetooth music: ").append(btPlaying ? "playing" : "off").append(" · session ").append(btOk ? "yes" : "no").append(" · car service ").append(busOk ? "yes" : "no")
         .append(" · last: ").append(lastRaw).append('\n');
        b.append("showing: ").append(current != null ? "session " + current.getPackageName() : fbTitle != null ? fbVia + " · " + fbTitle : "nothing");
        return b.toString();
    }

    private static boolean plays(MediaController c) { return c != null && c.getPlaybackState() != null && c.getPlaybackState().getState() == PlaybackState.STATE_PLAYING; }
    private void pushMedia() {
        try {
            if (!plays(current)) {                               // an open but silent player must not hide the music that really plays
                if (btSession != null && btSession != current && (plays(btSession) || btPlaying) && btSession.getMetadata() != null
                        && firstText(btSession.getMetadata().getString(MediaMetadata.METADATA_KEY_TITLE)) != null) {
                    MediaMetadata bm = btSession.getMetadata();
                    fbTitle = firstText(bm.getString(MediaMetadata.METADATA_KEY_TITLE)); fbArtist = bm.getString(MediaMetadata.METADATA_KEY_ARTIST);
                    fbSource = "Bluetooth"; fbVia = "bluetooth session"; fbPlaying = true; fbAt = System.currentTimeMillis();
                }
                if (btPlaying || (fbPlaying && fbTitle != null && fbVia != null && (fbVia.startsWith("blue") || fbVia.startsWith("car service")))) { pushFallback(); return; }
            }
            MediaMetadata m = current == null ? null : current.getMetadata();
            String title = m == null ? null : firstText(m.getString(MediaMetadata.METADATA_KEY_TITLE), m.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
                    m.getDescription() == null || m.getDescription().getTitle() == null ? null : m.getDescription().getTitle().toString());
            if (title == null && current != null && (fbTitle == null || fbVia == null || !fbVia.endsWith(current.getPackageName()))) {
                MediaListener l = MediaListener.live;                // read the player's notification now (it may predate us)
                if (l != null) try {
                    for (android.service.notification.StatusBarNotification n : l.getActiveNotifications())
                        if (n.getPackageName().equals(current.getPackageName())) { readPlayerNotification(n); break; }
                } catch (Exception ignored) { }
            }
            if (title == null && current != null) {
                // players that name the song only in their notification (many head-unit players): use that, from the same app
                if (fbTitle != null && fbVia != null && fbVia.endsWith(current.getPackageName())) { pushFallback(); return; }
                if (m == null && current.getPlaybackState() == null) { pushFallback(); return; }
                PlaybackState ps = current.getPlaybackState();
                boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
                if (!playing) { pushFallback(); return; }
                String app; try { app = getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(current.getPackageName(), 0)).toString(); } catch (Exception e) { app = "Music"; }
                JSONObject o = new JSONObject(); o.put("title", "Playing in " + app); o.put("source", app);
                js("window.setNowPlaying&&setNowPlaying(" + o + ");window.setMusicPlaying&&setMusicPlaying(true)");
                return;
            }
            if (m == null || title == null) { pushFallback(); return; }
            String artist = firstText(m.getString(MediaMetadata.METADATA_KEY_ARTIST), m.getDescription() == null || m.getDescription().getSubtitle() == null ? null : m.getDescription().getSubtitle().toString());
            if (artist == null) artist = m.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
            if (title == null || title.isEmpty()) { js("window.setNowPlaying&&setNowPlaying({})"); return; }
            String source;
            try {
                PackageManager pm = getPackageManager();
                source = pm.getApplicationLabel(pm.getApplicationInfo(current.getPackageName(), 0)).toString();
            } catch (Exception e) { source = "Bluetooth"; }
            Bitmap art = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (art == null) art = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
            String key = title + "|" + artist;
            if (art != null && !key.equals(lastArtKey)) {
                Bitmap small = Bitmap.createScaledBitmap(art, 320, Math.max(1, 320 * art.getHeight() / art.getWidth()), true);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                small.compress(Bitmap.CompressFormat.JPEG, 85, out);
                lastArtData = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
                lastArtKey = key;
            } else if (art == null) { lastArtData = null; lastArtKey = key; }
            JSONObject o = new JSONObject();
            o.put("title", title);
            if (artist != null) o.put("artist", artist);
            o.put("source", source);
            if (lastArtData != null) o.put("art", lastArtData);
            PlaybackState st = current.getPlaybackState();
            boolean playing = st != null && st.getState() == PlaybackState.STATE_PLAYING;
            js("window.setNowPlaying&&setNowPlaying(" + o + ");window.setMusicPlaying&&setMusicPlaying(" + playing + ")");
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- live download status for the loader / map chip
    private int sentStats = -1;
    private void pushNetStats() {
        if (isFinishing()) return;
        int v = tiles.version();
        if (v != sentStats) { sentStats = v; js("window.xNet&&xNet(" + tiles.statsJson() + ")"); }
        ui.postDelayed(this::pushNetStats, appStarted ? 2000 : 600);
    }

    // ---------------------------------------------------------------- page <-> Android
    private void js(String code) {
        ui.post(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    class Bridge {
        @JavascriptInterface public boolean isApp() { return true; }
        @JavascriptInterface public void started() { appStarted = true; log("app started"); ui.postDelayed(updater::check, 5000); ui.postDelayed(mapDl::check, 7000); }
        @JavascriptInterface public void installUpdate() { updater.install(); }
        @JavascriptInterface public void say(String clips) { voice.say(clips); }
        @JavascriptInterface public void sayStop() { voice.stop(); }
        @JavascriptInterface public String mapStatus() { return mapDl.status(); }
        @JavascriptInterface public void mapDownload() { mapDl.start(); }
        @JavascriptInterface public void mapCancel() { mapDl.cancel(); }
        @JavascriptInterface public String liveStart() {
            live.start();
            if (!live.hasScreen() && Build.VERSION.SDK_INT >= 21) ui.post(() -> {      // Android asks the driver to allow screen viewing
                try {
                    android.media.projection.MediaProjectionManager pm = (android.media.projection.MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                    startActivityForResult(pm.createScreenCaptureIntent(), REQ_SCREEN);
                } catch (Exception e) { log("screen viewing: " + e); }
            });
            return live.id();
        }
        @JavascriptInterface public void liveStop() { live.stop(); }
        @JavascriptInterface public boolean liveOn() { return live.isOn(); }
        @JavascriptInterface public String liveId() { return live.id(); }
        // ---- Car info screen
        @JavascriptInterface public String diagReport() { return diag.report(); }
        @JavascriptInterface public void diagRecord(boolean on) { diag.record(on); }
        @JavascriptInterface public String diagOpen(String pkg, String cls) { return diag.open(pkg, cls); }
        @JavascriptInterface public String diagSettings(String which) { return diag.openSettings(which); }
        @JavascriptInterface public String diagShare(String text) { return diag.share(text, null); }
        @JavascriptInterface public String diagMail(String text, String to) { return diag.share(text, to); }
        @JavascriptInterface public void logLine(String line) { log("page: " + line); }
        @JavascriptInterface public String diagMedia() { return mediaInfo(); }
        @JavascriptInterface public String diagVolumes() { return diag.volumes(); }
        @JavascriptInterface public String diagSetVolume(int stream, int vol) { return diag.setVolume(stream, vol); }
        @JavascriptInterface public String version() { try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "?"; } }
        @JavascriptInterface public void media(String action) {
            ui.post(() -> {
                MediaController c = plays(current) ? current : btSession != null && (btPlaying || current == null) ? btSession : btPlaying ? null : current;
                if (c == null) {                                    // Bluetooth without a session: the same keys as on the steering wheel
                    int k = "next".equals(action) ? 87 : "previous".equals(action) ? 88 : "play".equals(action) ? 126 : 127;
                    android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
                    am.dispatchMediaKeyEvent(new android.view.KeyEvent(0, k)); am.dispatchMediaKeyEvent(new android.view.KeyEvent(1, k)); return;
                }
                MediaController.TransportControls t = c.getTransportControls();
                switch (action) {
                    case "play": t.play(); break;
                    case "pause": t.pause(); break;
                    case "next": t.skipToNext(); break;
                    case "previous": t.skipToPrevious(); break;
                }
            });
        }
        @JavascriptInterface public void openMediaAccess() { ui.post(MainActivity.this::openMediaSettings); }
        /** page UI rectangles in CSS px [x,y,w,h,…]: touches there stay with the page */
        @JavascriptInterface public void hitRects(String json) {
            try {
                org.json.JSONArray a = new org.json.JSONArray(json); float d = getResources().getDisplayMetrics().density; float[] r = new float[a.length()];
                for (int i = 0; i < r.length; i++) r[i] = (float) a.getDouble(i) * d;
                hitRects = r;
            } catch (Exception ignored) { }
        }
        @JavascriptInterface public String mapEngine() { return nmap != null ? "native" : "web"; }
        @JavascriptInterface public void setMapEngine(String e) { NativeMap.setOff(MainActivity.this, !"native".equals(e)); ui.post(MainActivity.this::recreate); }
    }

    // touches: on the page's buttons and panels -> page; on the open map -> native map (whole gesture goes to one side)
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (nmap == null) return super.dispatchTouchEvent(ev);
        if (ev.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
            float x = ev.getX(), y = ev.getY(); float[] r = hitRects; boolean onUi = false;
            for (int i = 0; i + 3 < r.length; i += 4) if (x >= r[i] && x <= r[i] + r[i + 2] && y >= r[i + 1] && y <= r[i + 1] + r[i + 3]) { onUi = true; break; }
            touchToMap = !onUi;
        }
        boolean toMap = touchToMap != null && touchToMap;
        if (ev.getActionMasked() == android.view.MotionEvent.ACTION_UP || ev.getActionMasked() == android.view.MotionEvent.ACTION_CANCEL) touchToMap = null;
        return toMap ? nmap.view.dispatchTouchEvent(ev) : super.dispatchTouchEvent(ev);
    }

    // window made smaller / bigger (minimize, split screen) without rebuilding the app: the map and the car fit the new size
    @Override public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        if (root != null) root.post(() -> { for (int i = 0; i < root.getChildCount(); i++) root.getChildAt(i).requestLayout(); root.requestLayout(); });
    }
    @Override protected void onStart() { super.onStart(); if (nmap != null) nmap.onStart(); }
    @Override protected void onStop() { if (nmap != null) nmap.onStop(); super.onStop(); }
    @Override protected void onPause() { if (nmap != null) nmap.onPause(); super.onPause(); }
    @Override public void onLowMemory() { super.onLowMemory(); if (nmap != null) nmap.onLowMemory(); }

    @Override protected void onResume() {
        super.onResume();
        if (nmap != null) nmap.onResume();
        hideSystemBars();
        if (pageReady) { startGps(); if (msm == null && mediaAccessGranted()) startMedia(); }
        if (appStarted) updater.check();      // coming back to the app: look for a new version again
    }

    @Override protected void onDestroy() {
        ui.removeCallbacks(musicWatch); if (musicBus != null) musicBus.stop(); if (btBrowser != null) try { btBrowser.disconnect(); } catch (Exception ignored) { }
        if (live != null) live.stop();
        if (diag != null) diag.record(false);
        try { unregisterReceiver(metaReceiver); } catch (Exception ignored) { }
        if (lm != null) { lm.removeUpdates(gpsListener); lm.removeUpdates(networkListener); }
        if (current != null) current.unregisterCallback(mediaCb);
        if (web != null) web.destroy();
        if (nmap != null) nmap.onDestroy();
        super.onDestroy();
    }
}
