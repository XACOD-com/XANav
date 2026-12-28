package com.xacod.xanav;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PointF;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceResponse;
import android.widget.FrameLayout;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mapbox.geojson.Feature;
import com.mapbox.mapboxsdk.Mapbox;
import com.mapbox.mapboxsdk.camera.CameraPosition;
import com.mapbox.mapboxsdk.camera.CameraUpdateFactory;
import com.mapbox.mapboxsdk.geometry.LatLng;
import com.mapbox.mapboxsdk.maps.MapView;
import com.mapbox.mapboxsdk.maps.MapboxMap;
import com.mapbox.mapboxsdk.maps.MapboxMapOptions;
import com.mapbox.mapboxsdk.maps.Style;
import com.mapbox.mapboxsdk.module.http.HttpRequestUtil;
import com.mapbox.mapboxsdk.style.expressions.Expression;
import com.mapbox.mapboxsdk.style.layers.Layer;
import com.mapbox.mapboxsdk.style.layers.LayoutPropertyValue;
import com.mapbox.mapboxsdk.style.layers.PaintPropertyValue;
import com.mapbox.mapboxsdk.style.sources.GeoJsonSource;
import com.mapbox.mapboxsdk.style.sources.Source;
import com.mapbox.mapboxsdk.style.sources.VectorSource;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * The map drawn natively (MapLibre Native 10.x, OpenGL ES 2.0) under a transparent WebView.
 * The page keeps all logic and UI; it drives this map through window.XANavMap (see nativemap.js in index.html).
 * Every map file still goes through TileCache: offline Iran map, saved tiles, relay for blocked servers.
 *
 * Safety: if the native map ever crashes the app or never draws, the next start uses the web map again.
 */
class NativeMap {
    interface Js { void run(String code); }
    private static final String PREFS = "xanav-native";

    private final Context ctx;
    private final Js js;
    private final Handler ui = new Handler(Looper.getMainLooper());
    final MapView view;
    private MapboxMap map;
    private Style style;
    private final Map<String, Object[]> images = new HashMap<>();   // name -> {bitmap, pixelRatio}; re-added after each style
    private float density;
    private volatile String cam = "{}";
    private boolean firstFrame;

