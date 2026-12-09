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
        if (p.getBoolean("off", false)) return false;
        if (p.getBoolean("starting", false)) {          // the last start never got to drawing: crash or hang
            p.edit().putBoolean("off", true).putBoolean("starting", false).apply();
            MainActivity.logStatic("native map failed last time — using the web map");
            return false;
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
        view.onCreate(null);
        view.getMapAsync(m -> {
            map = m;
            m.getUiSettings().setAttributionEnabled(false); m.getUiSettings().setLogoEnabled(false); m.getUiSettings().setCompassEnabled(false);
            m.addOnMapClickListener(p -> { emit("click", "{\"lngLat\":{\"lng\":" + p.getLongitude() + ",\"lat\":" + p.getLatitude() + "}}"); return true; });
            m.addOnMoveListener(new MapboxMap.OnMoveListener() {
                @Override public void onMoveBegin(com.mapbox.android.gestures.MoveGestureDetector d) { emit("dragstart", "{}"); }
                @Override public void onMove(com.mapbox.android.gestures.MoveGestureDetector d) { }
                @Override public void onMoveEnd(com.mapbox.android.gestures.MoveGestureDetector d) { emit("dragend", "{}"); }
            });
            m.addOnCameraIdleListener(this::saveCam);
            m.addOnCameraMoveListener(this::saveCam);
            view.addOnDidFinishRenderingFrameListener(fully -> {
                if (firstFrame) return;
                firstFrame = true;
                MainActivity.logStatic("native map drawing");
                // trusted only after 20 s of drawing: a crash before that makes the next start use the web map
                ui.postDelayed(() -> ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("starting", false).apply(), 20000);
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
                emit("nstyle", "{}");
            }));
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
            post(() -> map.setPadding((int) (l * density), (int) (t * density), (int) (r * density), (int) (b * density)));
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

    // ---------------------------------------------------------------- lifecycle
    void onStart() { view.onStart(); }
    void onResume() { view.onResume(); }
    void onPause() { view.onPause(); }
    void onStop() { view.onStop(); }
    void onLowMemory() { view.onLowMemory(); }
    void onDestroy() { view.onDestroy(); }
}
