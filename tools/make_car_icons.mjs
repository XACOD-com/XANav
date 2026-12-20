// Renders the car seen from above (day + night lights) into models/car-top-day.png / car-top-night.png.
// The native map shows these pictures as the car: units cannot run WebGL in the page next to the native map.
//   node tools/make_car_icons.mjs    (run by tools/build_android.py)
import http from 'http'; import fs from 'fs'; import path from 'path'; import { fileURLToPath } from 'url';
import puppeteer from 'puppeteer-core';
const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const CHROME = process.env.CHROME || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const TYPES = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png', '.glb': 'model/gltf-binary', '.json': 'application/json' };
const server = http.createServer((q, r) => {
  const f = path.join(ROOT, decodeURIComponent(q.url.split('?')[0]));
  if (!f.startsWith(ROOT) || !fs.existsSync(f) || fs.statSync(f).isDirectory()) { r.writeHead(404); return r.end(); }
  r.writeHead(200, { 'Content-Type': TYPES[path.extname(f)] || 'application/octet-stream' }); fs.createReadStream(f).pipe(r);
}).listen(0, '127.0.0.1');
await new Promise(r => server.once('listening', r));
const b = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader'] });
try {
  for (const view of ['chase', 'top']) for (const mode of ['day', 'night']) {
    const p = await b.newPage();
    await p.goto(`http://127.0.0.1:${server.address().port}/index.html?${mode}&flatcar`);
    await p.waitForFunction(() => window.__carIcon, { timeout: 60000 });
    const png = await p.evaluate(VIEW => new Promise(res => { window.__carPng = null; window.__carIcon.render('x', VIEW);
      const t = setInterval(() => { if (window.__carPng) { clearInterval(t); res(window.__carPng); } }, 200); }), view);
    fs.writeFileSync(path.join(ROOT, 'models', `car-${view}-${mode}.png`), Buffer.from(png, 'base64'));
    console.log(`car-${view}-${mode}.png`, Math.round(png.length * 0.75 / 1024), 'KB');
    await p.close();
  }
  for (const mode of ['day', 'night']) {                       // 24-angle strips for the 3D view
    const p = await b.newPage();
    await p.goto(`http://127.0.0.1:${server.address().port}/index.html?${mode}&flatcar`);
    await p.waitForFunction(() => window.__carIcon, { timeout: 60000 });
    const png = await p.evaluate(() => window.__carIcon.spin());
    fs.writeFileSync(path.join(ROOT, 'models', `car-spin-${mode}.png`), Buffer.from(png, 'base64'));
    console.log(`car-spin-${mode}.png`, Math.round(png.length * 0.75 / 1024), 'KB');
    await p.close();
  }
  {                                                             // the original car model, exactly, for the native 3D car
    const p = await b.newPage();
    await p.goto(`http://127.0.0.1:${server.address().port}/index.html?day&flatcar`);
    await p.waitForFunction(() => window.__exportCarFull, { timeout: 60000 });
    const r = await p.evaluate(() => window.__exportCarFull()); await p.close();
    const body = Buffer.from(r.mesh, 'base64'), head = Buffer.alloc(8); head.writeInt32LE(r.verts, 0); head.writeInt32LE(r.flipY ? 1 : 0, 4);
    fs.writeFileSync(path.join(ROOT, 'models', 'car.mesh'), Buffer.concat([head, body]));
    if (r.png) fs.writeFileSync(path.join(ROOT, 'models', 'car-tex.png'), Buffer.from(r.png, 'base64'));
    console.log('car.mesh', r.verts / 3, 'triangles (original model), texture', !!r.png, 'flipY', r.flipY);
  }
} finally { await b.close(); server.close(); }