    /** false when the native map failed on this unit before (then the web map is used) */
    static boolean allowed(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        // a new version always tries the real map again (1.0.35 and older also turned it off for good when the car
        // was switched off, or the app was closed, in its first 20 s)
        String ver = "";
        try { ver = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; } catch (Exception ignored) { }
        if (!ver.equals(p.getString("triedVer", ""))) p.edit().putString("triedVer", ver).putBoolean("off", false).putBoolean("starting", false).putInt("fails", 0).commit();
        if (p.getBoolean("off", false)) return false;
        if (p.getBoolean("starting", false)) {          // the last start never got to drawing for long: crash, hang, or the car was switched off
            int fails = p.getInt("fails", 0) + 1;
            boolean off = fails >= 3;                   // only a map that fails 3 starts in a row is turned off
            p.edit().putInt("fails", fails).putBoolean("off", off).putBoolean("starting", false).apply();
            MainActivity.logStatic("native map did not finish starting last time (" + fails + "/3)" + (off ? " — using the web map" : ""));
            return !off;
        }
        return true;
    }
    static void setOff(Context c, boolean off) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("off", off).putBoolean("starting", false).apply();
    }

    NativeMap(Context c, FrameLayout parent, TileCache tiles, Js js) {
        this.ctx = c; this.js = js;
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("starting", true).commit();
        density = c.getResources().getDisplayMetrics().density;
        Mapbox.getInstance(c);
        HttpRequestUtil.setOkHttpClient(new OkHttpClient.Builder().addInterceptor(cacheInterceptor(tiles))
                .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build());
        MapboxMapOptions o = MapboxMapOptions.createFromAttributes(c, null)
                .textureMode(false).attributionEnabled(false).logoEnabled(false).compassEnabled(false)
                .rotateGesturesEnabled(true).tiltGesturesEnabled(false).maxZoomPreference(22);
        view = new MapView(c, o);
        parent.addView(view, 0, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        try { gl = new CarGL(c); parent.addView(gl, 1, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)); }
        catch (Throwable e) { gl = null; MainActivity.logStatic("3D car view: " + e); }
        carImg = new android.widget.ImageView(c);
        carImg.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        int cs = Math.round(CAR_DP * density);
        parent.addView(carImg, gl != null ? 2 : 1, new FrameLayout.LayoutParams(cs, cs));
        carImg.setVisibility(android.view.View.INVISIBLE);
        view.onCreate(null);
        view.getMapAsync(m -> {
            map = m;
            try { m.setPrefetchZoomDelta(0); } catch (Throwable e) { try { m.setPrefetchesTiles(false); } catch (Throwable ignored) { } }   // only the tiles on screen
            m.getUiSettings().setAttributionEnabled(false); m.getUiSettings().setLogoEnabled(false); m.getUiSettings().setCompassEnabled(false);
            m.addOnMapClickListener(p -> { emit("click", "{\"lngLat\":{\"lng\":" + p.getLongitude() + ",\"lat\":" + p.getLatitude() + "}}"); return true; });
            m.addOnMoveListener(new MapboxMap.OnMoveListener() {
                @Override public void onMoveBegin(com.mapbox.android.gestures.MoveGestureDetector d) { emit("dragstart", "{}"); }
                @Override public void onMove(com.mapbox.android.gestures.MoveGestureDetector d) { }
                @Override public void onMoveEnd(com.mapbox.android.gestures.MoveGestureDetector d) { emit("dragend", "{}"); }
            });
            m.addOnCameraIdleListener(this::saveCam);
            m.addOnCameraMoveListener(this::saveCam);
            view.addOnWillStartRenderingFrameListener(() -> drawing = sent);
            view.addOnDidFinishRenderingFrameListener(fully -> {
                shown = drawing; shownAt = android.os.SystemClock.uptimeMillis();
                if (firstFrame) return;
                firstFrame = true;
                MainActivity.logStatic("native map drawing");
                // trusted only after 20 s of drawing: a crash before that makes the next start use the web map
                ui.postDelayed(() -> ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("starting", false).putInt("fails", 0).apply(), 20000);
            });
            view.addOnDidFinishLoadingMapListener(() -> emit("load", "{}"));
            view.addOnSourceChangedListener(id -> emit("data", "{\"dataType\":\"source\",\"tile\":true,\"sourceId\":" + JSONObject.quote(id) + "}"));
            view.addOnDidFailLoadingMapListener(msg -> MainActivity.logStatic("native map: " + msg));
            emit("ready", "{}");
        });
    }

    private void saveCam() {
        if (map == null) return;
        CameraPosition p = map.getCameraPosition();
        cam = "{\"lng\":" + p.target.getLongitude() + ",\"lat\":" + p.target.getLatitude() + ",\"zoom\":" + p.zoom
                + ",\"bearing\":" + p.bearing + ",\"pitch\":" + p.tilt + "}";
    }

    private void emit(String type, String json) { js.run("window.__nmEmit&&__nmEmit(" + JSONObject.quote(type) + "," + json + ")"); }

    // MapLibre GL JS and MapLibre Native both count zoom with 512-px tiles; CSS pixels = Android dp, so the numbers match.
    // (one place to adjust if a unit ever shows a different scale)
    private static double toNativeZoom(double z) { return z; }

    // ---------------------------------------------------------------- map files through TileCache
    private static Interceptor cacheInterceptor(TileCache tiles) {
        return chain -> {
            okhttp3.Request req = chain.request();
            String url = req.url().toString(), host = req.url().host();
            if (!TileCache.handles(host)) return chain.proceed(req);
            WebResourceResponse r = tiles.get(url);
            byte[] body = new byte[0];
            try (InputStream in = r.getData()) { if (in != null) body = readAll(in); } catch (Exception ignored) { }
            int code = r.getStatusCode() == 0 ? 200 : r.getStatusCode();
            if (code == 200 && body.length == 0) code = 204;
            String mime = r.getMimeType() == null ? "application/octet-stream" : r.getMimeType();
            Response.Builder b = new Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message(code == 200 ? "OK" : "No data")
                    .body(ResponseBody.create(body, MediaType.parse(mime)));
            if (r.getResponseHeaders() != null) for (Map.Entry<String, String> h : r.getResponseHeaders().entrySet()) {
                if (h.getKey() != null && h.getValue() != null && !h.getKey().equalsIgnoreCase("content-length")) b.header(h.getKey(), h.getValue());
            }
            if (body.length > 1 && (body[0] & 0xff) == 0x1f && (body[1] & 0xff) == 0x8b) b.header("Content-Encoding", "gzip");
            return b.build();
        };
    }
    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[16384]; int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        return o.toByteArray();
    }

    // ---------------------------------------------------------------- run on the map's thread (sync for answers)
    private void post(Runnable r) { ui.post(() -> { if (map == null) { ui.postDelayed(() -> post(r), 100); return; } try { r.run(); } catch (Throwable e) { MainActivity.logStatic("native map: " + e); } }); }
    private <T> T call(Callable<T> c, T fallback) {
        if (Looper.myLooper() == Looper.getMainLooper()) { try { return c.call(); } catch (Exception e) { return fallback; } }
        FutureTask<T> t = new FutureTask<>(() -> map == null ? fallback : c.call());
        ui.post(t);
        try { return t.get(400, TimeUnit.MILLISECONDS); } catch (Exception e) { return fallback; }
    }

    // ---------------------------------------------------------------- page API (window.XANavMap)
    class Api {
        @JavascriptInterface public boolean available() { return true; }

        @JavascriptInterface public void setStyle(String json) {
            post(() -> map.setStyle(new Style.Builder().fromJson(json), s -> {
                style = s;
                for (Map.Entry<String, Object[]> e : images.entrySet()) s.addImage(e.getKey(), (Bitmap) e.getValue()[0]);
                startFrames();
                emit("nstyle", "{}");
            }));
        }

        /** the car's position, aimed ~1 s ahead (already on the road): car + camera glide to it, drawn every frame */
        @JavascriptInterface public void location(double lng, double lat, float bearing, float speed) {
            post(() -> {
                long now = android.os.SystemClock.uptimeMillis();
                double[] cur = current(now);
                from = cur; to = new double[]{ lng, lat, bearing }; t0 = now;
                dur = hasPos ? Math.max(300, Math.min(1500, now - lastLoc)) : 0;   // glide over the time between updates
                lastLoc = now; hasPos = true;
                if (gl == null || gl.failed) carImg.setVisibility(android.view.View.VISIBLE);   // the flat picture only where the 3D car cannot run
            });
        }

        /** follow the car or let the driver move the map; zoom/tilt glide to their new values */
        @JavascriptInterface public void track(boolean on, double zoom, double tilt) {
            post(() -> { trackOn = on; zT = zoom; tiltT = Math.min(60, tilt); });
        }

        /** the car seen from n angles (one strip, frames side by side); null: single picture again */
        @JavascriptInterface public void routeLine(String json) {
            double[] x = null, y = null, d = null; double back = 14, ahead = 28;
            if (json != null && !json.isEmpty()) try {
                JSONObject o = new JSONObject(json); JSONArray c = o.getJSONArray("c"), dd = o.getJSONArray("d");
                int n = c.length(); x = new double[n]; y = new double[n]; d = new double[n];
                for (int i = 0; i < n; i++) { JSONArray q = c.getJSONArray(i); x[i] = q.getDouble(0); y[i] = q.getDouble(1); d[i] = dd.getDouble(i); }
                back = o.optDouble("a", 14); ahead = o.optDouble("b", 28);
            } catch (Exception e) { MainActivity.logStatic("route line: " + e); x = null; }
            final double[] fx = x, fy = y, fd = d; final double fb = back, fa = ahead;
            ui.post(() -> { rX = fx; rY = fy; rD = fd; rBack = fb; rAhead = fa; rIdx = 0; lastLine = ""; offRoute = false; });
        }

        @JavascriptInterface public void offRoute(boolean off) { forceOff = off; }

        /** colour of the way ahead (0xRRGGBB): blue, or the traffic's orange / red */
        @JavascriptInterface public void carLights(boolean on) { if (gl != null) gl.lights(on); }
        @JavascriptInterface public void routeColor(int rgb) { if (gl != null) gl.ribbonColor(rgb); }

        @JavascriptInterface public void carFrames(String pngBase64, int n) {
            Bitmap[] fr = null;
            if (pngBase64 != null && n > 0) try {
                byte[] d = Base64.decode(pngBase64, Base64.DEFAULT);
                Bitmap strip = BitmapFactory.decodeByteArray(d, 0, d.length);
                if (strip != null) {
                    int w = strip.getWidth() / n, h = strip.getHeight(); fr = new Bitmap[n];
                    for (int i = 0; i < n; i++) fr[i] = Bitmap.createBitmap(strip, i * w, 0, w, h);
                }
            } catch (Throwable e) { MainActivity.logStatic("car frames: " + e); }
            final Bitmap[] f = fr;
            ui.post(() -> { frames = f; frameIdx = -1; });
        }

        @JavascriptInterface public void setData(String source, String geojson) {
            post(() -> { if (style == null) return; Source s = style.getSource(source); if (s instanceof GeoJsonSource) ((GeoJsonSource) s).setGeoJson(geojson); });
        }

        @JavascriptInterface public void setProp(String layer, String kind, String name, String value) {
            post(() -> {
                if (style == null) return; Layer l = style.getLayer(layer); if (l == null) return;
                Object v = convert(name, JsonParser.parseString(value));
                l.setProperties("layout".equals(kind) ? new LayoutPropertyValue<>(name, v) : new PaintPropertyValue<>(name, v));
            });
        }

        @JavascriptInterface public void addImage(String name, String pngBase64, float pixelRatio) {
            byte[] d = Base64.decode(pngBase64, Base64.DEFAULT);
            Bitmap b = BitmapFactory.decodeByteArray(d, 0, d.length);
            if (b == null) return;
            if (pixelRatio != density) b = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * density / pixelRatio)), Math.max(1, Math.round(b.getHeight() * density / pixelRatio)), true);
            Bitmap bb = b;
            images.put(name, new Object[]{ bb, pixelRatio });
            if ("xa-car".equals(name)) { ui.post(() -> { if (frames == null) carImg.setImageBitmap(bb); }); return; }
            post(() -> { if (style != null) style.addImage(name, bb); });
        }

        /** camera every frame from the page's follow logic (zoom in MapLibre GL JS numbers) */
        @JavascriptInterface public void jumpTo(double lng, double lat, double zoom, double bearing, double pitch) {
            post(() -> map.moveCamera(CameraUpdateFactory.newCameraPosition(new CameraPosition.Builder()
                    .target(new LatLng(lat, lng)).zoom(toNativeZoom(zoom)).bearing(bearing).tilt(Math.min(60, pitch)).build())));
        }

        /** follow the car: glide linearly to this camera over ms (called ~10× a second; the map animates every frame itself) */
        @JavascriptInterface public void follow(double lng, double lat, double zoom, double bearing, double pitch, int ms) {
            post(() -> map.easeCamera(CameraUpdateFactory.newCameraPosition(new CameraPosition.Builder()
                    .target(new LatLng(lat, lng)).zoom(toNativeZoom(zoom)).bearing(bearing).tilt(Math.min(60, pitch)).build()), ms, false));
        }

        @JavascriptInterface public void setPadding(int l, int t, int r, int b) {
            post(() -> { pad = new int[]{ (int) (l * density), (int) (t * density), (int) (r * density), (int) (b * density) };
                map.setPadding(pad[0], pad[1], pad[2], pad[3]); if (lc != null && lc.isLocationComponentActivated() && trackOn) applyTracking(); });
        }

        @JavascriptInterface public String camera() { return cam; }

        /** [[lng,lat],…] -> [[x,y],…] in CSS pixels */
        @JavascriptInterface public String project(String points) {
            return call(() -> {
                JSONArray in = new JSONArray(points), out = new JSONArray();
                for (int i = 0; i < in.length(); i++) {
                    JSONArray p = in.getJSONArray(i);
                    PointF s = map.getProjection().toScreenLocation(new LatLng(p.getDouble(1), p.getDouble(0)));
                    out.put(new JSONArray().put(s.x / density).put(s.y / density));
                }
                return out.toString();
            }, "[]");
        }

        @JavascriptInterface public String unproject(double x, double y) {
            return call(() -> { LatLng l = map.getProjection().fromScreenLocation(new PointF((float) (x * density), (float) (y * density))); return "[" + l.getLongitude() + "," + l.getLatitude() + "]"; }, "null");
        }

        /** features drawn in a screen box (CSS px): [{sourceLayer, properties}] */
        @JavascriptInterface public String queryRendered(double x1, double y1, double x2, double y2) {
            return call(() -> {
                List<Feature> fs = map.queryRenderedFeatures(new RectF((float) (x1 * density), (float) (y1 * density), (float) (x2 * density), (float) (y2 * density)));
                JSONArray a = new JSONArray();
                for (Feature f : fs) {
                    JSONObject o = new JSONObject();
                    o.put("properties", f.properties() == null ? new JSONObject() : new JSONObject(f.properties().toString()));
                    if (f.properties() != null && f.properties().has("class")) o.put("sourceLayer", "transportation");
                    a.put(o);
                }
                return a.toString();
            }, "[]");
        }

        /** road features of a vector source inside a lng/lat box, as GeoJSON features */
        @JavascriptInterface public String querySource(String source, String sourceLayer, double w, double s, double e, double n) {
            return call(() -> {
                if (style == null) return "[]";
                Source src = style.getSource(source); if (!(src instanceof VectorSource)) return "[]";
                List<Feature> fs = ((VectorSource) src).querySourceFeatures(new String[]{ sourceLayer }, null);
                StringBuilder b = new StringBuilder("["); int count = 0;
                for (Feature f : fs) {
                    if (f.bbox() != null) { if (f.bbox().east() < w || f.bbox().west() > e || f.bbox().north() < s || f.bbox().south() > n) continue; }
                    String g = f.toJson();
                    if (!g.contains("LineString")) continue;
                    if (!near(f, w, s, e, n)) continue;
                    if (count++ > 0) b.append(','); b.append(g);
                    if (count > 1500) break;
                }
                return b.append(']').toString();
            }, "[]");
        }
    }

    private static boolean near(Feature f, double w, double s, double e, double n) {
        try {
            com.mapbox.geojson.Geometry g = f.geometry();
            List<com.mapbox.geojson.Point> pts = null;
            if (g instanceof com.mapbox.geojson.LineString) pts = ((com.mapbox.geojson.LineString) g).coordinates();
            else if (g instanceof com.mapbox.geojson.MultiLineString) { pts = new java.util.ArrayList<>(); for (List<com.mapbox.geojson.Point> l : ((com.mapbox.geojson.MultiLineString) g).coordinates()) pts.addAll(l); }
            if (pts == null) return false;
            for (com.mapbox.geojson.Point p : pts) if (p.longitude() >= w && p.longitude() <= e && p.latitude() >= s && p.latitude() <= n) return true;
            return false;
        } catch (Exception x) { return true; }
    }

    /** style JSON value -> what MapLibre's Java layer API takes */
    private static Object convert(String name, JsonElement v) {
        if (v == null || v.isJsonNull()) return null;
        if (v.isJsonPrimitive()) {
            if (v.getAsJsonPrimitive().isNumber()) return v.getAsFloat();
            if (v.getAsJsonPrimitive().isBoolean()) return v.getAsBoolean();
            return v.getAsString();
        }
        if (v.isJsonArray()) {
            JsonArray a = v.getAsJsonArray();
            if (a.size() > 0 && a.get(0).isJsonPrimitive() && a.get(0).getAsJsonPrimitive().isString() && !"text-font".equals(name))
                return Expression.Converter.convert(a);
            if (a.size() > 0 && a.get(0).isJsonPrimitive() && a.get(0).getAsJsonPrimitive().isString()) {
                String[] r = new String[a.size()]; for (int i = 0; i < r.length; i++) r[i] = a.get(i).getAsString(); return r;
            }
            Float[] r = new Float[a.size()]; for (int i = 0; i < r.length; i++) r[i] = a.get(i).getAsFloat(); return r;
        }
        return null;
    }

    // ---------------------------------------------------------------- the car, drawn and moved by the native map itself
    private com.mapbox.mapboxsdk.location.LocationComponent lc;
    private boolean trackOn = true; private double trackZoom = 19, trackTilt = 55;
    private int[] pad = { 0, 0, 0, 0 };
    @android.annotation.SuppressLint("MissingPermission")
    private void activateCar(Style s) {
        try {
            if (!images.containsKey("xa-car")) s.addImage("xa-car", fallbackCar());
            com.mapbox.mapboxsdk.location.LocationComponentOptions o = com.mapbox.mapboxsdk.location.LocationComponentOptions.builder(ctx)
                    .gpsName("xa-car").foregroundName("xa-car").backgroundName("xa-car").bearingName("xa-car")
                    .foregroundStaleName("xa-car").backgroundStaleName("xa-car")
                    .accuracyAlpha(0f).elevation(0f).minZoomIconScale(1.5f).maxZoomIconScale(1.5f)
                    .trackingAnimationDurationMultiplier(1.0f).compassAnimationEnabled(false).pulseEnabled(false)
                    .trackingGesturesManagement(true).build();
            lc = map.getLocationComponent();
            lc.activateLocationComponent(com.mapbox.mapboxsdk.location.LocationComponentActivationOptions.builder(ctx, s)
                    .locationComponentOptions(o).useDefaultLocationEngine(false).build());
            lc.setLocationComponentEnabled(true);
            lc.setRenderMode(com.mapbox.mapboxsdk.location.modes.RenderMode.GPS);
            styleCar();
            applyTracking();
        } catch (Throwable e) { MainActivity.logStatic("native car: " + e); }
    }
    // ---------------------------------------------------------------- the car stays fixed on screen, the map glides under it (Waze/Google style)
    private static final int CAR_DP = 210;
    private android.widget.ImageView carImg;
    private double[] from, to; private long t0, dur, lastLoc; private boolean hasPos;
    private double zCur = Double.NaN, tiltCur = Double.NaN, zT = 19, tiltT = 55, camB = Double.NaN;
    private boolean framesOn;
    private double[] current(long now) {
        if (to == null) return null;
        if (from == null || dur <= 0) return to.clone();
        double k = Math.min(1, (now - t0) / (double) dur);
        double db = ((to[2] - from[2]) % 360 + 540) % 360 - 180;
        return new double[]{ from[0] + (to[0] - from[0]) * k, from[1] + (to[1] - from[1]) * k, (from[2] + db * k + 360) % 360 };
    }
    private void startFrames() {
        if (framesOn) return; framesOn = true;
        final android.view.Choreographer ch = android.view.Choreographer.getInstance();
        ch.postFrameCallback(new android.view.Choreographer.FrameCallback() {
            long last;
            @Override public void doFrame(long nanos) {
                if (destroyed) return;                                   // this map is gone (app rebuilt): stop, never draw twice
                try { frame(last == 0 ? 0.016 : (nanos - last) / 1e9); } catch (Throwable e) { MainActivity.logStatic("native frame: " + e); }
                last = nanos; ch.postFrameCallback(this);
            }
        });
    }
    private void frame(double dt) {
        if (map == null) return;
        double[] p = current(android.os.SystemClock.uptimeMillis()); if (p == null) return;
        if (rX != null && rX.length > 1) {                               // navigating: the car rides exactly on the route line,
            double along = snapAlong(p[0], p[1]);                         // facing along it (no sliding sideways like on skis)
            // took another way: the car drives on its real road (not pulled back onto the route) until it is on the route again
            boolean was = offRoute;
            offRoute = forceOff || snapOff > (offRoute ? 18 : 30);
            if (offRoute && !was) { carH = Double.NaN; reversing = false; hdRef = null; movH = Double.NaN; }   // leaving the route: face the real way of moving from now
            if (!offRoute) {
                double[] q = posAt(along); p = new double[]{ q[0], q[1], bearingAt(along) };
                carAlong = along; reversing = false; if (gl == null || !gl.ok) trimRouteAt(along);
            }
        }
        if ((rX == null || rX.length <= 1 || offRoute) && lastP != null) {                                       // free drive: face the way it actually moves
            // measured over 3 m of real movement, not frame by frame: a small sideways correction of the GPS is no turn
            if (hdRef == null) hdRef = new double[]{ p[0], p[1], android.os.SystemClock.uptimeMillis() };
            double kx = Math.cos(Math.toRadians(p[1])) * 111320, dx = (p[0] - hdRef[0]) * kx, dy = (p[1] - hdRef[1]) * 110540;
            if (dx * dx + dy * dy > 9) {
                double secs = Math.max(0.05, (android.os.SystemClock.uptimeMillis() - hdRef[2]) / 1000.0);
                movH = (Math.toDegrees(Math.atan2(dx, dy)) + 360) % 360;
                // slow and suddenly moving straight backwards: the car is reversing (a U-turn comes round bit by bit), keep facing forward
                double v = Math.sqrt(dx * dx + dy * dy) / secs, off = Double.isNaN(carH) ? 0 : Math.abs(((movH - carH) % 360 + 540) % 360 - 180);
                reversing = v < (reversing ? 8 : 6) && off > (reversing ? 90 : 140);
                if (reversing) movH = (movH + 180) % 360;
                hdRef = new double[]{ p[0], p[1], android.os.SystemClock.uptimeMillis() };
            }
            if (!Double.isNaN(movH)) p[2] = movH; else if (!Double.isNaN(carH)) p[2] = carH;
        } else { hdRef = null; movH = Double.NaN; }
        if (lastP != null && dt > 0) {                                  // wheels: roll with the distance moved, steer with the turn rate
            double kx = Math.cos(Math.toRadians(p[1])) * 111320, mx = (p[0] - lastP[0]) * kx, my = (p[1] - lastP[1]) * 110540;
            double moved = Math.sqrt(mx * mx + my * my), speed = moved / dt;
            wheelSpin -= (reversing ? -moved : moved) / 0.368; if (wheelSpin < -1e4) wheelSpin %= 2 * Math.PI;
            double yaw = Double.isNaN(carH) ? 0 : Math.toRadians((((p[2] - carH) % 360) + 540) % 360 - 180) / Math.max(dt, 1e-3);
            double want = speed > 0.8 ? Math.max(-0.55, Math.min(0.55, Math.atan(2.6 * yaw / speed))) : wheelSteer;
            wheelSteer += (want - wheelSteer) * Math.min(1, dt * 6);
            if (gl != null) gl.wheelsState((float) wheelSpin, (float) -wheelSteer);
        }
        lastP = new double[]{ p[0], p[1] };
        double dh = ((p[2] - (Double.isNaN(carH) ? p[2] : carH)) % 360 + 540) % 360 - 180;
        dh *= 1 - Math.exp(-dt * 7); double maxTurn = 160 * dt; dh = Math.max(-maxTurn, Math.min(maxTurn, dh));   // a real car cannot spin
        carH = Double.isNaN(carH) ? p[2] : (carH + dh + 360) % 360;   // turns like a car, not in steps
        p[2] = carH;
        boolean north = tiltT < 1;                                   // 2D: north up
        int w = view.getWidth(), h = view.getHeight();
        float cx = pad[0] + (w - pad[0] - pad[2]) / 2f, cy = pad[1] + (h - pad[1] - pad[3]) / 2f;
        float rot;
        if (trackOn) {
            double k = Math.min(1, dt * 3);
            zCur = Double.isNaN(zCur) ? zT : zCur + (zT - zCur) * k; tiltCur = Double.isNaN(tiltCur) ? tiltT : tiltCur + (tiltT - tiltCur) * k;
            // the view turns softly after the car (like a camera on a boom), the car itself leans into the turn first
            double want = north ? 0 : p[2], diff = ((want - camB) % 360 + 540) % 360 - 180;
            camB = Double.isNaN(camB) ? want : (camB + diff * (1 - Math.exp(-dt * 2.2)) + 360) % 360;
            if (Double.isNaN(camB)) camB = want;
            map.moveCamera(CameraUpdateFactory.newCameraPosition(new CameraPosition.Builder().target(new LatLng(p[1], p[0]))
                    .zoom(zCur).bearing(camB).tilt(tiltCur).build()));
            double rel = ((p[2] - camB) % 360 + 540) % 360 - 180;
            if (!north && frames != null) {                          // the picture of the car at this angle (real 3D look)
                double step = 360.0 / frames.length, a = ((rel % 360) + 360) % 360;
                int idx = (int) Math.round(a / step) % frames.length;
                if (idx != frameIdx) { frameIdx = idx; carImg.setImageBitmap(frames[idx]); }
                double res = ((a - idx * step) % 360 + 540) % 360 - 180;   // what is left between two pictures: a small smooth tilt
                rot = (float) (res * 0.55);
            } else rot = north ? (float) p[2] : (float) Math.max(-35, Math.min(35, rel));
        } else {                                                      // driver moved the map: the car sits where it is on the map
            PointF sp = map.getProjection().toScreenLocation(new LatLng(p[1], p[0])); cx = sp.x; cy = sp.y;
            rot = carUpright ? 0f : (float) (p[2] - map.getCameraPosition().bearing);
            zCur = map.getCameraPosition().zoom; tiltCur = map.getCameraPosition().tilt;
        }
        if (gl != null && gl.ok) {                                   // the real 3D model, drawn natively
            double relDeg = trackOn ? (north ? p[2] : ((p[2] - camB) % 360 + 540) % 360 - 180) : p[2] - map.getCameraPosition().bearing;
            double ppm = 2 * Math.pow(2, zCur) / (156543.03 * Math.cos(Math.toRadians(p[1]))) * density * 1.5;
            sent = new View(new float[]{ (float) relDeg, (float) (Double.isNaN(tiltCur) ? 0 : tiltCur), (float) ppm }, rX != null && rX.length > 1 && !offRoute ? ribbon(p, cx, cy, ppm) : null);
            // The map's picture can come later than this moment on a slow unit. The car is drawn for the view that is really on
            // the screen, so it stays on its road at the right angle and size while the view turns or changes 2D <-> 3D.
            View v = trackOn && shown != null && android.os.SystemClock.uptimeMillis() - shownAt < 1000 ? shown : sent;
            gl.update(cx, cy, v.v[0], v.v[1], v.v[2], v.rib);
            return;
        }
        carImg.setTranslationX(cx - carImg.getWidth() / 2f); carImg.setTranslationY(cy - carImg.getHeight() / 2f); carImg.setRotation(rot);
    }
    private double[] lastP, hdRef; private double carH = Double.NaN, movH = Double.NaN, wheelSpin, wheelSteer;
    private CarGL gl;
    private static class View { final float[] v, rib; View(float[] v, float[] rib) { this.v = v; this.rib = rib; } }
    private volatile View sent, drawing, shown; private volatile long shownAt;   // car angle / tilt / size per map picture

    private double[] rX, rY, rD; private double rBack = 14, rAhead = 28; private int rIdx; private String lastLine = ""; private long lastLineAt;
    private boolean offRoute; private double snapOff; private volatile boolean forceOff;   // the page says: wrong way               // metres from the route at the last snap
    private double snapAlong(double lng, double lat) {
        double kx = Math.cos(Math.toRadians(lat)) * 111320, ky = 110540, best = 1e18, along = 0;
        int from = Math.max(0, rIdx - 5), to = Math.min(rX.length - 1, rIdx + 120);
        for (int pass = 0; pass < 2; pass++) {
            if (pass == 1) { if (best < 40 * 40) break; best = 1e18; from = 0; to = rX.length - 1; }   // lost (GPS jump): look along the whole route
        for (int i = from; i < to; i++) {
            double ax = (rX[i] - lng) * kx, ay = (rY[i] - lat) * ky, bx = (rX[i + 1] - lng) * kx, by = (rY[i + 1] - lat) * ky;
            double dx = bx - ax, dy = by - ay, L = dx * dx + dy * dy, t = L > 0 ? Math.max(0, Math.min(1, -(ax * dx + ay * dy) / L)) : 0;
            double qx = ax + dx * t, qy = ay + dy * t, dist = qx * qx + qy * qy;
            if (dist < best) { best = dist; rIdx = i; along = rD[i] + (rD[i + 1] - rD[i]) * t; }
        }
        }
        snapOff = Math.sqrt(best);
        return along;
    }
    private double[] posAt(double dist) {
        dist = Math.max(0, Math.min(rD[rD.length - 1], dist));
        int i = 0; while (i < rD.length - 2 && rD[i + 1] < dist) i++;
        double seg = rD[i + 1] - rD[i], t = seg > 0 ? Math.max(0, Math.min(1, (dist - rD[i]) / seg)) : 0;
        return new double[]{ rX[i] + (rX[i + 1] - rX[i]) * t, rY[i] + (rY[i + 1] - rY[i]) * t };
    }
    private double bearingAt(double dist) {                         // direction of the road around this point (smooth through corners)
        double[] a = posAt(dist - 3), b = posAt(dist + 5);
        double kx = Math.cos(Math.toRadians(a[1])) * 111320;
        return (Math.toDegrees(Math.atan2((b[0] - a[0]) * kx, (b[1] - a[1]) * 110540)) + 360) % 360;
    }
    private double carAlong; private boolean reversing;
    // how strong the blue is at each distance ahead (m): full at the car, then steadily down to nothing
    private static final double[] RIB_M = { 0, 4, 9, 14, 20, 27, 36 }, RIB_A = { 0.95, 0.88, 0.64, 0.4, 0.19, 0.06, 0 };
    /** the blue way ahead as a strip on the screen: the same view the map uses (its camera sits 1.5 screen heights away) */
    private float[] ribbon(double[] p, float cx, float cy, double ppm) {
        double end = Math.min(RIB_M[RIB_M.length - 1], rD[rD.length - 1] - carAlong), step = 2; int n = (int) (end / step) + 1; if (n < 2) return null;
        double kx = Math.cos(Math.toRadians(p[1])) * 111320, ky = 110540, m = ppm / 1.5, half = 0.75 * 1.5;   // ribbon a little narrower than the car
        double b = Math.toRadians(camB), cb = Math.cos(b), sb = Math.sin(b), t = Math.toRadians(tiltCur), ct = Math.cos(t), st = Math.sin(t), D = 1.5 * view.getHeight();
        double[] X = new double[n], Y = new double[n]; int seg = 0;
        for (int i = 0; i < n; i++) {
            double d = carAlong + i * step; while (seg < rD.length - 2 && rD[seg + 1] < d) seg++;
            double L = rD[seg + 1] - rD[seg], f = L > 0 ? Math.max(0, Math.min(1, (d - rD[seg]) / L)) : 0;
            X[i] = (rX[seg] + (rX[seg + 1] - rX[seg]) * f - p[0]) * kx; Y[i] = (rY[seg] + (rY[seg + 1] - rY[seg]) * f - p[1]) * ky;
        }
        float[] out = new float[n * 6];
        for (int i = 0; i < n; i++) {
            int a = Math.max(0, i - 1), c = Math.min(n - 1, i + 1); double dx = X[c] - X[a], dy = Y[c] - Y[a], L = Math.max(1e-6, Math.sqrt(dx * dx + dy * dy));
            double s = i * step; int q = 0; while (q < RIB_M.length - 2 && RIB_M[q + 1] < s) q++;
            double al = RIB_A[q] + (RIB_A[q + 1] - RIB_A[q]) * Math.min(1, (s - RIB_M[q]) / (RIB_M[q + 1] - RIB_M[q]));
            al = Math.min(al, (end - s) / 6);                          // near the destination: still ends softly
            for (int k = 0; k < 2; k++) {
                double w = k == 0 ? half : -half, gx = X[i] - dy / L * w, gy = Y[i] + dx / L * w; int o = (i * 2 + k) * 3;
                if (trackOn) {
                    double rx = (gx * cb - gy * sb) * m, ry = (gx * sb + gy * cb) * m, z = D / (D + ry * st);   // turned with the view, then tilted away
                    out[o] = (float) (cx + rx * z); out[o + 1] = (float) (cy - ry * ct * z);
                } else { PointF sp = map.getProjection().toScreenLocation(new LatLng(p[1] + gy / ky, p[0] + gx / kx)); out[o] = sp.x; out[o + 1] = sp.y; }
                out[o + 2] = (float) Math.max(0, al);
            }
        }
        return out;
    }
    private void trimRouteAt(double along) {
        if (rX == null || style == null || rX.length < 2) return;
        long now = android.os.SystemClock.uptimeMillis(); if (now - lastLineAt < 33) return; lastLineAt = now;
        double a = Math.max(0, along - rBack), b = Math.min(rD[rD.length - 1], along + rAhead);
        StringBuilder sb = new StringBuilder("{\"type\":\"Feature\",\"properties\":{},\"geometry\":{\"type\":\"LineString\",\"coordinates\":[");
        appendAt(sb, a);
        for (int i = 0; i < rD.length; i++) if (rD[i] > a && rD[i] < b) sb.append(",[").append(rX[i]).append(',').append(rY[i]).append(']');
        sb.append(','); appendAt(sb, b); sb.append("]}}");
        String js = sb.toString(); if (js.equals(lastLine)) return; lastLine = js;
        Source src = style.getSource("route-left"); if (src instanceof GeoJsonSource) ((GeoJsonSource) src).setGeoJson(js);
    }
    private void appendAt(StringBuilder sb, double dist) {
        int i = 0; while (i < rD.length - 2 && rD[i + 1] < dist) i++;
        double seg = rD[i + 1] - rD[i], t = seg > 0 ? Math.max(0, Math.min(1, (dist - rD[i]) / seg)) : 0;
        sb.append('[').append(rX[i] + (rX[i + 1] - rX[i]) * t).append(',').append(rY[i] + (rY[i + 1] - rY[i]) * t).append(']');
    }

    private boolean carUpright = true;
    private Bitmap[] frames; private int frameIdx = -1;
    private void styleCar() {
        if (style == null) return;
        for (String id : new String[]{ "mapbox-location-foreground-layer", "mapbox-location-background-layer" }) {
            Layer l = style.getLayer(id); if (!(l instanceof com.mapbox.mapboxsdk.style.layers.SymbolLayer)) continue;
            if (carUpright) l.setProperties(com.mapbox.mapboxsdk.style.layers.PropertyFactory.iconPitchAlignment("viewport"),
                    com.mapbox.mapboxsdk.style.layers.PropertyFactory.iconRotationAlignment("viewport"),
                    com.mapbox.mapboxsdk.style.layers.PropertyFactory.iconRotate(0f));
            else l.setProperties(com.mapbox.mapboxsdk.style.layers.PropertyFactory.iconPitchAlignment("map"),
                    com.mapbox.mapboxsdk.style.layers.PropertyFactory.iconRotationAlignment("map"),
                    com.mapbox.mapboxsdk.style.layers.PropertyFactory.iconRotate(com.mapbox.mapboxsdk.style.expressions.Expression.get("mapbox-property-gps-bearing")));
        }
    }

    private void applyTracking() {
        try {
            if (trackOn) {
                lc.setCameraMode(com.mapbox.mapboxsdk.location.modes.CameraMode.TRACKING_GPS);
                lc.zoomWhileTracking(trackZoom, 600); lc.tiltWhileTracking(Math.min(60, trackTilt), 600);
                lc.paddingWhileTracking(new double[]{ pad[0], pad[1], pad[2], pad[3] }, 300);
            } else lc.setCameraMode(com.mapbox.mapboxsdk.location.modes.CameraMode.NONE);
        } catch (Throwable e) { MainActivity.logStatic("native tracking: " + e); }
    }
    private Bitmap fallbackCar() {                  // a simple car arrow until the page sends the 3D car picture
        int n = Math.round(48 * density); Bitmap b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(b); android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        android.graphics.Path a = new android.graphics.Path(); a.moveTo(n / 2f, n * .08f); a.lineTo(n * .85f, n * .9f); a.lineTo(n / 2f, n * .7f); a.lineTo(n * .15f, n * .9f); a.close();
        p.setColor(0xff1f4fb8); c.drawPath(a, p); p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(3 * density); p.setColor(0xffffffff); c.drawPath(a, p);
        return b;
    }

    // ---------------------------------------------------------------- lifecycle
    void onStart() { view.onStart(); }
    void onResume() { view.onResume(); if (gl != null) gl.onResume(); }
    void onPause() { view.onPause(); if (gl != null) gl.onPause(); }
    void onStop() { view.onStop(); }
    void onLowMemory() { view.onLowMemory(); }
    private volatile boolean destroyed;
    // a normal close (also when Android rebuilds the app) is not a crash: never let it turn the map off
    void onDestroy() { destroyed = true; ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("starting", false).commit(); view.onDestroy(); }
}
