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
  {                                                             // a light inner shell: fills the scan's pin-holes with paint colour
    const { MeshoptSimplifier } = await import('meshoptimizer'); await MeshoptSimplifier.ready;
    const p = await b.newPage();
    await p.goto(`http://127.0.0.1:${server.address().port}/index.html?day&flatcar`);
    await p.waitForFunction(() => window.__exportCarRaw, { timeout: 60000 });
    const raw = await p.evaluate(() => window.__exportCarRaw()); await p.close();
    const P = new Float32Array(Buffer.from(raw.p, 'base64').buffer.slice(0)), I0 = new Uint32Array(Buffer.from(raw.i, 'base64').buffer.slice(0));
    const [I1] = MeshoptSimplifier.simplify(I0, P, 3, 6000 * 3, 1.0, []);
    const map = new Map(), Pn = [];
    const I = Array.from(I1, i => { let u = map.get(i); if (u === undefined) { u = Pn.length / 3; map.set(i, u); Pn.push(P[i * 3], P[i * 3 + 1], P[i * 3 + 2]); } return u; });
    const nv = Pn.length / 3, N = new Float32Array(nv * 3);
    for (let t = 0; t < I.length; t += 3) {
      const [a, b2, c] = [I[t], I[t + 1], I[t + 2]];
      const ux = Pn[b2 * 3] - Pn[a * 3], uy = Pn[b2 * 3 + 1] - Pn[a * 3 + 1], uz = Pn[b2 * 3 + 2] - Pn[a * 3 + 2];
      const wx = Pn[c * 3] - Pn[a * 3], wy = Pn[c * 3 + 1] - Pn[a * 3 + 1], wz = Pn[c * 3 + 2] - Pn[a * 3 + 2];
      const nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx;
      for (const q of [a, b2, c]) { N[q * 3] += nx; N[q * 3 + 1] += ny; N[q * 3 + 2] += nz; }
    }
    const buf = Buffer.alloc(8 + nv * 24 + I.length * 2); buf.writeInt32LE(nv, 0); buf.writeInt32LE(I.length, 4);
    for (let i = 0; i < nv; i++) { const L = Math.hypot(N[i * 3], N[i * 3 + 1], N[i * 3 + 2]) || 1;
      [Pn[i * 3], Pn[i * 3 + 1], Pn[i * 3 + 2], N[i * 3] / L, N[i * 3 + 1] / L, N[i * 3 + 2] / L].forEach((x, j) => buf.writeFloatLE(x, 8 + i * 24 + j * 4)); }
    I.forEach((x, j) => buf.writeUInt16LE(x, 8 + nv * 24 + j * 2));
    fs.writeFileSync(path.join(ROOT, 'models', 'car-shell.mesh'), buf);
    console.log('car-shell.mesh', I.length / 3, 'triangles');
  }
} finally { await b.close(); server.close(); }
