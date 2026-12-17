// Stand-in for the Android app's native map (window.XANavMap) inside Chrome, for the release test:
// a MapLibre GL JS map full-screen BEHIND the page, driven only through the same calls the app's NativeMap.java offers.
// It checks the page side (style hand-over, layers, route data, markers, 3D car overlay, touch areas); not MapLibre Native itself.
(function () {
  var q = [], m = null, imgs = {}, styled = false, loaded = false;
  function emit(t, e) { setTimeout(function () { if (window.__nmEmit) window.__nmEmit(t, e || {}); }, 0); }
  function boot() {
    var d = document.createElement('div'); d.id = 'fakeNative';
    d.style.cssText = 'position:fixed;left:0;top:0;width:100vw;height:100vh;z-index:-1';
    document.body.insertBefore(d, document.body.firstChild);
    var s = document.createElement('script'); s.src = 'vendor/maplibre-gl.js';
    s.onload = function () {
      m = new maplibregl.Map({ container: d, style: { version: 8, sources: {}, layers: [] }, center: [51.41, 35.75], zoom: 17, attributionControl: false, maxPitch: 60 });
      m.on('click', function (e) { emit('click', { lngLat: { lng: e.lngLat.lng, lat: e.lngLat.lat } }); });
      m.on('dragstart', function () { emit('dragstart'); });
      m.on('data', function (e) { if (e.dataType === 'source' && e.tile) emit('data', { dataType: 'source', tile: true, sourceId: e.sourceId }); });
      m.on('idle', function () { if (styled && !loaded) { loaded = true; emit('load'); } });
      window.__fakeNative = m;
      emit('ready'); q.splice(0).forEach(function (f) { f(); });
    };
    document.head.appendChild(s);
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot); else boot();
  function run(f) { if (m) f(); else q.push(f); }
  function addImgs() { Object.keys(imgs).forEach(function (n) { if (!m.hasImage(n)) m.addImage(n, imgs[n][0], { pixelRatio: imgs[n][1] }); }); }
  window.XANavMap = {
    available: function () { return true; },
    setStyle: function (j) { run(function () { m.setStyle(JSON.parse(j), { diff: false }); m.once('styledata', function () { styled = true; addImgs(); emit('nstyle'); }); }); },
    setData: function (id, j) { run(function () { var s = m.getSource(id); if (s && s.setData) s.setData(JSON.parse(j)); }); },
    setProp: function (id, kind, k, v) { run(function () { if (!m.getLayer(id)) return; kind === 'layout' ? m.setLayoutProperty(id, k, JSON.parse(v)) : m.setPaintProperty(id, k, JSON.parse(v)); }); },
    addImage: function (n, b64, pr) { var im = new Image(); im.onload = function () { imgs[n] = [im, pr]; run(function () { if (styled) addImgs(); }); }; im.src = 'data:image/png;base64,' + b64; },
    jumpTo: function (lng, lat, z, b, p) { run(function () { m.jumpTo({ center: [lng, lat], zoom: z, bearing: b, pitch: Math.min(60, p) }); }); },
    follow: function (lng, lat, z, b, p, ms) { run(function () { m.easeTo({ center: [lng, lat], zoom: z, bearing: b, pitch: Math.min(60, p), duration: ms, easing: function (t) { return t; } }); }); },
    location: function (lng, lat, b) { run(function () {
      if (!m.getSource('sim-car')) { m.addSource('sim-car', { type: 'geojson', data: { type: 'FeatureCollection', features: [] } });
        m.addLayer({ id: 'sim-car', type: 'symbol', source: 'sim-car', layout: { 'icon-image': 'xa-car', 'icon-rotate': ['get', 'b'], 'icon-rotation-alignment': 'map', 'icon-allow-overlap': true } }); }
      m.getSource('sim-car').setData({ type: 'Feature', properties: { b: b }, geometry: { type: 'Point', coordinates: [lng, lat] } });
      if (window.__simTrack) m.easeTo({ center: [lng, lat], bearing: b, duration: 200, easing: function (t) { return t; } });
    }); },
    carView: function () {},
    track: function (on, z, tilt) { window.__simTrack = on; run(function () { if (on) m.easeTo({ zoom: z, pitch: Math.min(60, tilt), duration: 300 }); }); },
    setPadding: function (l, t, r, b) { run(function () { m.setPadding({ left: l, top: t, right: r, bottom: b }); }); },
    camera: function () { if (!m) return '{}'; var c = m.getCenter(); return JSON.stringify({ lng: c.lng, lat: c.lat, zoom: m.getZoom(), bearing: m.getBearing(), pitch: m.getPitch() }); },
    project: function (j) { if (!m) return '[]'; return JSON.stringify(JSON.parse(j).map(function (p) { var s = m.project(p); return [s.x, s.y]; })); },
    unproject: function (x, y) { if (!m) return 'null'; var l = m.unproject([x, y]); return JSON.stringify([l.lng, l.lat]); },
    queryRendered: function (x1, y1, x2, y2) { if (!m) return '[]'; return JSON.stringify(m.queryRenderedFeatures([[x1, y1], [x2, y2]]).map(function (f) { return { sourceLayer: f.sourceLayer, properties: f.properties }; })); },
    querySource: function (src, layer, w, s, e, n) {
      if (!m || !m.getSource(src)) return '[]';
      return JSON.stringify(m.querySourceFeatures(src, { sourceLayer: layer }).filter(function (f) { return /LineString/.test(f.geometry.type); })
        .map(function (f) { return { type: 'Feature', properties: f.properties, geometry: f.geometry }; }));
    },
  };
  window.__hitRects = null;
  window.XANavAndroidSim = { hitRects: function (j) { window.__hitRects = j; } };
})();
