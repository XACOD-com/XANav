// Makes a modern Chrome behave like the head unit's WebView 61 (Android 8.1): newer features removed,
// newer call forms rejected exactly the way the old engine rejects them, no WebGL 2.
// Runs in the page AND in every worker (see the Worker wrapper at the bottom).
(function (g) {
  var drop = function (o, k) { try { delete o[k]; } catch (e) {} try { if (k in o) Object.defineProperty(o, k, { value: undefined, configurable: true, writable: true }); } catch (e) {} };
  drop(g.Promise.prototype, 'finally'); drop(g.Promise, 'allSettled'); drop(g.Promise, 'any');
  drop(g, 'AbortController'); drop(g, 'AbortSignal'); drop(g, 'globalThis'); drop(g, 'queueMicrotask'); drop(g, 'structuredClone');
  ['flat', 'flatMap', 'at', 'findLast', 'findLastIndex', 'toSorted', 'toReversed'].forEach(function (k) { drop(Array.prototype, k); });
  ['trimStart', 'trimEnd', 'matchAll', 'replaceAll', 'at'].forEach(function (k) { drop(String.prototype, k); });
  drop(Object, 'fromEntries'); drop(Object, 'hasOwn');
  drop(g, 'OffscreenCanvas'); drop(g, 'ResizeObserver');
  if (g.HTMLImageElement) drop(g.HTMLImageElement.prototype, 'decode');
  if (g.CanvasRenderingContext2D) drop(g.CanvasRenderingContext2D.prototype, 'roundRect');
  // WebView 61 has no AbortSignal: fetch() ignores a "signal" option
  if (g.fetch) { var f0 = g.fetch; g.fetch = function (u, o) { if (o && o.signal) { o = Object.assign({}, o); delete o.signal; } return f0.call(this, u, o); }; }
  if (g.Request) { var R0 = g.Request; g.Request = function (u, o) { if (o && o.signal) { o = Object.assign({}, o); delete o.signal; } return new R0(u, o); }; g.Request.prototype = R0.prototype; }
  // old engines only accept postMessage(msg, [transferables])
  function strict(owner) {
    if (!owner || !owner.postMessage) return;
    var orig = owner.postMessage;
    owner.postMessage = function (m, t) {
      if (t !== undefined && t !== null && !(typeof t[Symbol.iterator] === 'function'))
        throw new TypeError("Failed to execute 'postMessage' on 'Worker': Iterator getter is not callable.");
      return t === undefined ? orig.call(this, m) : orig.call(this, m, t);
    };
  }
  if (g.document) {
    strict(g.Worker && g.Worker.prototype); strict(g.MessagePort && g.MessagePort.prototype);
    var gc = HTMLCanvasElement.prototype.getContext;
    HTMLCanvasElement.prototype.getContext = function (t, o) { return t === 'webgl2' ? null : gc.call(this, t, o); };
    // every worker starts with this same file
    var self61 = '(' + arguments.callee.toString() + ')(self);';
    var RealWorker = g.Worker;
    g.Worker = function (url, opts) {
      var boot = URL.createObjectURL(new Blob([self61 + '\nimportScripts(' + JSON.stringify(String(url)) + ');'], { type: 'text/javascript' }));
      return new RealWorker(boot, opts);
    };
    g.Worker.prototype = RealWorker.prototype;
  } else {
    strict(g);
  }
})(self);
