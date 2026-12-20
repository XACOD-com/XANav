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
    private int prog, shadowProg, shellProg, vbo, ibo, tex, nIdx, sw = 1, sh = 1, shVbo, shIbo, shN;

    CarGL(Context c) {
        super(c);
        ctx = c;
        setEGLContextClientVersion(2);
        setEGLConfigChooser(8, 8, 8, 8, 16, 0);
        getHolder().setFormat(PixelFormat.TRANSLUCENT);
        setZOrderMediaOverlay(true);            // above the map's surface, below the page
        setRenderer(this);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
    }

    void update(float cx, float cy, float relDeg, float tiltDeg, float pxPerMetre) {
        this.cx = cx; this.cy = cy; this.rel = relDeg; this.tilt = tiltDeg; this.k = pxPerMetre; this.show = true;
        requestRender();
    }

    // ---------------------------------------------------------------- GL
    private static final String VS =
        "attribute vec3 aP; attribute vec3 aN; attribute vec2 aT; attribute float aY;\n" +
        "uniform vec2 uC; uniform vec2 uS; uniform float uK; uniform vec2 uR; uniform vec2 uT;\n" +
        "varying vec3 vN; varying vec2 vG; varying vec2 vT; varying float vY; varying float vUp;\n" +
        "void main() {\n" +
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
        "varying vec3 vN; varying vec2 vT; varying float vY; varying float vUp;\n" +
        "uniform sampler2D uTex; uniform vec3 uL; uniform vec3 uH; uniform vec3 uV;\n" +
        "void main() {\n" +
        "  vec3 col = pow(texture2D(uTex, vT).rgb, vec3(2.2));\n" +          // clean baked paint (made at build time)
        "  float red = smoothstep(0.05, 0.12, col.r - max(col.g, col.b));\n" +
        "  float glass = smoothstep(0.262, 0.278, vY) * (1.0 - smoothstep(0.42, 0.44, vY)) * (1.0 - smoothstep(0.78, 0.9, vUp)) * (1.0 - red);\n" +
        "  col = mix(col, vec3(0.006, 0.009, 0.013), glass);\n" +
        "  vec3 n = normalize(vN); float inside = gl_FrontFacing ? 0.0 : 1.0; n = mix(n, -n, inside);\n" +
        "  float dif = max(dot(n, uL), 0.0), sky = 0.5 + 0.5 * n.y, sp = pow(max(dot(n, uH), 0.0), 40.0);\n" +
        "  vec3 c = col * (0.45 + 0.9 * dif + 0.3 * sky) + vec3(mix(0.12, 0.5, glass) * (1.0 - red * 0.5)) * sp + vec3(0.01, 0.012, 0.016) * sky;\n" +
        "  c = mix(c, vec3(0.008), inside);\n" +
        "  gl_FragColor = vec4(pow(c, vec3(0.4545)), 1.0);\n" +
        "}\n";
    private static final String VS_SHELL =
        "attribute vec3 aP; attribute vec3 aN;\n" +
        "uniform vec2 uC; uniform vec2 uS; uniform float uK; uniform vec2 uR; uniform vec2 uT;\n" +
        "varying vec3 vN;\n" +
        "void main() {\n" +
        "  vec3 q = aP - aN * 0.012;\n" +                                   // 2.5 cm inside the body: seen only through holes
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
        "  vec3 c = vec3(0.012) * (0.45 + 0.9 * dif + 0.3 * sky) + vec3(0.12) * sp + vec3(0.01, 0.012, 0.016) * sky;\n" +
        "  gl_FragColor = vec4(pow(c, vec3(0.4545)), 1.0);\n" +
        "}\n";
    private static final String FS_SHADOW =
        "precision mediump float;\n" +
        "varying vec2 vG;\n" +
        "void main() {\n" +
        "  vec2 q = vG / vec2(1.35, 2.75); float r = length(q);\n" +
        "  gl_FragColor = vec4(0.0, 0.0, 0.0, 0.38 * (1.0 - smoothstep(0.55, 1.0, r)));\n" +
        "}\n";

    @Override public void onSurfaceCreated(GL10 unused, EGLConfig cfg) {
        try {
            prog = program(VS, FS); shadowProg = program(VS, FS_SHADOW);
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
        } catch (Throwable e) { ok = false; MainActivity.logStatic("3D car (GL): " + e); }
    }

    @Override public void onSurfaceChanged(GL10 unused, int w, int h) { sw = w; sh = h; GLES20.glViewport(0, 0, w, h); }

    private final FloatBuffer quad = ByteBuffer.allocateDirect(4 * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(new float[]{ -1.6f, 0.01f, -3.1f,  1.6f, 0.01f, -3.1f,  -1.6f, 0.01f, 3.1f,  1.6f, 0.01f, 3.1f });

    @Override public void onDrawFrame(GL10 unused) {
        GLES20.glClearColor(0, 0, 0, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
        if (!ok || !show || k <= 0) return;
        double r = Math.toRadians(rel), t = Math.toRadians(tilt);
        float cr = (float) Math.cos(r), sr = (float) Math.sin(r), ct = (float) Math.cos(t), st = (float) Math.sin(t);

        // soft shadow on the road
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

        if (shN > 0) {                                                // inner shell first (depth), then the car over it
            GLES20.glUseProgram(shellProg); setCommon(shellProg, cr, sr, ct, st);
            float[] L0 = norm(-0.35f, 0.85f, 0.45f), H0 = norm(L0[0], L0[1] + ct, L0[2] + st);
            GLES20.glUniform3f(GLES20.glGetUniformLocation(shellProg, "uL"), L0[0], L0[1], L0[2]);
            GLES20.glUniform3f(GLES20.glGetUniformLocation(shellProg, "uH"), H0[0], H0[1], H0[2]);
            GLES20.glDisable(GLES20.GL_BLEND); GLES20.glEnable(GLES20.GL_DEPTH_TEST); GLES20.glDepthFunc(GLES20.GL_LESS);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, shVbo);
            int sp = GLES20.glGetAttribLocation(shellProg, "aP"), sn = GLES20.glGetAttribLocation(shellProg, "aN");
            GLES20.glEnableVertexAttribArray(sp); GLES20.glEnableVertexAttribArray(sn);
            GLES20.glVertexAttribPointer(sp, 3, GLES20.GL_FLOAT, false, 24, 0); GLES20.glVertexAttribPointer(sn, 3, GLES20.GL_FLOAT, false, 24, 12);
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, shIbo);
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, shN, GLES20.GL_UNSIGNED_SHORT, 0);
            GLES20.glDisableVertexAttribArray(sp); GLES20.glDisableVertexAttribArray(sn);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0); GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
        }
        // the car
        GLES20.glUseProgram(prog);
        setCommon(prog, cr, sr, ct, st);
        float[] L = norm(-0.35f, 0.85f, 0.45f), V = { 0f, ct, st }, H = norm(L[0] + V[0], L[1] + V[1], L[2] + V[2]);
        GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "uL"), L[0], L[1], L[2]);
        GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "uH"), H[0], H[1], H[2]);
        GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "uV"), V[0], V[1], V[2]);
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glEnable(GLES20.GL_DEPTH_TEST); GLES20.glDepthFunc(GLES20.GL_LESS);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
        int p = GLES20.glGetAttribLocation(prog, "aP"), n = GLES20.glGetAttribLocation(prog, "aN"), t2 = GLES20.glGetAttribLocation(prog, "aT"), y = GLES20.glGetAttribLocation(prog, "aY");
        GLES20.glEnableVertexAttribArray(p); GLES20.glEnableVertexAttribArray(n); GLES20.glEnableVertexAttribArray(t2); GLES20.glEnableVertexAttribArray(y);
        GLES20.glVertexAttribPointer(p, 3, GLES20.GL_FLOAT, false, 36, 0);
        GLES20.glVertexAttribPointer(n, 3, GLES20.GL_FLOAT, false, 36, 12);
        GLES20.glVertexAttribPointer(t2, 2, GLES20.GL_FLOAT, false, 36, 24);
        GLES20.glVertexAttribPointer(y, 1, GLES20.GL_FLOAT, false, 36, 32);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, nIdx);
        GLES20.glDisableVertexAttribArray(p); GLES20.glDisableVertexAttribArray(n); GLES20.glDisableVertexAttribArray(t2); GLES20.glDisableVertexAttribArray(y);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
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
