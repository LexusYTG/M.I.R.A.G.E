package com.lexus.m.i.r.a.g.e;

import android.content.SharedPreferences;
import android.opengl.GLES30;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * GFFP - generación de fotogramas futuros por predicción.
 *
 * Con cada fotograma real calcula, en chico y en un solo sentido, cuánto se movió cada bloque. Para
 * un instante futuro trae cada píxel del último fotograma real siguiendo ese movimiento. Cuando llega
 * el real siguiente compara lo que habría predicho con lo que pasó, sin frenar nunca a la GPU, y
 * ajusta el perfil del juego (ver GffpModel). Todos los métodos corren en el hilo GL.
 */
final class Gffp {
    private static final int LEVELS = 5;     // pirámide de análisis
    private static final int MAX_SIDE = 640; // lado mayor de la imagen que se analiza
    private static final int CELL_W = 48, CELL_H = 32; // una celda del atlas por candidata
    private static final int ATLAS_W = CELL_W * (GffpModel.N + 1); // la última es el movimiento medido
    private static final long SAVE_NS = 10_000_000_000L;
    private static final long STRAIGHT_NS = 150_000_000L;

    private final int aw, ah;
    private final int[] lw = new int[LEVELS + 2], lh = new int[LEVELS + 2];
    private final Gl.Target color;                                      // copia del último real
    private final Gl.Target[][] luma = new Gl.Target[2][LEVELS + 1];    // anterior y actual
    private final Gl.Target[] search = new Gl.Target[LEVELS + 1];
    private final Gl.Target[] field = new Gl.Target[3];                 // los tres últimos pares
    private final long[] fieldDt = new long[3];
    private final Gl.Target[] hud = new Gl.Target[2];
    private final Gl.Target atlas, dummy;
    private final int profile;
    private final int pCopy, pLuma, pSearch, pMedian, pHud, pPredict, pEvaluate;
    private final int[] pbo = new int[1];

    private final ByteBuffer weights = ByteBuffer.allocateDirect(GffpModel.FINE * 4).order(ByteOrder.nativeOrder());
    private final byte[] pixels = new byte[ATLAS_W * CELL_H * 4];
    private final float[] error = new float[GffpModel.FINE * GffpModel.N];
    private final int[] count = new int[GffpModel.FINE];
    private final int[] histX = new int[256], histY = new int[256];
    private final float[] then = new float[2], now = new float[2];

    private int cur, nLuma, newest, nFields, hudSet;
    private long time;              // del último fotograma real
    private long fence;             // evaluación que la GPU todavía no terminó
    private long evalFrom, evalTo;  // intervalo medido en esa evaluación

    private final GapFiller filler;
    private final GffpModel model = new GffpModel();
    private final Finger finger;
    private final Training training;
    private final float boost; // agresividad: estira el movimiento al dibujar, no al aprender
    private final SharedPreferences store;
    private final String game;
    private long saved;
    private boolean dirty;

