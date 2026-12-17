// Release gate: open the packaged app in Chrome acting like the head unit's WebView 61 and fail on any error.
//   node tools/test/old-webview.mjs            (run by tools/release.py before every release)
import http from 'http'; import fs from 'fs'; import path from 'path'; import { fileURLToPath } from 'url';
import puppeteer from 'puppeteer-core';
const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, '../../android/app/src/main/assets');
const CHROME = process.env.CHROME || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const TYPES = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png', '.glb': 'model/gltf-binary', '.json': 'application/json' };

// 1) static check: CSS the old engine does not understand
const html = fs.readFileSync(path.join(ROOT, 'web/index.html'), 'utf8');
const css = (html.match(/<style>([\s\S]*?)<\/style>/) || [])[1] || '';
const badCss = [[/\binset\s*:/, 'inset:'], [/aspect-ratio\s*:/, 'aspect-ratio'], [/:\s*[^;]*\b(min|max|clamp)\(/, 'min()/max()/clamp()'], [/:is\(|:where\(|:has\(/, ':is()/:where()/:has()']]
  .filter(([re]) => re.test(css)).map(([, n]) => n);
if (badCss.length) { console.error('✕ CSS not supported by WebView 61:', badCss.join(', ')); process.exit(1); }

// 2) run it
const server = http.createServer((q, r) => {
  const f = path.join(ROOT, decodeURIComponent(q.url.split('?')[0]));
  if (!f.startsWith(ROOT) || !fs.existsSync(f) || fs.statSync(f).isDirectory()) { r.writeHead(404); return r.end(); }
  r.writeHead(200, { 'Content-Type': TYPES[path.extname(f)] || 'application/octet-stream' }); fs.createReadStream(f).pipe(r);
}).listen(0, '127.0.0.1');
await new Promise(r => server.once('listening', r));
const origin = `http://127.0.0.1:${server.address().port}`;
import crypto from 'crypto';
const SEED = path.join(ROOT, 'seed');
// (blocked case also blocks the first routing server)
let failed = false;

// scenario: normal internet, then an internet line that blocks the main map server (backup must take over)
async function run(name, blockMain, native = false) {
  const args = ['--use-angle=swiftshader', '--enable-unsafe-swiftshader'];
  if (blockMain) args.push('--proxy-pac-url=data:application/x-javascript-config;base64,' +
    Buffer.from('function FindProxyForURL(u,h){return /openfreemap|project-osrm|routing\\.openstreetmap/.test(h)?"PROXY 10.255.255.1:80":"DIRECT";}').toString('base64'));
  const b = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args });
  let bad = false;
  try {
    await b.defaultBrowserContext().overridePermissions(origin, ['geolocation']);
    const p = await b.newPage(); await p.setViewport({ width: 1024, height: 600 });
    await p.setGeolocation({ latitude: 35.7575, longitude: 51.4106, accuracy: 10 });
    await p.evaluateOnNewDocument(fs.readFileSync(path.join(HERE, 'webview61.js'), 'utf8'));
    if (native) await p.evaluateOnNewDocument(fs.readFileSync(path.join(HERE, 'native-sim.js'), 'utf8'));
    if (blockMain) {          // the app serves style / icons / fonts from its built-in copy, like on the head unit
      await p.setRequestInterception(true);
      p.on('request', r => {
        const u = r.url(); if (!/openfreemap/.test(u)) return r.continue();
        const h = crypto.createHash('sha1').update(u).digest('hex'), f = path.join(SEED, h);
        if (fs.existsSync(f)) return r.respond({ status: 200, headers: { 'access-control-allow-origin': '*' },
          contentType: fs.readFileSync(f + '.t', 'utf8') || 'application/json', body: fs.readFileSync(f) });
        r.continue();
      });
    }
    const pageErrors = []; p.on('pageerror', e => pageErrors.push(e.message));
    await p.goto(`${origin}/web/index.html?${process.env.XANAV_THEME || "day"}`);
    await p.waitForFunction(() => !document.getElementById('loading'), { timeout: 60000 }).catch(() => {});
    await new Promise(r => setTimeout(r, 3000));
    {
      await p.click('#workBtn').catch(() => {});              // plan a route (blocked case: the backup router must answer)
      await p.waitForFunction(() => getComputedStyle(document.getElementById('turn')).display !== 'none', { timeout: 45000 }).catch(() => {});
      if (!await p.evaluate(() => getComputedStyle(document.getElementById('turn')).display !== 'none')) { console.error(`✕ [${name}] route to Office did not start`); bad = true; }
    }
    const st = await p.evaluate(() => ({ errs: window.__xErr || [], map: window.__xMap, car: window.__xCar, loader: !!document.getElementById('loading'),
      credit: document.getElementById('creditMore').textContent }));
    await p.screenshot({ path: path.join(HERE, `old-webview-${native ? 'native' : blockMain ? 'blocked' : 'normal'}.png`) });
    if (native) {                                             // the page must have handed the map to the "native" side
      const nv = await p.evaluate(() => ({ html: document.documentElement.classList.contains('nativemap'), layers: window.__fakeNative?.getStyle()?.layers?.length || 0,
        route: !!window.__fakeNative?.getSource('route-left'), car: window.__xCar === 'ready' && !!window.__fakeNative?.hasImage('xa-car') && !!window.__fakeNative?.getLayer('sim-car') }));
      if (!nv.html || nv.layers < 20 || !nv.route) { console.error(`✕ [${name}] native map did not get the style / route`, JSON.stringify(nv)); bad = true; }
      if (!nv.car) { console.error(`✕ [${name}] car not drawn by the native map`); bad = true; }
    }
    // blocked server: its failures are expected; nothing else may fail
    const errs = [...new Set([...st.errs, ...pageErrors])].filter(e => !(blockMain && /Failed to fetch|AJAXError|openfreemap|timed out/i.test(e)));
    if (st.loader) { console.error(`✕ [${name}] still on the loading screen`); bad = true; }
    if (st.map !== 'ready') { console.error(`✕ [${name}] map not ready:`, st.map); bad = true; }
    if (blockMain && /OpenFreeMap/.test(st.credit)) { console.error(`✕ [${name}] no backup map took over`); bad = true; }
    if (errs.length) { console.error(`✕ [${name}] errors:\n  ` + errs.join('\n  ')); bad = true; }
    if (!bad) console.log(`✓ [${name}] passed (map ${st.map}, car ${st.car}${blockMain ? ', backup:' + st.credit : ''})`);
  } finally { await b.close(); }
  if (bad) failed = true;
}
await run('WebView 61', false);
await run('WebView 61 + main map server blocked', true);
await run('WebView 61 + native map (simulated)', false, true);
server.close();
process.exit(failed ? 1 : 0);
