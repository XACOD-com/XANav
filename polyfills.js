// Polyfills for older Android WebViews found in car head units.
// Also loaded inside the map's worker threads, so nothing here may touch window/document unguarded.
(function (g) {
  if (typeof globalThis === 'undefined') g.globalThis = g;
  var AP = Array.prototype;
  if (!AP.flat) AP.flat = function (d) { d = d === undefined ? 1 : d; return d > 0 ? this.reduce(function (a, v) { return a.concat(Array.isArray(v) ? v.flat(d - 1) : v); }, []) : this.slice(); };
  if (!AP.flatMap) AP.flatMap = function (f, t) { return this.map(f, t).flat(1); };
  if (!AP.at) AP.at = function (i) { i = Math.trunc(i) || 0; if (i < 0) i += this.length; return this[i]; };
  if (!String.prototype.at) String.prototype.at = AP.at;
  if (!Object.fromEntries) Object.fromEntries = function (it) { var o = {}; Array.from(it).forEach(function (e) { o[e[0]] = e[1]; }); return o; };
  if (typeof g.AbortController === 'undefined') {
    var Sig = function () { this.aborted = false; this._l = []; };
    Sig.prototype.addEventListener = function (t, f) { if (t === 'abort') this._l.push(f); };
    Sig.prototype.removeEventListener = function (t, f) { this._l = this._l.filter(function (x) { return x !== f; }); };
    g.AbortController = function () { this.signal = new Sig(); };
    g.AbortController.prototype.abort = function () { var s = this.signal; if (s.aborted) return; s.aborted = true; if (s.onabort) s.onabort(); s._l.forEach(function (f) { f({ type: 'abort' }); }); };
  }
  if (g.AbortSignal && !g.AbortSignal.timeout) {
    g.AbortSignal.timeout = function (ms) { var c = new AbortController(); setTimeout(function () { c.abort(); }, ms); return c.signal; };
  }
  if (typeof g.document !== 'undefined') {
    if (g.CanvasRenderingContext2D && !CanvasRenderingContext2D.prototype.roundRect) {
      CanvasRenderingContext2D.prototype.roundRect = function (x, y, w, h, r) {
        r = Math.min(typeof r === 'number' ? r : (r && r[0]) || 0, w / 2, h / 2);
        this.moveTo(x + r, y); this.arcTo(x + w, y, x + w, y + h, r); this.arcTo(x + w, y + h, x, y + h, r);
        this.arcTo(x, y + h, x, y, r); this.arcTo(x, y, x + w, y, r); this.closePath(); return this;
      };
    }
    if (typeof g.ResizeObserver === 'undefined') {           // good enough for a full-screen map
      g.ResizeObserver = function (cb) { this.cb = cb; this.t = []; var self = this;
        this.h = function () { cb(self.t.map(function (el) { return { target: el, contentRect: el.getBoundingClientRect() }; }), self); };
        g.addEventListener('resize', this.h); };
      g.ResizeObserver.prototype.observe = function (el) { this.t.push(el); var h = this.h; setTimeout(h, 0); };
      g.ResizeObserver.prototype.unobserve = function (el) { this.t = this.t.filter(function (x) { return x !== el; }); };
      g.ResizeObserver.prototype.disconnect = function () { this.t = []; g.removeEventListener('resize', this.h); };
    }
  }
})(typeof self !== 'undefined' ? self : this);
