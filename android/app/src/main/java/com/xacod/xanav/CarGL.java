package com.xacod.xanav;

import android.content.Context;
import android.graphics.PixelFormat;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * The car as a real 3D model (simplified mesh, colours baked in: models/car.mesh), drawn with OpenGL ES 2.0 in a
 * transparent layer between the map and the page. Turns, leans and is lit like a 3D object — no pictures.
 * Mesh units: metres, wheels on y = 0, front towards -Z.
 */
class CarGL extends GLSurfaceView implements GLSurfaceView.Renderer {
    // per frame from NativeMap: where (px), how it is turned relative to the view (deg), camera tilt (deg), px per metre
    private volatile float cx, cy, rel, tilt, k; private volatile boolean show;
    volatile boolean ok;                       // mesh on the GPU and drawing: the picture fallback can hide
    private final Context ctx;
    private int prog, shadowProg, shellProg, wheelProg, whVbo, whN; private float wheelR; private float[] wheels = new float[0];
    private int lightVbo, lightN, dummy0, dummy1, vbo, ibo, tex, nIdx, sw = 1, sh = 1, shVbo, shIbo, shN;

    CarGL(Context c) {
        super(c);
        ctx = c;
        setEGLContextClientVersion(2);
        setEGLConfigChooser((egl, dpy) -> {                       // smooth edges (4x) where the unit can, else plain
            for (int aa : new int[]{ 4, 0 }) {
                int[] want = { 0x3024, 8, 0x3023, 8, 0x3022, 8, 0x3021, 8, 0x3025, 16, 0x3040, 4, 0x3032, aa > 0 ? 1 : 0, 0x3031, aa, 0x3038 }, n = new int[1];
                javax.microedition.khronos.egl.EGLConfig[] c1 = new javax.microedition.khronos.egl.EGLConfig[1];
                if (egl.eglChooseConfig(dpy, want, c1, 1, n) && n[0] > 0) { MainActivity.logStatic("3D car edges: " + aa + "x"); return c1[0]; }
            }
            throw new IllegalArgumentException("no display setup for the 3D car");
        });
        getHolder().setFormat(PixelFormat.TRANSLUCENT);
        setZOrderMediaOverlay(true);            // above the map's surface, below the page
        setRenderer(this);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
    }

    volatile boolean failed;
    private float spinNow, steerNow;
    private volatile float spin, steer;                       // wheel roll angle (rad) and front steering (rad)
    void wheelsState(float spinRad, float steerRad) { spin = spinRad; steer = steerRad; }

    // The drawing thread takes these five together once per picture. Read one by one they could change half-way (2D <-> 3D
    // zooms fast), and the body was then drawn at another size than the black backing under it: two cars inside each other.
    private volatile float[] next, nextRib;
    private volatile int ribWant = 0x3c85f7; private final float[] ribCol = { 0.235f, 0.52f, 0.97f };
    void ribbonColor(int rgb) { ribWant = rgb; }
    private int ribProg; private FloatBuffer ribBuf;
    private volatile boolean lampsWant; private float lamps; private long lampsAt; private int beamProg, haloProg;   // night: lamps on, gliding 0..1
    void lights(boolean on) { lampsWant = on; }
    /** ribbon: the blue way ahead, triangle strip of x, y (screen px), alpha; null = none */
    void update(float cx, float cy, float relDeg, float tiltDeg, float pxPerMetre, float[] ribbon) {
        nextRib = ribbon;
        next = new float[]{ cx, cy, relDeg, tiltDeg, pxPerMetre }; this.show = true;
        requestRender();
    }