    Gffp(int srcW, int srcH, int fps, SharedPreferences store, String game, Finger finger,
         int delaySeconds, int trainSeconds, float boost, boolean relearn) {
        this.store = store;
        this.game = game;
        this.finger = finger;
        filler = new GapFiller(fps);
        this.boost = boost;
        // Sin ":done" el perfil es de antes y pudo aprender de la carga: se empieza de cero
        if (relearn || !store.contains(game + ":done")) {
            store.edit().remove(game).remove(game + ":ns").remove(game + ":done").apply();
        }
        model.load(store.getString(game, null));
        training = new Training(delaySeconds * GapFiller.SECOND, trainSeconds * GapFiller.SECOND,
                store.getLong(game + ":ns", 0), store.getBoolean(game + ":done", false));

        float shrink = Math.min(1f, MAX_SIDE / (float) Math.max(srcW, srcH));
        aw = Math.max(64, Math.round(srcW * shrink));
        ah = Math.max(64, Math.round(srcH * shrink));
        for (int k = 1; k <= LEVELS + 1; k++) {
            lw[k] = Math.max(8, (aw + (1 << k) - 1) >> k);
            lh[k] = Math.max(8, (ah + (1 << k) - 1) >> k);
        }

        pCopy = load(COPY, "uTex");
        pLuma = load(SIFG.LUMA, "uTex");
        pSearch = load(SIFG.SEARCH, "uRef", "uOther", "uParent", "uHistory");
        pMedian = load(SIFG.MEDIAN, "uTex");
        pHud = load(HUD, "uPrev", "uCur", "uHistory");
        pPredict = load("#version 300 es\n" + MOTION + PREDICT, "uField", "uPrevField", "uHud", "uImage", "uProfile");
        String sizes = "#define CANDIDATES " + GffpModel.N + "\n#define CELL_W " + CELL_W + "\n#define CELL_H " + CELL_H + "\n";
        pEvaluate = load("#version 300 es\n" + sizes + MOTION + EVALUATE,
                "uField", "uPrevField", "uHud", "uPrevY", "uNowY", "uMeasured");

        color = Gl.target(srcW, srcH, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        for (int i = 0; i < 2; i++) {
            for (int k = 1; k <= LEVELS; k++) {
                luma[i][k] = Gl.target(lw[k], lh[k], GLES30.GL_R8, GLES30.GL_LINEAR, 1);
            }
            hud[i] = Gl.target(lw[1], lh[1], GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        }
        for (int k = 1; k <= LEVELS; k++) {
            search[k] = Gl.target((lw[k] + 3) / 4, (lh[k] + 3) / 4, GLES30.GL_RGBA16F, GLES30.GL_NEAREST, 1);
        }
        int w = search[1].w, h = search[1].h;
        int mips = 32 - Integer.numberOfLeadingZeros(Math.max(w, h));
        for (int i = 0; i < 3; i++) field[i] = Gl.target(w, h, GLES30.GL_RGBA16F, GLES30.GL_LINEAR, mips);
        atlas = Gl.target(ATLAS_W, CELL_H, GLES30.GL_RGBA8, GLES30.GL_NEAREST, 1);
        dummy = Gl.target(1, 1, GLES30.GL_RGBA16F, GLES30.GL_NEAREST, 1);
        clear(dummy);
        clear(hud[0]);
        clear(hud[1]);

        int[] id = new int[1];
        GLES30.glGenTextures(1, id, 0);
        profile = id[0];
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, profile);
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, GffpModel.COLS, GffpModel.ROWS * GffpModel.BINS);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        uploadProfile();

        GLES30.glGenBuffers(1, pbo, 0);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[0]);
        GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, pixels.length, null, GLES30.GL_STREAM_READ);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
    }

    private static int load(String source, String... samplers) {
        int p = Gl.program(source);
        Gl.samplers(p, samplers);
        return p;
    }

    private static void clear(Gl.Target t) {
        Gl.pass(t);
        GLES30.glClearColor(0, 0, 0, 0);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
    }

    // ---------------------------------------------------------------- lo que pregunta el renderer

    /** Training.WAITING, LEARNING o DONE. */
    int state() {
        return training.state();
    }

    void startTraining() {
        training.start();
    }

    void finishTraining() {
        if (training.state() != Training.LEARNING) return;
        training.finish();
        dirty = true; // que save() lo guarde como terminado
    }

    int learnedSeconds() {
        return (int) (training.learned() / GapFiller.SECOND);
    }

    int secondsLeft() {
        return training.secondsLeft(System.nanoTime());
    }

    int progress() {
        return training.progress(model.progress());
    }

    long due(long at) {
        return filler.due(at);
    }

    boolean pending(long at) {
        return filler.pending(at);
    }

    void done() {
        filler.done();
    }

    void duplicate(long at) {
        filler.duplicate(at);
    }

    /** Olvida los fotogramas guardados; el perfil aprendido se conserva. */
    void reset() {
        collect();
        if (time == 0) return;
        nLuma = nFields = 0;
        time = 0;
        filler.clear();
        clear(hud[0]);
        clear(hud[1]);
    }

    void save() {
        if (!dirty) return;
        dirty = false;
        store.edit().putString(game, model.serialize())
                .putLong(game + ":ns", training.learned())
                .putBoolean(game + ":done", training.state() == Training.DONE).apply();
    }

    // ---------------------------------------------------------------- fotograma real

    /** Llegó un fotograma real distinto, en la textura {@code tex} a resolución de origen. */
    void real(int tex, long at) {
        collect();
        long dt = at - time;
        if (time != 0 && (dt <= 0 || dt >= GapFiller.SECOND)) nLuma = nFields = 0;
        filler.real(at);
        time = at;
        training.frame(at);
        if (training.state() == Training.WAITING) { // cargando: ni se analiza ni se aprende
            nLuma = nFields = 0;
            return;
        }

        GLES30.glUseProgram(pCopy);
        Gl.pass(color);
        Gl.texture(0, tex);
        Gl.draw();

        cur ^= 1;
        GLES30.glUseProgram(pLuma);
        for (int k = 1; k <= LEVELS; k++) {
            Gl.pass(luma[cur][k]);
            Gl.texture(0, k == 1 ? color.tex : luma[cur][k - 1].tex);
            Gl.f2(pLuma, "uSize", lw[k], lh[k]);
            Gl.i1(pLuma, "uColor", k == 1 ? 2 : 0);
            Gl.draw();
        }
        nLuma = Math.min(2, nLuma + 1);
        if (nLuma < 2) return;
        estimate(dt);

        // Se sigue aprendiendo siempre, también mientras predice
        if (nFields >= 3 && fence == 0) evaluate();
        if (dirty && at - saved > SAVE_NS) {
            saved = at;
            save();
        }
    }

    /** Movimiento de cada bloque del fotograma actual respecto del anterior. */
    private void estimate(long dt) {
        Gl.Target[] a = luma[cur], b = luma[cur ^ 1];
        float mapX = lw[1] / (search[1].w * 4f), mapY = lh[1] / (search[1].h * 4f);
        GLES30.glUseProgram(pSearch);
        for (int k = LEVELS; k >= 1; k--) {
            Gl.pass(search[k]);
            Gl.texture(0, a[k].tex);
            Gl.texture(1, b[k].tex);
            Gl.texture(2, k == LEVELS ? dummy.tex : search[k + 1].tex);
            Gl.texture(3, nFields > 0 ? field[newest].tex : dummy.tex);
            Gl.f2(pSearch, "uSize", lw[k], lh[k]);
            Gl.f2(pSearch, "uScale", (float) aw / lw[k], (float) ah / lh[k]);
            Gl.f2(pSearch, "uParentSize", lw[k + 1], lh[k + 1]);
            Gl.f2(pSearch, "uHistoryMap", mapX, mapY);
            Gl.i1(pSearch, "uCoarsest", k == LEVELS ? 1 : 0);
            Gl.i1(pSearch, "uFinest", k == 1 ? 1 : 0);
            Gl.i1(pSearch, "uUseHistory", nFields > 0 ? 1 : 0);
            Gl.draw();
        }

        int next = (newest + 1) % 3;
        GLES30.glUseProgram(pMedian);
        Gl.pass(field[next]);
        Gl.texture(0, search[1].tex);
        Gl.draw();
        Gl.texture(0, field[next].tex);
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D); // error medio, para los cambios de escena
        newest = next;
        fieldDt[next] = dt;
        nFields = Math.min(3, nFields + 1);

        GLES30.glUseProgram(pHud);
        Gl.pass(hud[hudSet ^ 1]);
        Gl.texture(0, b[1].tex);
        Gl.texture(1, a[1].tex);
        Gl.texture(2, hud[hudSet].tex);
        Gl.draw();
        hudSet ^= 1;
    }

    /** Uniformes y texturas del movimiento, comunes a predecir y a evaluar. */
    private void motion(int program, int f, int previous, int mask, float ratio) {
        Gl.texture(0, field[f].tex);
        Gl.texture(1, field[previous].tex);
        Gl.texture(2, hud[mask].tex);
        Gl.f2(program, "uAnalysis", aw, ah);
        Gl.f2(program, "uFieldMap", lw[1] / (search[1].w * 4f), lh[1] / (search[1].h * 4f));
        Gl.f1(program, "uPerSecond", 1e9f / fieldDt[f]);
        Gl.f1(program, "uRatio", Math.max(0.25f, Math.min(4f, ratio)));
    }

    /**
     * Instante en unidades del intervalo {@code dt}. Sigue derecho durante un intervalo (o 150 ms, si
     * es más) y después se frena: nunca pasa del doble, en vez de salir disparado.
     */
    private static float damp(long at, long dt, long straightNs) {
        float tau = at / (float) dt, straight = Math.max(1, straightNs / (float) dt);
        return tau <= straight ? tau : straight * (2 - (float) Math.exp(1 - tau / straight));
    }

    // ---------------------------------------------------------------- predicción

    /** Dibuja en {@code out} cómo se verá el juego en {@code at}. False si todavía no se puede. */
    boolean predict(long at, Gl.Target out) {
        if (nFields == 0 || at <= time) return false;
        int previous = nFields > 1 ? (newest + 2) % 3 : newest;
        long dt = fieldDt[newest];
        GLES30.glUseProgram(pPredict);
        motion(pPredict, newest, previous, hudSet, dt / (float) fieldDt[previous]);
        Gl.texture(3, color.tex);
        Gl.texture(4, profile);
        // Con más agresividad también sigue derecho más tiempo antes de frenar
        long straight = (long) (STRAIGHT_NS * Math.max(1, boost));
        Gl.f1(pPredict, "uTau", damp(at - time, dt, straight) * boost);

        // Dedo: solo lo que cambió respecto del intervalo en que se midió el movimiento
        int lag = model.fingerLag();
        long late = lag * dt;
        finger.velocity(time - dt - late, time - late, then);
        finger.velocity(time - late, at - late, now);
        float seconds = (at - time) / 1e9f;
        float sx = model.fingerGain(lag, 0) * (now[0] - then[0]) * seconds;
        float sy = model.fingerGain(lag, 1) * (now[1] - then[1]) * seconds;
        Gl.f2(pPredict, "uShift", boost * Math.max(-0.15f, Math.min(0.15f, sx)),
                boost * Math.max(-0.15f, Math.min(0.15f, sy)));

        Gl.pass(out);
        Gl.draw();
        return true;
    }

    // ---------------------------------------------------------------- aprendizaje

    /** Predice el fotograma que acaba de llegar con lo que se sabía antes, con cada candidata. */
    private void evaluate() {
        int before = (newest + 2) % 3, older = (newest + 1) % 3;
        GLES30.glUseProgram(pEvaluate);
        motion(pEvaluate, before, older, hudSet ^ 1, fieldDt[before] / (float) fieldDt[older]);
        Gl.texture(3, luma[cur ^ 1][2].tex);
        Gl.texture(4, luma[cur][2].tex);
        Gl.texture(5, field[newest].tex);
        Gl.f1(pEvaluate, "uTau", damp(fieldDt[newest], fieldDt[before], STRAIGHT_NS));
        for (int c = 0; c < GffpModel.N; c++) {
            Gl.f2(pEvaluate, "uCandidate[" + c + "]", GffpModel.CANDIDATES[c][0], GffpModel.CANDIDATES[c][1]);
        }
        Gl.pass(atlas);
        Gl.draw();

        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[0]);
        GLES30.glReadPixels(0, 0, ATLAS_W, CELL_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        GLES30.glFlush();
        evalTo = time;
        evalFrom = time - fieldDt[newest];
    }

    /** Si la GPU ya terminó la última comparación, aprende de ella. */
    private void collect() {
        if (fence == 0) return;
        int state = GLES30.glClientWaitSync(fence, GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 0);
        if (state == GLES30.GL_TIMEOUT_EXPIRED) return;
        GLES30.glDeleteSync(fence);
        fence = 0;
        if (state == GLES30.GL_WAIT_FAILED) return;
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[0]);
        ByteBuffer data = (ByteBuffer) GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER, 0, pixels.length, GLES30.GL_MAP_READ_BIT);
        if (data != null) {
            data.get(pixels);
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER);
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        if (data != null) learn();
    }

    private void learn() {
        java.util.Arrays.fill(error, 0);
        java.util.Arrays.fill(count, 0);
        java.util.Arrays.fill(histX, 0);
        java.util.Arrays.fill(histY, 0);
        long mismatch = 0;
        for (int y = 0; y < CELL_H; y++) {
            for (int x = 0; x < ATLAS_W; x++) {
                int i = (y * ATLAS_W + x) * 4, c = x / CELL_W;
                if (c < GffpModel.N) {
                    int bin = ((pixels[i + 1] & 0xFF) + 42) / 85; // velocidad de esa muestra
                    int at = (bin * GffpModel.ROWS + y * GffpModel.ROWS / CELL_H) * GffpModel.COLS
                            + (x % CELL_W) * GffpModel.COLS / CELL_W;
                    error[at * GffpModel.N + c] += pixels[i] & 0xFF;
                    if (c == 0) count[at]++;
                } else {
                    histX[pixels[i] & 0xFF]++;
                    histY[pixels[i + 1] & 0xFF]++;
                    mismatch += pixels[i + 2] & 0xFF;
                }
            }
        }
        if (mismatch / (255f * 4 * CELL_W * CELL_H) > 0.09f) return; // cambio de escena: no enseña nada
        if (model.learn(error, count)) training.sample(evalTo, model.progress());

        // La cámara: la mediana del movimiento, en pantallas por segundo
        long span = evalTo - evalFrom;
        float seconds = span / 1e9f;
        float cx = -(median(histX) - 128) / 255f / 2 / seconds;
        float cy = -(median(histY) - 128) / 255f / 2 / seconds;
        for (int lag = 0; lag < 2; lag++) {
            finger.velocity(evalFrom - lag * span, evalTo - lag * span, then);
            model.learnFinger(lag, then[0], then[1], cx, cy);
        }
        uploadProfile();
        dirty = true;
    }

    private static int median(int[] histogram) {
        int seen = 0;
        for (int v = 0; v < 256; v++) {
            seen += histogram[v];
            if (seen > CELL_W * CELL_H / 2) return v;
        }
        return 128;
    }

    private void uploadProfile() {
        for (int r = 0; r < GffpModel.FINE; r++) {
            int c = model.cellOf(r);
            weights.put(r * 4, (byte) Math.round(Math.max(0, Math.min(1, model.gain[c] / 1.5f)) * 255));
            weights.put(r * 4 + 1, (byte) Math.round(Math.max(0, Math.min(1, (model.accel[c] + 1) / 2)) * 255));
            weights.put(r * 4 + 2, (byte) 0);
            weights.put(r * 4 + 3, (byte) 255);
        }
        weights.position(0);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, profile);
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, GffpModel.COLS, GffpModel.ROWS * GffpModel.BINS,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, weights);
    }

    // ---------------------------------------------------------------- shaders

    private static final String COPY = """
#version 300 es
precision mediump float;
uniform mediump sampler2D uTex;
in highp vec2 vUv;
out vec4 fragColor;
void main() { fragColor = vec4(texture(uTex, vUv).rgb, 1.0); }
""";

    // HUD, texto, mira. r: cuántos fotogramas seguidos lleva idéntico un borde; g: 1 si el píxel no
    // cambió y tiene al lado (o es) un borde que lleva tres. Así entra también el interior cercano.
    private static final String HUD = """
#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D uPrev, uCur, uHistory;
out vec4 fragColor;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy), last = textureSize(uCur, 0) - 1;
    float c = texelFetch(uCur, p, 0).r;
    float v = 0.0, mask = 0.0;
    if (abs(c - texelFetch(uPrev, p, 0).r) < 0.012) {
        float r = texelFetch(uCur, min(p + ivec2(1, 0), last), 0).r;
        float l = texelFetch(uCur, max(p - ivec2(1, 0), ivec2(0)), 0).r;
        float u = texelFetch(uCur, min(p + ivec2(0, 1), last), 0).r;
        float d = texelFetch(uCur, max(p - ivec2(0, 1), ivec2(0)), 0).r;
        if (max(max(abs(c - r), abs(c - l)), max(abs(c - u), abs(c - d))) > 0.08) {
            v = min(1.0, texelFetch(uHistory, p, 0).r + 0.34);
        }
        float persistent = v;
        for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
            persistent = max(persistent, texelFetch(uHistory, clamp(p + ivec2(x, y), ivec2(0), last), 0).r);
        }
        mask = step(0.9, persistent);
    }
    fragColor = vec4(v, mask, 0.0, 1.0);
}
""";

    // La misma cuenta para predecir y para evaluar. La agresividad solo entra al predecir: si entrara
    // al evaluar, el perfil aprendería a compensarla y la anularía
    private static final String MOTION = """
precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D uField;      // xy: actual -> anterior (píxeles de análisis), z: error
uniform sampler2D uPrevField;  // el del par anterior
uniform sampler2D uHud;
uniform vec2 uAnalysis, uFieldMap;
uniform float uRatio;          // duración del último par / duración del anterior
uniform float uPerSecond;      // 1 / duración del último par en segundos

// Quieto, lento, medio o rápido (pantallas por segundo)
float speedBin(vec2 at) {
    float s = length(textureLod(uField, at * uFieldMap, 0.0).xy / uAnalysis) * uPerSecond;
    return step(0.05, s) + step(0.2, s) + step(0.8, s);
}

vec2 motion(vec2 at, float gain, float accel) {
    vec3 f = textureLod(uField, at * uFieldMap, 0.0).xyz;
    vec2 d1 = f.xy / uAnalysis;
    vec2 d0 = textureLod(uPrevField, (at + d1) * uFieldMap, 0.0).xy / uAnalysis * uRatio;
    // Sin buena coincidencia (oclusiones, objetos nuevos) se mueve menos
    return (gain * d1 + accel * (d1 - d0)) * (1.0 - smoothstep(0.06, 0.14, f.z));
}

// El último mipmap es el error medio del cuadro: si es alto hubo un cambio de escena
bool cut() { return textureLod(uField, vec2(0.5), 16.0).z > 0.09; }

// De dónde traer el píxel que en el instante tau (en intervalos) estará en uv
vec2 source(vec2 uv, float gain, float accel, float tau) {
    vec2 p = uv;
    for (int i = 0; i < 2; i++) p = uv + motion(p, gain, accel) * tau;
    return p;
}

vec2 mirror(vec2 p) { return 1.0 - abs(1.0 - abs(p)); }

bool overlay(vec2 at) { return textureLod(uHud, at, 0.0).g > 0.25; }
""";

    private static final String PREDICT = """
uniform sampler2D uImage;    // último fotograma real
uniform sampler2D uProfile;  // r: ganancia / 1.5, g: (aceleración + 1) / 2
uniform float uTau;
uniform vec2 uShift;         // corrección de cámara por el dedo
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec2 p = vUv;
    if (!cut() && !overlay(vUv)) {
        float row = speedBin(vUv) * 8.0 + clamp(vUv.y * 8.0, 0.5, 7.5); // sin mezclar velocidades
        vec2 profile = textureLod(uProfile, vec2(vUv.x, row / 32.0), 0.0).rg;
        float gain = profile.r * 1.5;
        p = source(vUv, gain, profile.g * 2.0 - 1.0, uTau) - uShift * min(gain, 1.0);
        if (overlay(p)) p = vUv; // no arrastrar el HUD sobre el fondo
    }
    fragColor = vec4(textureLod(uImage, mirror(p), 0.0).rgb, 1.0);
}
""";

    private static final String EVALUATE = """
uniform sampler2D uPrevY, uNowY;   // luma del real anterior y del que acaba de llegar
uniform sampler2D uMeasured;       // movimiento que de verdad hubo
uniform vec2 uCandidate[CANDIDATES];
uniform float uTau;
out vec4 fragColor;
void main() {
    int x = int(gl_FragCoord.x);
    int cell = x / CELL_W;
    vec2 uv = vec2((float(x - cell * CELL_W) + 0.5) / float(CELL_W), gl_FragCoord.y / float(CELL_H));
    if (cell == CANDIDATES) {
        vec3 f = textureLod(uMeasured, uv * uFieldMap, 0.0).xyz;
        fragColor = vec4(f.xy / uAnalysis * 2.0 + 128.0 / 255.0, f.z * 4.0, 1.0);
        return;
    }
    vec2 p = uv;
    if (!cut() && !overlay(uv)) {
        p = source(uv, uCandidate[cell].x, uCandidate[cell].y, uTau);
        if (overlay(p)) p = uv;
    }
    float e = abs(textureLod(uPrevY, mirror(p), 0.0).r - textureLod(uNowY, uv, 0.0).r);
    fragColor = vec4(min(e * 4.0, 1.0), speedBin(uv) / 3.0, 0.0, 1.0);
}
""";
}
