// The car scan has noisy (partly flipped) surface directions, which show as patches of different black. This keeps every
// triangle where it is and only evens out the directions used for the light: outward, averaged over about 15 cm.
//   smoothNormals(buffer)  buffer = 8-byte head (vertex count) + 9 floats per vertex (position, normal, uv, scan height)
import fs from 'fs';
export function smoothNormals(buf, cell = 0.09) {
  const n = buf.readInt32LE(0), F = i => 8 + i * 36, G = new Map(), key = (x, y, z) => x * 1e6 + y * 1e3 + z;
  const q = v => Math.round(v / cell) + 200;
  for (let t = 0; t + 2 < n; t += 3) {                         // face directions (the stored ones are the noisy ones), weighted by area
    const p = [0, 1, 2].map(k => [0, 4, 8].map(o => buf.readFloatLE(F(t + k) + o)));
    const u = [0, 1, 2].map(k => p[1][k] - p[0][k]), w = [0, 1, 2].map(k => p[2][k] - p[0][k]);
    let N = [u[1] * w[2] - u[2] * w[1], u[2] * w[0] - u[0] * w[2], u[0] * w[1] - u[1] * w[0]];
    const m = [0, 1, 2].map(k => (p[0][k] + p[1][k] + p[2][k]) / 3);
    const out = [m[0], m[1] - 0.7, m[2] - Math.max(-1.3, Math.min(1.3, m[2]))];       // away from the car's middle line
    if (N[0] * out[0] + N[1] * out[1] + N[2] * out[2] < 0) N = N.map(v => -v);
    const k = key(q(m[0]), q(m[1]), q(m[2])), g = G.get(k) || [0, 0, 0]; for (let i = 0; i < 3; i++) g[i] += N[i]; G.set(k, g);
  }
  for (let i = 0; i < n; i++) {
    const p = [0, 4, 8].map(o => buf.readFloatLE(F(i) + o)), s = [0, 0, 0];
    for (let a = -2; a <= 2; a++) for (let b = -2; b <= 2; b++) for (let c = -2; c <= 2; c++) {
      const Q = [q(p[0]) + a, q(p[1]) + b, q(p[2]) + c], g = G.get(key(...Q)); if (!g) continue;
      const d2 = [0, 1, 2].reduce((z, k) => z + ((Q[k] - 200) * cell - p[k]) ** 2, 0), w = Math.exp(-d2 / (2 * 0.08 * 0.08));
      for (let k = 0; k < 3; k++) s[k] += g[k] * w;
    }
    const L = Math.hypot(...s); if (L < 1e-9) continue;
    for (let k = 0; k < 3; k++) buf.writeFloatLE(s[k] / L, F(i) + 12 + k * 4);
  }
  return buf;
}
if (process.argv[1]?.endsWith('smooth_normals.mjs')) for (const f of process.argv.slice(2)) { fs.writeFileSync(f, smoothNormals(fs.readFileSync(f))); console.log(f); }