    // ---------------------------------------------------------------- GL
    private static final String VS =
        "attribute vec3 aP; attribute vec3 aN; attribute vec2 aT; attribute float aY;\n" +
        "uniform vec2 uC; uniform vec2 uS; uniform float uK; uniform vec2 uR; uniform vec2 uT;\n" +
        "varying vec3 vN; varying vec2 vG; varying vec2 vT; varying float vY; varying float vUp; varying vec3 vP;\n" +
        "void main() {\n  vP = aP;\n" +
        "  float x = aP.x * uR.x - aP.z * uR.y, z = aP.x * uR.y + aP.z * uR.x;\n" +
        "  vN = vec3(aN.x * uR.x - aN.z * uR.y, aN.y, aN.x * uR.y + aN.z * uR.x);\n" +
        "  float sy = z * uT.x - aP.y * uT.y, d = aP.y * uT.x + z * uT.y;\n" +
        "  vec2 px = uC + vec2(x, sy) * uK;\n" +
        "  gl_Position = vec4(px.x / uS.x * 2.0 - 1.0, 1.0 - px.y / uS.y * 2.0, -d * 0.04, 1.0);\n" +
        "  vT = aT; vY = aY; vUp = abs(aN.y); vG = aP.xz;\n" +
        "}\n";
    // the app's original black-paint look: the scan's white paint -> black, red lamps stay red, tinted glass band
    private static final String FS =
        "precision mediump float;\n" +
        "varying vec3 vN; varying vec3 vP;\n" +
        "uniform sampler2D uTex; uniform vec3 uL; uniform vec3 uH; uniform vec3 uV; uniform float uOn;\n" +
        "void main() {\n" +
        // tail lamps by their place on the car, mirrored: left and right are exactly the same (the scan's two lamps were not)
        "  float x = abs(vP.x), y = vP.y;\n" +
        "  float xi = y > 1.08 ? 0.68 + (y - 1.08) * 0.233 : 0.60 + (y - 0.95) * 0.615, xo = min(0.838, 0.66 + (y - 0.95) * 1.95);\n" +
        "  float lamp = smoothstep(0.94, 0.955, y) * (1.0 - smoothstep(1.222, 1.237, y)) * smoothstep(xi - 0.007, xi + 0.007, x) * (1.0 - smoothstep(xo - 0.007, xo + 0.007, x));\n" +
        "  float low = smoothstep(0.638, 0.648, y) * (1.0 - smoothstep(0.672, 0.682, y)) * smoothstep(0.575, 0.585, x) * (1.0 - smoothstep(0.715, 0.725, x));\n" +
        "  float red = max(lamp, low) * step(1.7, vP.z);\n" +
        "  vec3 col = mix(vec3(0.0116), mix(vec3(0.5, 0.03, 0.03), vec3(0.95, 0.045, 0.035), uOn), red);\n" +
        // headlamps at night: one slim white strip on each side, rising outwards
        "  float ym = 0.915 + (x - 0.46) * 0.20;\n" +
        "  float head = uOn * step(vP.z, -1.45) * smoothstep(0.46, 0.49, x) * (1.0 - smoothstep(0.80, 0.83, x)) * (1.0 - smoothstep(0.022, 0.036, abs(y - ym)));\n" +
        // one black for the whole car (roof, sides, back, windows); only a soft shape, the same on the left and the right
        "  vec3 n = normalize(vN);\n" +
        "  float up = 0.5 + 0.5 * n.y, edge = 1.0 - max(dot(n, uV), 0.0), sp = pow(max(dot(n, uH), 0.0), 24.0);\n" +
        "  vec3 c = col * (0.75 + 0.5 * up) + (vec3(0.010, 0.011, 0.013) * edge * edge + vec3(0.010) * sp) * (1.0 - red);\n" +
        "  c = mix(c, vec3(0.88, 0.94, 1.0), head);\n" +
        "  gl_FragColor = vec4(pow(c, vec3(0.4545)), 1.0);\n" +
        "}\n";
    private static final String VS_SHELL =
        "attribute vec3 aP; attribute vec3 aN;\n" +
        "uniform vec2 uC; uniform vec2 uS; uniform float uK; uniform vec2 uR; uniform vec2 uT; uniform float uOff;\n" +
        "varying vec3 vN;\n" +
        "void main() {\n" +
        "  vec3 q = aP - aN * uOff;\n" +                                   // 2.5 cm inside the body: seen only through holes
        "  float x = q.x * uR.x - q.z * uR.y, z = q.x * uR.y + q.z * uR.x;\n" +
        "  vN = vec3(aN.x * uR.x - aN.z * uR.y, aN.y, aN.x * uR.y + aN.z * uR.x);\n" +
        "  float sy = z * uT.x - q.y * uT.y, d = q.y * uT.x + z * uT.y;\n" +
        "  vec2 px = uC + vec2(x, sy) * uK;\n" +
        "  gl_Position = vec4(px.x / uS.x * 2.0 - 1.0, 1.0 - px.y / uS.y * 2.0, -d * 0.04, 1.0);\n" +
        "}\n";
    private static final String FS_SHELL =
        "precision mediump float;\n" +
        "varying vec3 vN; uniform vec3 uL; uniform vec3 uH;\n" +
        "void main() {\n" +
        "  vec3 n = normalize(vN); float dif = max(dot(n, uL), 0.0), sky = 0.5 + 0.5 * n.y;\n" +
        "  float sp = pow(max(dot(n, uH), 0.0), 40.0);\n" +
        "  vec3 c = vec3(0.012) * (1.1 + 0.12 * dif);\n" +
        "  gl_FragColor = vec4(pow(c, vec3(0.4545)), 1.0);\n" +
        "}\n";
    // wheels: a small cylinder (axis = x) that rolls (spin about x) and, at the front, steers (about y)
    private static final String VS_WHEEL =
        "attribute vec3 aP; attribute vec3 aN;\n" +
        "uniform vec2 uC; uniform vec2 uS; uniform float uK; uniform vec2 uR; uniform vec2 uT;\n" +
        "uniform vec2 uSpin; uniform vec2 uSteer; uniform vec3 uPos;\n" +
        "varying vec3 vN; varying vec3 vL;\n" +
        "void main() {\n" +
        "  vL = aP;\n" +
        "  vec3 p = vec3(aP.x, aP.y * uSpin.x - aP.z * uSpin.y, aP.y * uSpin.y + aP.z * uSpin.x);\n" +
        "  vec3 n = vec3(aN.x, aN.y * uSpin.x - aN.z * uSpin.y, aN.y * uSpin.y + aN.z * uSpin.x);\n" +
        "  p = vec3(p.x * uSteer.x + p.z * uSteer.y, p.y, -p.x * uSteer.y + p.z * uSteer.x) + uPos;\n" +
        "  n = vec3(n.x * uSteer.x + n.z * uSteer.y, n.y, -n.x * uSteer.y + n.z * uSteer.x);\n" +
        "  float x = p.x * uR.x - p.z * uR.y, z = p.x * uR.y + p.z * uR.x;\n" +
        "  vN = vec3(n.x * uR.x - n.z * uR.y, n.y, n.x * uR.y + n.z * uR.x);\n" +
        "  float sy = z * uT.x - p.y * uT.y, d = p.y * uT.x + z * uT.y;\n" +
        "  vec2 px = uC + vec2(x, sy) * uK;\n" +
        "  gl_Position = vec4(px.x / uS.x * 2.0 - 1.0, 1.0 - px.y / uS.y * 2.0, -d * 0.04 - 0.0005, 1.0);\n" +
        "}\n";
    private static final String FS_WHEEL =
        "precision mediump float;\n" +
        "varying vec3 vN; varying vec3 vL; uniform vec3 uL; uniform float uRad;\n" +
        "void main() {\n" +
        "  vec3 n = normalize(vN); float dif = max(dot(n, uL), 0.0);\n" +
        "  float r = length(vL.yz) / uRad, cap = step(0.9, abs(normalize(vL).x * 0.0 + abs(vN.x) * 0.0 + abs(n.x)));\n" +
        "  float ang = atan(vL.z, vL.y), spoke = step(0.55, abs(cos(ang * 5.0))) * step(r, 0.62) * step(0.18, r);\n" +
        "  float rim = step(r, 0.64) * (1.0 - step(0.62, r) * 0.0);\n" +
        "  vec3 tyre = vec3(0.012), metal = vec3(0.13, 0.135, 0.145);\n" +
        "  vec3 base = mix(tyre, mix(vec3(0.05), metal, max(spoke, step(r, 0.18) + step(0.58, r))), rim * step(0.2, abs(vL.x) / 0.12));\n" +
        "  vec3 c = base * (0.45 + 0.9 * dif) + vec3(0.01, 0.012, 0.016);\n" +
        "  gl_FragColor = vec4(pow(c, vec3(0.4545)), 1.0);\n" +
        "}\n";
    private static final String FS_SHADOW =
        "precision mediump float;\n" +
        "varying vec2 vG;\n" +
        "void main() {\n" +
        "  vec2 q = vG / vec2(1.35, 2.75); float r = length(q);\n" +
        "  gl_FragColor = vec4(0.0, 0.0, 0.0, 0.38 * (1.0 - smoothstep(0.55, 1.0, r)));\n" +
        "}\n";

