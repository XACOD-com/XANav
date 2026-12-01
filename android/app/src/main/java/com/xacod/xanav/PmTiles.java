package com.xacod.xanav;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Minimal PMTiles v3 reader: finds one tile (z/x/y) in a single offline map file without unpacking it.
 * The file can sit inside the APK (stored uncompressed) or on the unit's storage.
 */
final class PmTiles {
    private final FileChannel ch;
    private final long base;                      // where the file starts inside the APK (0 for a normal file)
    private final long rootOff, rootLen, leafOff, dataOff;
    private final int internalComp, tileComp, minZoom, maxZoom;
    private final Map<Long, long[][]> leafCache = new LinkedHashMap<Long, long[][]>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, long[][]> e) { return size() > 64; }
    };
    private long[][] root;

    PmTiles(FileChannel ch, long base) throws IOException {
        this.ch = ch; this.base = base;
        ByteBuffer h = read(0, 127).order(ByteOrder.LITTLE_ENDIAN);
        byte[] magic = new byte[7]; h.get(magic);
        if (!"PMTiles".equals(new String(magic, "US-ASCII")) || h.get(7) != 3) throw new IOException("not a PMTiles v3 file");
        rootOff = h.getLong(8); rootLen = h.getLong(16);
        leafOff = h.getLong(40); dataOff = h.getLong(56);
        internalComp = h.get(97); tileComp = h.get(98);
        minZoom = h.get(100) & 0xff; maxZoom = h.get(101) & 0xff;
        root = parseDir(bytes(rootOff, (int) rootLen));
    }

    int maxZoom() { return maxZoom; }

    /** Raw (uncompressed) tile bytes, or null when the file has no such tile. */
    synchronized byte[] tile(int z, int x, int y) throws IOException {
        if (z < minZoom || z > maxZoom) return null;
        long id = tileId(z, x, y);
        long[][] dir = root;
        for (int depth = 0; depth < 4; depth++) {
            int i = find(dir, id);
            if (i < 0) return null;
            long tid = dir[0][i], run = dir[1][i], off = dir[3][i], len = dir[2][i];
            if (run > 0) {
                if (id >= tid + run) return null;
                byte[] raw = bytes(dataOff + off, (int) len);
                return tileComp == 2 ? gunzip(raw) : raw;
            }
            long key = leafOff + off;                 // run 0 = pointer to a leaf directory
            long[][] leaf = leafCache.get(key);
            if (leaf == null) { leaf = parseDir(bytes(key, (int) len)); leafCache.put(key, leaf); }
            dir = leaf;
        }
        return null;
    }

    // ---- directory: [tileIds, runLengths, lengths, offsets]
    private long[][] parseDir(byte[] raw) throws IOException {
        byte[] d = internalComp == 2 ? gunzip(raw) : raw;
        int[] p = {0};
        int n = (int) varint(d, p);
        long[] ids = new long[n], runs = new long[n], lens = new long[n], offs = new long[n];
        long last = 0;
        for (int i = 0; i < n; i++) { last += varint(d, p); ids[i] = last; }
        for (int i = 0; i < n; i++) runs[i] = varint(d, p);
        for (int i = 0; i < n; i++) lens[i] = varint(d, p);
        for (int i = 0; i < n; i++) {
            long v = varint(d, p);
            offs[i] = (v == 0 && i > 0) ? offs[i - 1] + lens[i - 1] : v - 1;
        }
        return new long[][]{ids, runs, lens, offs};
    }

    private static int find(long[][] dir, long id) {          // last entry with tileId <= id
        long[] ids = dir[0]; int lo = 0, hi = ids.length - 1, ans = -1;
        while (lo <= hi) { int m = (lo + hi) >>> 1; if (ids[m] <= id) { ans = m; lo = m + 1; } else hi = m - 1; }
        return ans;
    }

    private static long varint(byte[] d, int[] p) {
        long v = 0; int shift = 0;
        while (true) { int b = d[p[0]++] & 0xff; v |= (long) (b & 0x7f) << shift; if ((b & 0x80) == 0) return v; shift += 7; }
    }

    /** Hilbert-curve tile id, as in the PMTiles spec. */
    static long tileId(int z, long x, long y) {
        long acc = 0;
        for (int t = 0; t < z; t++) acc += (1L << t) * (1L << t);
        long n = 1L << z, d = 0, tx = x, ty = y;
        for (long s = n / 2; s > 0; s /= 2) {
            long rx = (tx & s) > 0 ? 1 : 0, ry = (ty & s) > 0 ? 1 : 0;
            d += s * s * ((3 * rx) ^ ry);
            if (ry == 0) { if (rx == 1) { tx = s - 1 - tx; ty = s - 1 - ty; } long t = tx; tx = ty; ty = t; }
        }
        return acc + d;
    }

    private ByteBuffer read(long off, int len) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(len);
        while (b.hasRemaining()) { int r = ch.read(b, base + off + b.position()); if (r < 0) break; }
        b.flip(); return b;
    }

    private byte[] bytes(long off, int len) throws IOException { return read(off, len).array(); }

    private static byte[] gunzip(byte[] in) throws IOException {
        try (GZIPInputStream g = new GZIPInputStream(new ByteArrayInputStream(in))) {
            ByteArrayOutputStream o = new ByteArrayOutputStream(in.length * 3); byte[] b = new byte[16384]; int n;
            while ((n = g.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        }
    }
}
