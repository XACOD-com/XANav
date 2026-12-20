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
  {                                                             // the car as a clean simplified 3D mesh (models/car.mesh)
    const { MeshoptSimplifier } = await import('meshoptimizer'); await MeshoptSimplifier.ready;
    const p = await b.newPage();
    await p.goto(`http://127.0.0.1:${server.address().port}/index.html?day&flatcar`);
    await p.waitForFunction(() => window.__exportCarRaw, { timeout: 60000 });
    const raw = await p.evaluate(() => window.__exportCarRaw()); await p.close();
    const P = new Float32Array(Buffer.from(raw.p, 'base64').buffer.slice(0)), G = new Float32Array(Buffer.from(raw.g, 'base64').buffer.slice(0));
    const I0 = new Uint32Array(Buffer.from(raw.i, 'base64').buffer.slice(0));
    const TARGET = Number(process.env.CAR_TRIS || 6000);
    let [I1] = MeshoptSimplifier.simplify(I0, P, 3, TARGET * 3, 1.0, []);   // keeps the shape, no holes
    const map = new Map(), Pn = [], Gs = [];
    const I = Array.from(I1, i => { let u = map.get(i); if (u === undefined) { u = Pn.length / 3; map.set(i, u); Pn.push(P[i * 3], P[i * 3 + 1], P[i * 3 + 2]); Gs.push(G[i]); } return u; });
    const nv = Pn.length / 3, N = new Float32Array(nv * 3);
    for (let t = 0; t < I.length; t += 3) {                      // smooth normals (area weighted)
      const [a, b2, c] = [I[t], I[t + 1], I[t + 2]];
      const ux = Pn[b2 * 3] - Pn[a * 3], uy = Pn[b2 * 3 + 1] - Pn[a * 3 + 1], uz = Pn[b2 * 3 + 2] - Pn[a * 3 + 2];
      const wx = Pn[c * 3] - Pn[a * 3], wy = Pn[c * 3 + 1] - Pn[a * 3 + 1], wz = Pn[c * 3 + 2] - Pn[a * 3 + 2];
      const nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx;
      for (const q of [a, b2, c]) { N[q * 3] += nx; N[q * 3 + 1] += ny; N[q * 3 + 2] += nz; }
    }
    {                                                            // smooth the scan's tiny bumps out of the shading (normals only: shape stays)
      const nb = Array.from({ length: nv }, () => new Set());
      for (let t = 0; t < I.length; t += 3) { const [a, b2, c] = [I[t], I[t + 1], I[t + 2]]; nb[a].add(b2).add(c); nb[b2].add(a).add(c); nb[c].add(a).add(b2); }
      for (let i = 0; i < nv; i++) { const L = Math.hypot(N[i * 3], N[i * 3 + 1], N[i * 3 + 2]) || 1; N[i * 3] /= L; N[i * 3 + 1] /= L; N[i * 3 + 2] /= L; }
      for (let it = 0; it < 3; it++) {
        const M = N.slice();
        for (let i = 0; i < nv; i++) { let x = N[i * 3], y = N[i * 3 + 1], z = N[i * 3 + 2];
          for (const j of nb[i]) { const d = N[i * 3] * N[j * 3] + N[i * 3 + 1] * N[j * 3 + 1] + N[i * 3 + 2] * N[j * 3 + 2];
            if (d > 0.5) { x += N[j * 3]; y += N[j * 3 + 1]; z += N[j * 3 + 2]; } }     // keep real edges (>60°) sharp
          const L = Math.hypot(x, y, z) || 1; M[i * 3] = x / L; M[i * 3 + 1] = y / L; M[i * 3 + 2] = z / L; }
        N.set(M);
      }
    }
    const buf = Buffer.alloc(8 + nv * 36 + I.length * 2);
    buf.writeInt32LE(nv, 0); buf.writeInt32LE(I.length, 4);
    for (let i = 0; i < nv; i++) {
      const L = Math.hypot(N[i * 3], N[i * 3 + 1], N[i * 3 + 2]) || 1;
      [Pn[i * 3], Pn[i * 3 + 1], Pn[i * 3 + 2], N[i * 3] / L, N[i * 3 + 1] / L, N[i * 3 + 2] / L, 0, Gs[i], 0]
        .forEach((x, j2) => buf.writeFloatLE(x, 8 + i * 36 + j2 * 4));
    }
    I.forEach((x, j2) => buf.writeUInt16LE(x, 8 + nv * 36 + j2 * 2));
    fs.writeFileSync(path.join(ROOT, 'models', 'car.mesh'), buf);
    console.log('car.mesh', nv, 'points', I.length / 3, 'triangles (from', I0.length / 3, ')');
  }
} finally { await b.close(); server.close(); }