    // light on the road, drawn flat on the ground with the map's own perspective: two soft white beams ahead, a little red behind
    private static final String VS_BEAM =
        "attribute vec3 aP; uniform vec2 uC; uniform vec2 uS; uniform float uK; uniform vec2 uR; uniform vec2 uT; varying vec2 vG;\n" +
        "void main() {\n" +
        "  float x = aP.x * uR.x - aP.z * uR.y, z = aP.x * uR.y + aP.z * uR.x;\n" +
        "  float w = max(0.2, 1.0 - z * uK * uT.y / (1.5 * uS.y));\n" +
        "  vec2 px = uC + vec2(x, z * uT.x) * uK / w;\n" +
        "  gl_Position = vec4((px.x / uS.x * 2.0 - 1.0) * w, (1.0 - px.y / uS.y * 2.0) * w, 0.0, w); vG = aP.xz;\n" +
        "}\n";
    private static final String FS_BEAM =
        "precision mediump float; varying vec2 vG; uniform float uOn;\n" +
        "void main() {\n" +
        "  float x = abs(vG.x), f = -vG.y - 1.9, b = vG.y - 2.0;\n" +
        "  float s = 0.34 + 0.17 * max(f, 0.0), d1 = (x - 0.62 - 0.05 * f) / s, d2 = (x + 0.62 + 0.05 * f) / s, q = clamp(1.0 - f / 12.5, 0.0, 1.0);\n" +
        "  float w = (exp(-d1 * d1) + exp(-d2 * d2)) * smoothstep(0.0, 0.9, f) * q * q * 0.46;\n" +
        "  float e = (x - 0.45) / 0.75, rq = clamp(1.0 - max(b, 0.0) / 2.6, 0.0, 1.0), r = exp(-e * e) * smoothstep(-0.9, 0.1, b) * rq * rq * 0.26;\n" +
        "  w *= uOn; r *= uOn;\n" +
        "  gl_FragColor = vec4(vec3(0.90, 0.95, 1.0) * w + vec3(0.95, 0.08, 0.06) * r, w + r);\n" +
        "}\n";
    // the glow in the air around a rear lamp: a soft round spot facing the driver
    private static final String VS_HALO =
        "attribute vec2 aQ; uniform vec2 uP; uniform vec2 uS; uniform float uSz; varying vec2 vQ;\n" +
        "void main() { vQ = aQ; vec2 px = uP + aQ * uSz; gl_Position = vec4(px.x / uS.x * 2.0 - 1.0, 1.0 - px.y / uS.y * 2.0, 0.0, 1.0); }\n";
    private static final String FS_HALO =
        "precision mediump float; varying vec2 vQ; uniform float uOn;\n" +
        "void main() { float a = clamp(1.0 - length(vQ), 0.0, 1.0); a = a * a * uOn; gl_FragColor = vec4(vec3(1.0, 0.10, 0.07) * a, a); }\n";
    private final FloatBuffer beamQuad = ByteBuffer.allocateDirect(4 * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(new float[]{ -6f, 0f, -13f,  6f, 0f, -13f,  -6f, 0f, 4.5f,  6f, 0f, 4.5f });
    private final FloatBuffer unitQuad = ByteBuffer.allocateDirect(4 * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(new float[]{ -1, -1, 1, -1, -1, 1, 1, 1 });

    private void drawBeams(float cr, float sr, float ct, float st) {
        long now = android.os.SystemClock.uptimeMillis(); float dt = Math.min(0.25f, (now - lampsAt) / 1000f); lampsAt = now;   // by the clock: same half second on a slow unit
        lamps += ((lampsWant ? 1f : 0f) - lamps) * (1f - (float) Math.exp(-dt * 5)); if (lamps < 0.004f && !lampsWant) lamps = 0;
        if (lamps == 0 || beamProg == 0) return;
        GLES20.glUseProgram(beamProg); setCommon(beamProg, cr, sr, ct, st);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(beamProg, "uOn"), lamps);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_CULL_FACE); GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA); GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        int a = GLES20.glGetAttribLocation(beamProg, "aP"); beamQuad.position(0); GLES20.glEnableVertexAttribArray(a);
        GLES20.glVertexAttribPointer(a, 3, GLES20.GL_FLOAT, false, 12, beamQuad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4); GLES20.glDisableVertexAttribArray(a);
    }
    private void drawHalos(float cr, float sr, float ct, float st) {
        float see = Math.max(0f, Math.min(1f, cr * st * 1.6f));      // only as far as the back of the car faces the driver
        if (lamps == 0 || haloProg == 0 || see == 0) return;
        GLES20.glUseProgram(haloProg);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(haloProg, "uS"), sw, sh);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(haloProg, "uSz"), 0.55f * k);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(haloProg, "uOn"), 0.42f * lamps * see);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA); GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        int a = GLES20.glGetAttribLocation(haloProg, "aQ"), u = GLES20.glGetUniformLocation(haloProg, "uP");
        unitQuad.position(0); GLES20.glEnableVertexAttribArray(a); GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 8, unitQuad);
        for (int i = -1; i <= 1; i += 2) {
            float lx = i * 0.74f, ly = 1.08f, lz = 2.08f, x = lx * cr - lz * sr, z = lx * sr + lz * cr;
            GLES20.glUniform2f(u, cx + x * k, cy + (z * ct - ly * st) * k); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }
        GLES20.glDisableVertexAttribArray(a);
    }

    @Override public void onSurfaceCreated(GL10 unused, EGLConfig cfg) {
        try {
            ribProg = program("attribute vec3 aR; uniform vec2 uS; varying float vA; void main() { vA = aR.z; gl_Position = vec4(aR.x / uS.x * 2.0 - 1.0, 1.0 - aR.y / uS.y * 2.0, 0.0, 1.0); }",
                    "precision mediump float; varying float vA; uniform vec3 uCol; void main() { gl_FragColor = vec4(uCol * vA, vA); }");
            prog = program(VS, FS); shadowProg = program(VS, FS_SHADOW);
            try { beamProg = program(VS_BEAM, FS_BEAM); haloProg = program(VS_HALO, FS_HALO); }
            catch (Throwable e) { beamProg = haloProg = 0; MainActivity.logStatic("car lights: " + e); }
            byte[] d = read(ctx.getAssets().open("web/models/car.mesh"));
            ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            nIdx = b.getInt(0);                                   // vertex count (plain triangles, the original model)
            int[] ids = new int[1]; GLES20.glGenBuffers(1, ids, 0); vbo = ids[0];
            ByteBuffer vb = ByteBuffer.allocateDirect(nIdx * 36).order(ByteOrder.nativeOrder());
            vb.put(d, 8, nIdx * 36).position(0);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, nIdx * 36, vb, GLES20.GL_STATIC_DRAW);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeStream(ctx.getAssets().open("web/models/car-tex.png"));
            int[] tx = new int[1]; GLES20.glGenTextures(1, tx, 0); tex = tx[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT);
            android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bm, 0); GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D); bm.recycle();
            try {                                                     // light textured copy: same look, ~8x fewer triangles
                byte[] ld = read(ctx.getAssets().open("web/models/car-light.mesh"));
                ByteBuffer lb = ByteBuffer.wrap(ld).order(ByteOrder.LITTLE_ENDIAN); lightN = lb.getInt(0);
                int[] lid = new int[1]; GLES20.glGenBuffers(1, lid, 0); lightVbo = lid[0];
                ByteBuffer lv = ByteBuffer.allocateDirect(lightN * 36).order(ByteOrder.nativeOrder()); lv.put(ld, 8, lightN * 36).position(0);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, lightVbo); GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, lightN * 36, lv, GLES20.GL_STATIC_DRAW);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            } catch (Throwable e) { lightN = 0; MainActivity.logStatic("car light copy: " + e); }
            try {                                                     // wheels: positions from the model, one shared cylinder
                org.json.JSONObject wj = new org.json.JSONObject(new String(read(ctx.getAssets().open("web/models/car-wheels.json")), "UTF-8"));
                wheelR = (float) wj.getDouble("r"); float ww = (float) wj.getDouble("w");
                org.json.JSONArray wa = wj.getJSONArray("wheels"); wheels = new float[wa.length() * 4];
                for (int i = 0; i < wa.length(); i++) { org.json.JSONObject o = wa.getJSONObject(i);
                    wheels[i * 4] = (float) o.getDouble("x"); wheels[i * 4 + 1] = (float) o.getDouble("y"); wheels[i * 4 + 2] = (float) o.getDouble("z"); wheels[i * 4 + 3] = o.getBoolean("front") ? 1 : 0; }
                java.util.ArrayList<Float> v = new java.util.ArrayList<>(); int seg = 20;
                for (int i = 0; i < seg; i++) {
                    double a0 = 2 * Math.PI * i / seg, a1 = 2 * Math.PI * (i + 1) / seg;
                    float y0 = (float) Math.cos(a0) * wheelR, z0 = (float) Math.sin(a0) * wheelR, y1 = (float) Math.cos(a1) * wheelR, z1 = (float) Math.sin(a1) * wheelR;
                    float ny0 = (float) Math.cos(a0), nz0 = (float) Math.sin(a0), ny1 = (float) Math.cos(a1), nz1 = (float) Math.sin(a1), hx = ww / 2;
                    float[][] tri = {                                       // tread (2 triangles) + both side faces
                        { -hx, y0, z0, 0, ny0, nz0 }, { hx, y0, z0, 0, ny0, nz0 }, { hx, y1, z1, 0, ny1, nz1 },
                        { -hx, y0, z0, 0, ny0, nz0 }, { hx, y1, z1, 0, ny1, nz1 }, { -hx, y1, z1, 0, ny1, nz1 },
                        { hx, 0, 0, 1, 0, 0 }, { hx, y0, z0, 1, 0, 0 }, { hx, y1, z1, 1, 0, 0 },
                        { -hx, 0, 0, -1, 0, 0 }, { -hx, y1, z1, -1, 0, 0 }, { -hx, y0, z0, -1, 0, 0 } };
                    for (float[] t : tri) for (float f : t) v.add(f);
                }
                whN = v.size() / 6; ByteBuffer wb = ByteBuffer.allocateDirect(v.size() * 4).order(ByteOrder.nativeOrder());
                for (Float f : v) wb.putFloat(f); wb.position(0);
                int[] wid = new int[1]; GLES20.glGenBuffers(1, wid, 0); whVbo = wid[0];
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, whVbo); GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, v.size() * 4, wb, GLES20.GL_STATIC_DRAW);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
                wheelProg = program(VS_WHEEL, FS_WHEEL);
            } catch (Throwable e) { whN = 0; MainActivity.logStatic("car wheels: " + e); }
            try {                                                     // inner shell (fills pin-holes); optional
                byte[] sd = read(ctx.getAssets().open("web/models/car-shell.mesh"));
                ByteBuffer sb = ByteBuffer.wrap(sd).order(ByteOrder.LITTLE_ENDIAN); int snv = sb.getInt(0); shN = sb.getInt(4);
                shellProg = program(VS_SHELL, FS_SHELL);
                int[] sid = new int[2]; GLES20.glGenBuffers(2, sid, 0); shVbo = sid[0]; shIbo = sid[1];
                ByteBuffer v2 = ByteBuffer.allocateDirect(snv * 24).order(ByteOrder.nativeOrder()); v2.put(sd, 8, snv * 24).position(0);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, shVbo); GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, snv * 24, v2, GLES20.GL_STATIC_DRAW);
                ByteBuffer i2 = ByteBuffer.allocateDirect(shN * 2).order(ByteOrder.nativeOrder()); i2.put(sd, 8 + snv * 24, shN * 2).position(0);
                GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, shIbo); GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, shN * 2, i2, GLES20.GL_STATIC_DRAW);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0); GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
            } catch (Throwable e) { shN = 0; MainActivity.logStatic("car shell: " + e); }
            ok = true;
            MainActivity.logStatic("3D car (original model): " + nIdx / 3 + " triangles");
        } catch (Throwable e) { ok = false; failed = true; MainActivity.logStatic("3D car (GL): " + e); }
    }

    // split screen / smaller window: the drawing surface kept its full-screen size (car drawn off to the right or not at all);
    // pin it to the view's real size so it is rebuilt at once
    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (w > 0 && h > 0) getHolder().setFixedSize(w, h);
    }
    @Override public void onSurfaceChanged(GL10 unused, int w, int h) { sw = w; sh = h; GLES20.glViewport(0, 0, w, h); }

    private final FloatBuffer quad = ByteBuffer.allocateDirect(4 * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(new float[]{ -1.6f, 0.01f, -3.1f,  1.6f, 0.01f, -3.1f,  -1.6f, 0.01f, 3.1f,  1.6f, 0.01f, 3.1f });

    // safety: if this unit cannot draw the full model smoothly, switch to the light body (16k triangles) by itself
    private boolean light; private long lastDraw, slowSince; private int frames; private long sumMs;
    // the Mac's emulator has no real graphics chip (everything is slow there): never switch on it, so it shows the real car
    private static final boolean EMULATOR = android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("SDK built for");
    private void watchSpeed() {
        if (EMULATOR) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (lastDraw > 0) { long dtMs = now - lastDraw; if (dtMs < 500) { sumMs += dtMs; frames++; } }
        lastDraw = now;
        if (frames >= 60) {
            float avg = sumMs / (float) frames; frames = 0; sumMs = 0;
            if (avg > 45 && !light) { if (slowSince == 0) slowSince = now; else if (now - slowSince > 3000) { light = true; MainActivity.logStatic("3D car: light copy (frames " + Math.round(avg) + " ms)"); } }
            else slowSince = 0;
        }
    }

    @Override public void onDrawFrame(GL10 unused) {
        watchSpeed();
        GLES20.glClearColor(0, 0, 0, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
        float[] st0 = next; if (!ok || !show || st0 == null) return;
        cx = st0[0]; cy = st0[1]; rel = st0[2]; tilt = st0[3]; k = st0[4]; spinNow = spin; steerNow = steer;
        if (k <= 0) return;
        double r = Math.toRadians(rel), t = Math.toRadians(tilt);
        float cr = (float) Math.cos(r), sr = (float) Math.sin(r), ct = (float) Math.cos(t), st = (float) Math.sin(t);

        // soft shadow on the road, then the lamps' light on top of it
        GLES20.glUseProgram(shadowProg);
        setCommon(shadowProg, cr, sr, ct, st);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        int aP = GLES20.glGetAttribLocation(shadowProg, "aP");
        quad.position(0); GLES20.glEnableVertexAttribArray(aP);
        GLES20.glVertexAttribPointer(aP, 3, GLES20.GL_FLOAT, false, 12, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aP);
        drawBeams(cr, sr, ct, st);

        float[] rib = nextRib;
        if (rib != null && rib.length >= 12 && ribProg != 0) {         // the way ahead: blue at the car, melting into nothing
            if (ribBuf == null || ribBuf.capacity() < rib.length) ribBuf = ByteBuffer.allocateDirect(rib.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            ribBuf.clear(); ribBuf.put(rib).position(0);
            GLES20.glUseProgram(ribProg); GLES20.glUniform2f(GLES20.glGetUniformLocation(ribProg, "uS"), sw, sh);
            GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_CULL_FACE); GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA); GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            int want = ribWant;                                        // the colour glides over about a second, no hard switch
            for (int i = 0; i < 3; i++) ribCol[i] += (((want >> (16 - 8 * i)) & 255) / 255f - ribCol[i]) * 0.05f;
            GLES20.glUniform3f(GLES20.glGetUniformLocation(ribProg, "uCol"), ribCol[0], ribCol[1], ribCol[2]);
            int ra = GLES20.glGetAttribLocation(ribProg, "aR"); GLES20.glEnableVertexAttribArray(ra);
            GLES20.glVertexAttribPointer(ra, 3, GLES20.GL_FLOAT, false, 12, ribBuf);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, rib.length / 3); GLES20.glDisableVertexAttribArray(ra);
        }

        if (shN > 0) {                                                // black backing first (no depth), then the car over it
            GLES20.glUseProgram(shellProg); setCommon(shellProg, cr, sr, ct, st);
            // a slightly bigger black copy drawn first WITHOUT depth: the real body paints over it, and wherever the scan has
            // a pin-hole (the dark dots) this black shows instead of the road behind the car
            GLES20.glUniform1f(GLES20.glGetUniformLocation(shellProg, "uOff"), -0.006f);
            float[] L0 = norm(0f, 0.9f, 0.35f), H0 = norm(L0[0], L0[1] + ct, L0[2] + st);
            GLES20.glUniform3f(GLES20.glGetUniformLocation(shellProg, "uL"), L0[0], L0[1], L0[2]);
            GLES20.glUniform3f(GLES20.glGetUniformLocation(shellProg, "uH"), H0[0], H0[1], H0[2]);
            GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDepthMask(false);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, shVbo);
            int sp = GLES20.glGetAttribLocation(shellProg, "aP"), sn = GLES20.glGetAttribLocation(shellProg, "aN");
            GLES20.glEnableVertexAttribArray(sp); GLES20.glEnableVertexAttribArray(sn);
            GLES20.glVertexAttribPointer(sp, 3, GLES20.GL_FLOAT, false, 24, 0); GLES20.glVertexAttribPointer(sn, 3, GLES20.GL_FLOAT, false, 24, 12);
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, shIbo);
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, shN, GLES20.GL_UNSIGNED_SHORT, 0);
            GLES20.glDisableVertexAttribArray(sp); GLES20.glDisableVertexAttribArray(sn);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0); GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
            GLES20.glDepthMask(true);
        }
        // the car
        GLES20.glUseProgram(prog);
        setCommon(prog, cr, sr, ct, st);
        float[] L = norm(0f, 0.9f, 0.35f), V = { 0f, ct, st }, H = norm(L[0] + V[0], L[1] + V[1], L[2] + V[2]);
        GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "uL"), L[0], L[1], L[2]);
        GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "uH"), H[0], H[1], H[2]);
        GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "uV"), V[0], V[1], V[2]);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uOn"), lamps);
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glEnable(GLES20.GL_DEPTH_TEST); GLES20.glDepthFunc(GLES20.GL_LESS);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0);
        boolean useLight = light && lightN > 0;
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, useLight ? lightVbo : vbo);
        int p = GLES20.glGetAttribLocation(prog, "aP"), n = GLES20.glGetAttribLocation(prog, "aN"), t2 = GLES20.glGetAttribLocation(prog, "aT"), y = GLES20.glGetAttribLocation(prog, "aY");
        GLES20.glEnableVertexAttribArray(p); GLES20.glEnableVertexAttribArray(n); GLES20.glEnableVertexAttribArray(t2); GLES20.glEnableVertexAttribArray(y);
        GLES20.glVertexAttribPointer(p, 3, GLES20.GL_FLOAT, false, 36, 0);
        GLES20.glVertexAttribPointer(n, 3, GLES20.GL_FLOAT, false, 36, 12);
        GLES20.glVertexAttribPointer(t2, 2, GLES20.GL_FLOAT, false, 36, 24);
        GLES20.glVertexAttribPointer(y, 1, GLES20.GL_FLOAT, false, 36, 32);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, useLight ? lightN : nIdx);
        GLES20.glDisableVertexAttribArray(p); GLES20.glDisableVertexAttribArray(n); GLES20.glDisableVertexAttribArray(t2); GLES20.glDisableVertexAttribArray(y);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        drawWheels(cr, sr, ct, st, L);
        drawHalos(cr, sr, ct, st);
    }

    private void drawWheels(float cr, float sr, float ct, float st, float[] L) {
        if (whN > 0) {                                               // four rolling wheels (front ones steer)
            GLES20.glUseProgram(wheelProg); setCommon(wheelProg, cr, sr, ct, st);
            GLES20.glUniform3f(GLES20.glGetUniformLocation(wheelProg, "uL"), L[0], L[1], L[2]);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(wheelProg, "uRad"), wheelR);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(wheelProg, "uSpin"), (float) Math.cos(spinNow), (float) Math.sin(spinNow));
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, whVbo);
            int wp = GLES20.glGetAttribLocation(wheelProg, "aP"), wn = GLES20.glGetAttribLocation(wheelProg, "aN");
            GLES20.glEnableVertexAttribArray(wp); GLES20.glEnableVertexAttribArray(wn);
            GLES20.glVertexAttribPointer(wp, 3, GLES20.GL_FLOAT, false, 24, 0); GLES20.glVertexAttribPointer(wn, 3, GLES20.GL_FLOAT, false, 24, 12);
            int uPos = GLES20.glGetUniformLocation(wheelProg, "uPos"), uSteer = GLES20.glGetUniformLocation(wheelProg, "uSteer");
            for (int i = 0; i + 3 < wheels.length; i += 4) {
                float a = wheels[i + 3] > 0 ? steerNow : 0f;
                GLES20.glUniform2f(uSteer, (float) Math.cos(a), (float) Math.sin(a));
                GLES20.glUniform3f(uPos, wheels[i], wheels[i + 1], wheels[i + 2]);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, whN);
            }
            GLES20.glDisableVertexAttribArray(wp); GLES20.glDisableVertexAttribArray(wn);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        }
    }

    private void setCommon(int pr, float cr, float sr, float ct, float st) {
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pr, "uC"), cx, cy);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pr, "uS"), sw, sh);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pr, "uK"), k);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pr, "uR"), cr, sr);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pr, "uT"), ct, st);
    }

    private static float[] norm(float x, float y, float z) { float l = (float) Math.sqrt(x * x + y * y + z * z); return new float[]{ x / l, y / l, z / l }; }

    private static int program(String vs, String fs) {
        int v = shader(GLES20.GL_VERTEX_SHADER, vs), f = shader(GLES20.GL_FRAGMENT_SHADER, fs), p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p);
        int[] st = new int[1]; GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0);
        if (st[0] == 0) throw new RuntimeException("link: " + GLES20.glGetProgramInfoLog(p));
        return p;
    }
    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, src); GLES20.glCompileShader(s);
        int[] st = new int[1]; GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0);
        if (st[0] == 0) throw new RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }
    private static byte[] read(InputStream in) throws java.io.IOException {
        try (InputStream i = in) { ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[16384]; int n; while ((n = i.read(b)) > 0) o.write(b, 0, n); return o.toByteArray(); }
    }
}
