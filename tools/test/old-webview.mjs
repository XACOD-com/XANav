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
const b = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader'] });
let failed = false;
try {
  await b.defaultBrowserContext().overridePermissions(origin, ['geolocation']);
  const p = await b.newPage(); await p.setViewport({ width: 1024, height: 600 });
  await p.setGeolocation({ latitude: 35.7575, longitude: 51.4106, accuracy: 10 });
  await p.evaluateOnNewDocument(fs.readFileSync(path.join(HERE, 'webview61.js'), 'utf8'));
  const pageErrors = []; p.on('pageerror', e => pageErrors.push(e.message));
  await p.goto(`${origin}/web/index.html?day`);
  await p.waitForFunction(() => !document.getElementById('loading'), { timeout: 60000 }).catch(() => {});
  await new Promise(r => setTimeout(r, 3000));
  await p.click('#workBtn').catch(() => {});                  // plan a route: search + routing + turn card
  await new Promise(r => setTimeout(r, 7000));
  const routed = await p.evaluate(() => getComputedStyle(document.getElementById('turn')).display !== 'none');
  if (!routed) { console.error('✕ route to Office did not start'); failed = true; }
  const st = await p.evaluate(() => ({ errs: window.__xErr || [], map: window.__xMap, car: window.__xCar, loader: !!document.getElementById('loading'),
  }));
  await p.screenshot({ path: path.join(HERE, 'old-webview-last.png') });
  const errs = [...new Set([...st.errs, ...pageErrors])];
  if (st.loader) { console.error('✕ still on the loading screen'); failed = true; }
  if (st.map !== 'ready') { console.error('✕ map not ready:', st.map); failed = true; }
  if (errs.length) { console.error('✕ errors:\n  ' + errs.join('\n  ')); failed = true; }
  if (!failed) console.log(`✓ WebView 61 test passed (map ${st.map}, car ${st.car})`);
} finally { await b.close(); server.close(); }
process.exit(failed ? 1 : 0);
