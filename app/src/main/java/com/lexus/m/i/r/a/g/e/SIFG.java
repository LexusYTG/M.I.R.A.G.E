package com.lexus.m.i.r.a.g.e;

import android.opengl.GLES30;

import java.nio.ByteBuffer;

/**
 * SIFG v1 - Smooth Interpolation and Frame Generation.
 *
 * Generación de fotogramas usando solo las imágenes (sin vectores de movimiento del juego).
 * Por cada frame nuevo: pirámide de luma, búsqueda de movimiento por bloques de grueso a fino en los
 * dos sentidos, mediana, máscara de HUD y elección del vector por píxel.
 * Por cada intermedio: de qué frame real sale cada píxel, y mezcla a resolución completa.
 * Los shaders están al final de este archivo. Todos los métodos corren en el hilo GL.
 */
final class SIFG implements Generator {

    /** Frames que se conservan: el par que se muestra, el siguiente ya listo y el que está llegando. */
    static final int SLOTS = 4;
    /** Con GFFP hace falta uno más: los predichos también ocupan lugar en la cola. */
    static final int MAX_SLOTS = 5;
    private static final int COARSEST = 5;

    private final int srcW, srcH;
    private final int finest; // nivel más fino de la búsqueda: 1 = 1/2 (alta), 2 = 1/4 (rápida)
    private final int[] lw = new int[COARSEST + 2], lh = new int[COARSEST + 2]; // tamaño de cada nivel
    private final int[] gw = new int[COARSEST + 2], gh = new int[COARSEST + 2]; // bloques de cada nivel

    private final Gl.Target[][] luma = new Gl.Target[MAX_SLOTS][COARSEST + 1];
    private final Gl.Target[][] search = new Gl.Target[COARSEST + 1][2]; // [nivel][sentido]
    private final Gl.Target[][] field = new Gl.Target[2][2];             // [juego][sentido]
    private final Gl.Target[] hud = new Gl.Target[2];
    private final Gl.Target[] selected = new Gl.Target[2];       // [juego]
    private final Gl.Target selectedRaw, motion, diff, dummy;
    private final int[] pbo = new int[MAX_SLOTS];                // comparación de cada slot
    private final long[] fence = new long[MAX_SLOTS];

    private final int pLuma, pDiff, pSearch, pMedian, pMask, pSelect, pVisibility, pWarp;

    private final boolean lite; // Lite: solo mezcla, sin calcular movimiento
    private final int pBlend;

    private int fieldSet, hudSet;
    private boolean history;

    private int top = COARSEST;   // nivel más grueso que se usa
    private Gl.Target half;        // Mini: intermedio a media resolución
    private int pMini, pStretch;
    private final boolean mini; // analiza a 2/5 del origen: campo de 80x36 con 800x360

    SIFG(int srcW, int srcH, boolean highQuality, boolean lite) {
        this(srcW, srcH, highQuality, lite, false);
    }

    SIFG(int srcW, int srcH, boolean highQuality, boolean lite, boolean mini) {
        this.mini = mini;
        if (mini) { // los vectores quedan en esta escala; al dibujar se usan como fracción de la imagen
            srcW = Math.max(64, srcW * 2 / 5);
            srcH = Math.max(32, srcH * 2 / 5);
        }
        this.lite = lite;
        pBlend = load(BLEND, "uPrev", "uCur");
        this.srcW = srcW;
        this.srcH = srcH;
        finest = highQuality ? 1 : 2;

        pLuma = load(LUMA, "uTex");
        pDiff = load(DIFF, "uA", "uB");
        pSearch = load(SEARCH, "uRef", "uOther", "uParent", "uHistory");
        pMedian = load(MEDIAN, "uTex");
        pMask = load(MASK, "uPrev", "uCur", "uHistory");
        pSelect = load(SELECT, "uPrevY", "uCurY", "uB", "uF");
        pVisibility = load(VISIBILITY, "uSel", "uB", "uF", "uHud");
        pWarp = load(WARP, "uPrev", "uCur", "uMotion", "uHud");

        if (mini) {
            top = 3; // alcanza unos 80 px de origen por frame
            pMini = load(MINI_WARP, "uPrev", "uCur", "uMotion");
            pStretch = load(BLEND, "uPrev", "uCur");
        }
        for (int k = 1; k <= COARSEST + 1; k++) {
            lw[k] = Math.max(8, (srcW + (1 << k) - 1) >> k);
            lh[k] = Math.max(8, (srcH + (1 << k) - 1) >> k);
            gw[k] = (lw[k] + 3) / 4;
            gh[k] = (lh[k] + 3) / 4;
        }
        for (int s = 0; s < MAX_SLOTS; s++) {
            for (int k = 1; k <= COARSEST; k++) {
                luma[s][k] = Gl.target(lw[k], lh[k], GLES30.GL_R8, GLES30.GL_LINEAR, 1);
            }
        }
        for (int k = finest; k <= COARSEST; k++) {
            for (int dir = 0; dir < 2; dir++) {
                search[k][dir] = Gl.target(gw[k], gh[k], GLES30.GL_RGBA16F,
                        mini && k == finest ? GLES30.GL_LINEAR : GLES30.GL_NEAREST, 1);
            }
        }
        int mips = 32 - Integer.numberOfLeadingZeros(Math.max(gw[finest], gh[finest]));
        for (int set = 0; set < 2; set++) {
            for (int dir = 0; dir < 2; dir++) {
                field[set][dir] = Gl.target(gw[finest], gh[finest], GLES30.GL_RGBA16F, GLES30.GL_LINEAR, mips);
            }
            hud[set] = Gl.target(lw[finest], lh[finest], GLES30.GL_RGBA8, GLES30.GL_NEAREST, 1);
            clear(hud[set]);
        }
        selectedRaw = Gl.target(lw[finest], lh[finest], GLES30.GL_RGBA16F, GLES30.GL_NEAREST, 1);
        for (int set = 0; set < 2; set++) {
            selected[set] = Gl.target(lw[finest], lh[finest], GLES30.GL_RGBA16F,
                    mini ? GLES30.GL_LINEAR : GLES30.GL_NEAREST, 1);
        }
        motion = Gl.target(lw[finest], lh[finest], GLES30.GL_RGBA16F, GLES30.GL_NEAREST, 1);
        diff = Gl.target((lw[1] + 7) / 8, (lh[1] + 7) / 8, GLES30.GL_RGBA8, GLES30.GL_NEAREST, 1);
        dummy = Gl.target(1, 1, GLES30.GL_RGBA16F, GLES30.GL_NEAREST, 1);
        clear(dummy);

        GLES30.glGenBuffers(MAX_SLOTS, pbo, 0);
        for (int id : pbo) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, id);
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, diff.w * diff.h * 4, null, GLES30.GL_STREAM_READ);
        }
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

    /** Pirámide de luma del frame recién copiado en {@code color}. */
    @Override
    public void pyramid(int slot, int color) {
        GLES30.glUseProgram(pLuma);
        for (int k = 1; k <= (lite ? 1 : top); k++) { // Lite: solo para detectar repetidos
            Gl.pass(luma[slot][k]);
            Gl.texture(0, k == 1 ? color : luma[slot][k - 1].tex);
            Gl.f2(pLuma, "uSize", lw[k], lh[k]);
            Gl.i1(pLuma, "uColor", k == 1 ? (mini ? 2 : 1) : 0);
            Gl.draw();
        }
    }

    /**
     * Muchos juegos a 30 fps entregan cada imagen dos veces. Interpolar entre copias da saltos,
     * así que hay que reconocerlas. Acá solo se lanza la comparación; el resultado se lee después
     * con {@link #pollDiff}, sin frenar nunca al hilo que presenta.
     */
    @Override
    public void beginDiff(int slot, int reference) {
        GLES30.glUseProgram(pDiff);
        Gl.pass(diff);
        Gl.texture(0, luma[slot][1].tex);
        Gl.texture(1, luma[reference][1].tex);
        Gl.f2(pDiff, "uSize", lw[1], lh[1]);
        Gl.draw();

        readDiff(slot);
    }

    private void readDiff(int slot) {
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[slot]);
        GLES30.glReadPixels(0, 0, diff.w, diff.h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        if (fence[slot] != 0) GLES30.glDeleteSync(fence[slot]);
        fence[slot] = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        GLES30.glFlush();
    }

    /** Resultado de {@link #beginDiff}: -1 la GPU no terminó, 0 imagen nueva, 1 repetida. */
    @Override
    public int pollDiff(int slot) {
        int state = GLES30.glClientWaitSync(fence[slot], GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 0);
        if (state == GLES30.GL_TIMEOUT_EXPIRED) return -1;
        if (state == GLES30.GL_WAIT_FAILED) return 0;
        int bytes = diff.w * diff.h * 4;
        boolean same = false;
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[slot]);
        ByteBuffer data = (ByteBuffer) GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER, 0, bytes, GLES30.GL_MAP_READ_BIT);
        if (data != null) {
            same = true;
            for (int i = 0; i < bytes; i += 4) {
                if ((data.get(i) & 0xFF) > 1) {
                    same = false;
                    break;
                }
            }
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER);
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        return same ? 1 : 0;
    }

    /** Movimiento entre dos frames. Las pirámides de ambos ya tienen que estar hechas. */
    @Override
    public void estimate(int prev, int cur, int prevColor, int curColor) {
        if (lite) return;
        int next = 1 - fieldSet;
        float mapX = lw[finest] / (gw[finest] * 4f), mapY = lh[finest] / (gh[finest] * 4f);

        GLES30.glUseProgram(pSearch);
        for (int dir = 0; dir < 2; dir++) {
            // sentido 0: bloques del actual buscados en el anterior; 1: al revés
            int ref = dir == 0 ? cur : prev, other = dir == 0 ? prev : cur;
            for (int k = top; k >= finest; k--) {
                Gl.pass(search[k][dir]);
                Gl.texture(0, luma[ref][k].tex);
                Gl.texture(1, luma[other][k].tex);
                Gl.texture(2, k == top ? dummy.tex : search[k + 1][dir].tex);
                Gl.texture(3, history ? field[fieldSet][dir].tex : dummy.tex);
                Gl.f2(pSearch, "uSize", lw[k], lh[k]);
                Gl.f2(pSearch, "uScale", (float) srcW / lw[k], (float) srcH / lh[k]);
                Gl.f2(pSearch, "uParentSize", lw[k + 1], lh[k + 1]);
                Gl.f2(pSearch, "uHistoryMap", mapX, mapY);
                Gl.i1(pSearch, "uCoarsest", k == top ? 1 : 0);
                Gl.i1(pSearch, "uFinest", k == finest ? 1 : 0);
                Gl.i1(pSearch, "uUseHistory", history && !mini ? 1 : 0);
                Gl.draw();
            }
        }

        if (mini) { // sin medianas ni máscara: la selección sale directo de la búsqueda
            GLES30.glUseProgram(pSelect);
            Gl.pass(selected[next]);
            Gl.texture(0, luma[prev][finest].tex);
            Gl.texture(1, luma[cur][finest].tex);
            Gl.texture(2, search[finest][0].tex);
            Gl.texture(3, search[finest][1].tex);
            Gl.f2(pSelect, "uSize", lw[finest], lh[finest]);
            Gl.f2(pSelect, "uSrc", srcW, srcH);
            Gl.f2(pSelect, "uFieldMap", mapX, mapY);
            Gl.draw();
            fieldSet = next;
            history = true;
            return;
        }

        GLES30.glUseProgram(pMedian);
        for (int dir = 0; dir < 2; dir++) {
            Gl.pass(field[next][dir]);
            Gl.texture(0, search[finest][dir].tex);
            Gl.draw();
        }
        Gl.texture(0, field[next][0].tex);
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D); // error medio, para los cambios de escena

        GLES30.glUseProgram(pMask);
        Gl.pass(hud[1 - hudSet]);
        Gl.texture(0, prevColor);
        Gl.texture(1, curColor);
        Gl.texture(2, hud[hudSet].tex);
        Gl.f2(pMask, "uSize", lw[finest], lh[finest]);
        Gl.draw();
        hudSet = 1 - hudSet;

        GLES30.glUseProgram(pSelect);
        Gl.pass(selectedRaw);
        Gl.texture(0, luma[prev][finest].tex);
        Gl.texture(1, luma[cur][finest].tex);
        Gl.texture(2, field[next][0].tex);
        Gl.texture(3, field[next][1].tex);
        Gl.f2(pSelect, "uSize", lw[finest], lh[finest]);
        Gl.f2(pSelect, "uSrc", srcW, srcH);
        Gl.f2(pSelect, "uFieldMap", mapX, mapY);
        Gl.draw();

        GLES30.glUseProgram(pMedian);
        Gl.pass(selected[next]);
        Gl.texture(0, selectedRaw.tex);
        Gl.draw();

        fieldSet = next;
        history = true;
    }

    /** Descarta la historia temporal (pausa, o no se está generando). */
    @Override
    public void reset() {
        if (!history) return;
        history = false;
        clear(hud[hudSet]);
    }

    /**
     * Dibuja en {@code fbo} el instante {@code t} (0 = anterior, 1 = actual) del último par estimado,
     * o del anterior a ese si {@code older} (así el par siguiente se puede estimar por adelantado).
     * Las imágenes pueden tener cualquier resolución.
     */
    @Override
    public void interpolate(float t, int prevImage, int curImage, int fbo, int w, int h, boolean older) {
        if (lite) { // el anterior translúcido sobre el actual
            GLES30.glUseProgram(pBlend);
            Gl.pass(fbo, w, h);
            Gl.texture(0, prevImage);
            Gl.texture(1, curImage);
            Gl.f1(pBlend, "uT", t);
            Gl.draw();
            return;
        }
        int set = older ? 1 - fieldSet : fieldSet;
        if (mini) {
            drawMini(t, prevImage, curImage, selected[set].tex, fbo, w, h);
            return;
        }
        Gl.Target mask = hud[older ? 1 - hudSet : hudSet];
        GLES30.glUseProgram(pVisibility);
        Gl.pass(motion);
        Gl.texture(0, selected[set].tex);
        Gl.texture(1, field[set][0].tex);
        Gl.texture(2, field[set][1].tex);
        Gl.texture(3, mask.tex);
        Gl.f2(pVisibility, "uSize", lw[finest], lh[finest]);
        Gl.f2(pVisibility, "uSrc", srcW, srcH);
        Gl.f2(pVisibility, "uFieldMap", lw[finest] / (gw[finest] * 4f), lh[finest] / (gh[finest] * 4f));
        Gl.f1(pVisibility, "uT", t);
        Gl.f1(pVisibility, "uTolerance", (float) srcW / lw[finest]);
        Gl.draw();

        GLES30.glUseProgram(pWarp);
        Gl.pass(fbo, w, h);
        Gl.texture(0, prevImage);
        Gl.texture(1, curImage);
        Gl.texture(2, motion.tex);
        Gl.texture(3, mask.tex);
        Gl.f2(pWarp, "uOut", w, h);
        Gl.f2(pWarp, "uSrc", srcW, srcH);
        Gl.f1(pWarp, "uT", t);
        Gl.draw();
    }

    /** Mezcla simple de dos imágenes, sin movimiento (la usa GFFP mientras aprende). */
    void blend(float t, int prevImage, int curImage, int fbo, int w, int h) {
        GLES30.glUseProgram(pBlend);
        Gl.pass(fbo, w, h);
        Gl.texture(0, prevImage);
        Gl.texture(1, curImage);
        Gl.f1(pBlend, "uT", t);
        Gl.draw();
    }

    /** Arma el intermedio a media resolución y lo estira con un filtro bilineal. */
    private void drawMini(float t, int prevImage, int curImage, int field, int fbo, int w, int h) {
        if (half == null || half.w != w / 2 || half.h != h / 2) {
            if (half != null) half.delete();
            half = Gl.target(w / 2, h / 2, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        }
        Gl.pass(half);
        GLES30.glUseProgram(pMini);
        Gl.texture(0, prevImage);
        Gl.texture(1, curImage);
        Gl.texture(2, field);
        Gl.f2(pMini, "uSrc", srcW, srcH);
        Gl.f1(pMini, "uT", t);
        Gl.draw();
        Gl.pass(fbo, w, h);
        GLES30.glUseProgram(pStretch); // la mezcla con uT = 0 es una copia
        Gl.texture(0, half.tex);
        Gl.texture(1, half.tex);
        Gl.f1(pStretch, "uT", 0);
        Gl.draw();
    }

    private static final String MINI_WARP = """
#version 300 es
precision highp float;
uniform mediump sampler2D uPrev, uCur, uMotion;
uniform vec2 uSrc;
uniform float uT;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec3 m = texture(uMotion, vUv).xyz;
    vec2 u = m.xy / uSrc;
    vec3 p = texture(uPrev, vUv - uT * u).rgb, c = texture(uCur, vUv + (1.0 - uT) * u).rgb;
    vec3 p0 = texture(uPrev, vUv).rgb, c0 = texture(uCur, vUv).rgb;
    float still = dot(abs(p0 - c0), vec3(1.0));
    vec3 color = mix(p, c, uT);
    if (still < 0.04 && dot(abs(p - c), vec3(1.0)) > still + 0.02) color = c0; // HUD quieto
    else if (m.z > 0.09) color = uT < 0.5 ? p0 : c0;                  // sin coincidencia
    fragColor = vec4(color, 1.0);
}
""";

    // ---- blend (Lite) ----
    private static final String BLEND = """
#version 300 es
precision mediump float;
uniform mediump sampler2D uPrev;
uniform mediump sampler2D uCur;
uniform float uT;
in highp vec2 vUv;
out vec4 fragColor;

void main() {
    fragColor = vec4(mix(texture(uPrev, vUv).rgb, texture(uCur, vUv).rgb, uT), 1.0);
}
""";

    // ---- luma ----
    static final String LUMA = """
#version 300 es
// Un nivel de la piramide de luma. Muestrear en el centro de cada 2x2 promedia los cuatro texels.
precision highp float;
precision highp sampler2D;

uniform sampler2D uTex;
uniform vec2 uSize;   // tamano del nivel que se escribe
uniform int uColor;   // 1 si la entrada es RGB
out vec4 fragColor;

void main() {
    vec3 c = texture(uTex, gl_FragCoord.xy / uSize).rgb;
    if (uColor == 2) { // Mini achica 5 veces: cuatro muestras para no saltear detalles
        vec2 o = 0.25 / uSize, p = gl_FragCoord.xy / uSize;
        c = 0.25 * (texture(uTex, p - o).rgb + texture(uTex, p + o).rgb
                + texture(uTex, p + vec2(o.x, -o.y)).rgb + texture(uTex, p + vec2(-o.x, o.y)).rgb);
    }
    float y = uColor != 0 ? dot(c, vec3(0.299, 0.587, 0.114)) : c.r;
    fragColor = vec4(y, 0.0, 0.0, 1.0);
}
""";

    // ---- diff ----
    private static final String DIFF = """
#version 310 es
// Detecta frames repetidos: cada texel de salida es la maxima diferencia de un bloque de 8x8.
precision highp float;
precision highp sampler2D;

uniform sampler2D uA;
uniform sampler2D uB;
uniform vec2 uSize;   // tamano de las entradas
out vec4 fragColor;

void main() {
    vec2 origin = floor(gl_FragCoord.xy) * 8.0;
    vec4 m = vec4(0.0);
    for (int j = 0; j < 4; j++) {
        for (int i = 0; i < 4; i++) {
            vec2 p = (origin + vec2(i, j) * 2.0 + 1.0) / uSize;
            m = max(m, abs(textureGather(uA, p) - textureGather(uB, p)));
        }
    }
    fragColor = vec4(max(max(m.x, m.y), max(m.z, m.w)));
}
""";

    // ---- search ----
    static final String SEARCH = """
#version 310 es
// Busqueda de movimiento por bloques, de grueso a fino (una pasada por nivel y por sentido).
// Bloques de 4x4 comparados con una ventana de 8x8. textureGather lee 4 texels por acceso.
// Salida: xy = vector en pixeles de la imagen de origen, z = error absoluto medio.
precision highp float;
precision highp int;
precision highp sampler2D;

uniform sampler2D uRef;      // imagen donde esta el bloque
uniform sampler2D uOther;    // imagen donde se busca
uniform sampler2D uParent;   // campo del nivel mas grueso
uniform sampler2D uHistory;  // campo final del par anterior
uniform vec2 uSize;          // tamano de este nivel, en pixeles
uniform vec2 uScale;         // pixeles de origen por pixel de este nivel
uniform vec2 uParentSize;    // tamano del nivel mas grueso, en pixeles
uniform vec2 uHistoryMap;    // uv de imagen -> uv del campo anterior
uniform int uCoarsest;
uniform int uFinest;
uniform int uUseHistory;
out vec4 fragColor;

const float LAMBDA = 0.003;  // costo por pixel de apartarse del vector predicho

vec4 refs[16];
vec2 origin;
vec2 pred;
vec2 best;
float bestCost;
float bestSad;

float sad(vec2 d) {
    vec4 s = vec4(0.0);
    for (int j = 0; j < 4; j++) {
        for (int i = 0; i < 4; i++) {
            vec2 p = (origin + d + vec2(i, j) * 2.0 + 1.0) / uSize;
            s += abs(refs[j * 4 + i] - textureGather(uOther, p));
        }
    }
    return (s.x + s.y + s.z + s.w) / 64.0;
}

void consider(vec2 d) {
    float s = sad(d);
    float c = s + LAMBDA * min(length(d - pred), 6.0);
    if (c < bestCost) {
        bestCost = c;
        bestSad = s;
        best = d;
    }
}

vec2 toLevel(vec2 v) {
    return floor(v / uScale + 0.5);
}

void main() {
    ivec2 cell = ivec2(gl_FragCoord.xy);
    vec2 corner = vec2(cell * 4);
    origin = corner - 2.0;
    for (int j = 0; j < 4; j++) {
        for (int i = 0; i < 4; i++) {
            refs[j * 4 + i] = textureGather(uRef, (origin + vec2(i, j) * 2.0 + 1.0) / uSize);
        }
    }
    vec2 uv = (corner + 2.0) / uSize;

    pred = vec2(0.0);
    best = vec2(0.0);
    bestCost = 1e9;
    bestSad = 1e9;

    if (uCoarsest == 1) {
        for (int y = -4; y <= 4; y++) {
            for (int x = -4; x <= 4; x++) {
                consider(vec2(x, y));
            }
        }
    } else {
        ivec2 last = textureSize(uParent, 0) - 1;
        ivec2 pc = clamp(ivec2(uv * uParentSize / 4.0), ivec2(0), last);
        pred = toLevel(texelFetch(uParent, pc, 0).xy);
        consider(vec2(0.0));
        if (bestSad < 0.002 && pred == vec2(0.0)) {   // bloque quieto: listo
            fragColor = vec4(0.0, 0.0, bestSad, 0.0);
            return;
        }
        consider(pred);
        consider(toLevel(texelFetch(uParent, clamp(pc + ivec2(1, 0), ivec2(0), last), 0).xy));
        consider(toLevel(texelFetch(uParent, clamp(pc - ivec2(1, 0), ivec2(0), last), 0).xy));
        consider(toLevel(texelFetch(uParent, clamp(pc + ivec2(0, 1), ivec2(0), last), 0).xy));
        consider(toLevel(texelFetch(uParent, clamp(pc - ivec2(0, 1), ivec2(0), last), 0).xy));
    }
    if (uUseHistory == 1) {
        consider(toLevel(textureLod(uHistory, uv * uHistoryMap, 0.0).xy));
    }

    vec2 center = best;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            if (x != 0 || y != 0) consider(center + vec2(x, y));
        }
    }

    vec2 subpel = vec2(0.0);
    if (uFinest == 1) {
        // Ajuste subpixel: vertice de la parabola que pasa por el minimo y sus dos vecinos
        float l = sad(best - vec2(1.0, 0.0));
        float r = sad(best + vec2(1.0, 0.0));
        float d = sad(best - vec2(0.0, 1.0));
        float u = sad(best + vec2(0.0, 1.0));
        float kx = l - 2.0 * bestSad + r;
        float ky = d - 2.0 * bestSad + u;
        if (kx > 1e-4) subpel.x = clamp(0.5 * (l - r) / kx, -0.5, 0.5);
        if (ky > 1e-4) subpel.y = clamp(0.5 * (d - u) / ky, -0.5, 0.5);
    }
    fragColor = vec4((best + subpel) * uScale, bestSad, 0.0);
}
""";

    // ---- median ----
    static final String MEDIAN = """
#version 300 es
// Mediana 3x3 de vectores (por componente): quita vectores sueltos sin emborronar los bordes.
precision highp float;
precision highp int;
precision highp sampler2D;

uniform sampler2D uTex;
out vec4 fragColor;

vec2 med3(vec2 a, vec2 b, vec2 c) {
    return max(min(a, b), min(max(a, b), c));
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 last = textureSize(uTex, 0) - 1;
    vec2 lo[3];
    vec2 md[3];
    vec2 hi[3];
    for (int x = 0; x < 3; x++) {
        vec2 a = texelFetch(uTex, clamp(p + ivec2(x - 1, -1), ivec2(0), last), 0).xy;
        vec2 b = texelFetch(uTex, clamp(p + ivec2(x - 1, 0), ivec2(0), last), 0).xy;
        vec2 c = texelFetch(uTex, clamp(p + ivec2(x - 1, 1), ivec2(0), last), 0).xy;
        lo[x] = min(min(a, b), c);
        md[x] = med3(a, b, c);
        hi[x] = max(max(a, b), c);
    }
    vec2 v = med3(max(max(lo[0], lo[1]), lo[2]),
                  med3(md[0], md[1], md[2]),
                  min(min(hi[0], hi[1]), hi[2]));
    // El error tiene que ser el del vector que sale: el del vecino que mas se le parece
    vec2 zw = texelFetch(uTex, p, 0).zw;
    float near = distance(texelFetch(uTex, p, 0).xy, v);
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            vec4 n = texelFetch(uTex, clamp(p + ivec2(x, y), ivec2(0), last), 0);
            if (distance(n.xy, v) < near - 0.01) {
                near = distance(n.xy, v);
                zw = n.zw;
            }
        }
    }
    fragColor = vec4(v, zw);
}
""";

    // ---- mask ----
    private static final String MASK = """
#version 300 es
// Superposiciones fijas (HUD, texto, mira): bordes que quedan identicos durante varios frames.
precision highp float;
precision highp int;
precision highp sampler2D;

uniform sampler2D uPrev;     // color a resolucion de origen
uniform sampler2D uCur;
uniform sampler2D uHistory;  // mascara del par anterior
uniform vec2 uSize;          // tamano de esta pasada
out vec4 fragColor;

float luma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

void main() {
    ivec2 last = textureSize(uCur, 0) - 1;
    vec2 scale = vec2(last + 1) / uSize;
    ivec2 first = ivec2(floor((gl_FragCoord.xy - 0.5) * scale));
    ivec2 count = ivec2(ceil(scale - 0.01));
    float found = 0.0;
    for (int y = 0; y < count.y; y++) {
        for (int x = 0; x < count.x; x++) {
            ivec2 s = min(first + ivec2(x, y), last);
            vec3 c = texelFetch(uCur, s, 0).rgb;
            vec3 d = abs(c - texelFetch(uPrev, s, 0).rgb);
            if (max(d.r, max(d.g, d.b)) > 0.012) continue;
            float yc = luma(c);
            float right = luma(texelFetch(uCur, min(s + ivec2(1, 0), last), 0).rgb);
            float up = luma(texelFetch(uCur, min(s + ivec2(0, 1), last), 0).rgb);
            float left = luma(texelFetch(uCur, max(s - ivec2(1, 0), ivec2(0)), 0).rgb);
            float down = luma(texelFetch(uCur, max(s - ivec2(0, 1), ivec2(0)), 0).rgb);
            if (max(max(abs(yc - right), abs(yc - up)), max(abs(yc - left), abs(yc - down))) > 0.1) found = 1.0;
        }
    }
    float before = textureLod(uHistory, gl_FragCoord.xy / uSize, 0.0).r;
    fragColor = vec4(found > 0.5 ? min(1.0, before + 0.34) : 0.0);
}
""";

    // ---- select ----
    private static final String SELECT = """
#version 300 es
// Para cada pixel del instante medio elige el vector que mejor une los dos frames, entre cero,
// los campos en los dos sentidos y los bloques vecinos. Evita los cuadrados en bordes de objetos.
// Salida: xy = movimiento anterior -> actual (pixeles de origen), z = error.
precision highp float;
precision highp int;
precision highp sampler2D;

uniform sampler2D uPrevY;
uniform sampler2D uCurY;
uniform sampler2D uB;        // campo actual -> anterior
uniform sampler2D uF;        // campo anterior -> actual
uniform vec2 uSize;          // tamano de esta pasada
uniform vec2 uSrc;           // tamano de la imagen de origen
uniform vec2 uFieldMap;      // uv de imagen -> uv del campo
out vec4 fragColor;

vec2 uv;
vec2 px;
vec2 guide;
vec2 best;
float bestCost;
float bestErr;

vec2 fromB(vec2 at) { return -textureLod(uB, at * uFieldMap, 0.0).xy; }
vec2 fromF(vec2 at) { return textureLod(uF, at * uFieldMap, 0.0).xy; }

float tap(vec2 a, vec2 b, vec2 o) {
    return abs(textureLod(uPrevY, a + o * px, 0.0).r - textureLod(uCurY, b + o * px, 0.0).r);
}

void consider(vec2 u) {
    if (bestCost < 1e8 && length(u - best) < 0.75) return;   // ya evaluado
    vec2 h = 0.5 * u / uSrc;
    vec2 a = uv - h;
    vec2 b = uv + h;
    float e = 0.25 * (tap(a, b, vec2(-1.0, -0.5)) + tap(a, b, vec2(0.5, -1.0))
                    + tap(a, b, vec2(1.0, 0.5)) + tap(a, b, vec2(-0.5, 1.0)));
    float c = e + 0.0004 * min(length(u - guide), 24.0);
    if (e > 0.02) {
        // Sin coincidencia clara: preferir un vector que al menos un lado confirme
        float d = min(length(fromF(a) - u), length(fromB(b) - u));
        c += 0.03 * min(d / 8.0, 1.0);
    }
    if (c < bestCost) {
        bestCost = c;
        bestErr = e;
        best = u;
    }
}

void main() {
    uv = gl_FragCoord.xy / uSize;
    px = 1.0 / uSize;
    guide = fromB(uv);
    best = vec2(0.0);
    bestCost = 1e9;
    bestErr = 1e9;

    consider(vec2(0.0));
    if (bestErr > 0.004) {
        consider(guide);
        if (bestErr > 0.012) {
            vec2 f = fromF(uv);
            consider(f);
            consider(fromB(uv + 0.5 * guide / uSrc));
            consider(fromF(uv - 0.5 * f / uSrc));
            // Vectores sin interpolar de los cuatro bloques que rodean al pixel
            ivec2 last = textureSize(uB, 0) - 1;
            ivec2 g = ivec2(floor(uv * uFieldMap * vec2(last + 1) - 0.5));
            for (int j = 0; j < 2; j++) {
                for (int i = 0; i < 2; i++) {
                    consider(-texelFetch(uB, clamp(g + ivec2(i, j), ivec2(0), last), 0).xy);
                }
            }
        }
    }
    fragColor = vec4(best, bestErr, 0.0);
}
""";

    // ---- visibility ----
    private static final String VISIBILITY = """
#version 300 es
// Para el instante uT: de que frame real se puede sacar cada pixel (oclusiones, bordes, HUD).
// Salida: xy = vector (pixeles de origen), z = peso del frame anterior, w = peso del actual.
precision highp float;
precision highp sampler2D;

uniform sampler2D uSel;
uniform sampler2D uB;
uniform sampler2D uF;
uniform sampler2D uHud;
uniform vec2 uSize;
uniform vec2 uSrc;
uniform vec2 uFieldMap;
uniform float uT;
uniform float uTolerance;    // precision del campo, en pixeles de origen
out vec4 fragColor;

vec2 fromB(vec2 at) { return -textureLod(uB, at * uFieldMap, 0.0).xy; }
vec2 fromF(vec2 at) { return textureLod(uF, at * uFieldMap, 0.0).xy; }

void main() {
    vec2 uv = gl_FragCoord.xy / uSize;
    vec2 nearest = uT < 0.5 ? vec2(1.0, 0.0) : vec2(0.0, 1.0);

    // El ultimo mipmap de uB es el error medio del cuadro: si es alto hubo un cambio de escena
    if (textureLod(uB, vec2(0.5), 16.0).z > 0.09) {
        fragColor = vec4(0.0, 0.0, nearest);
        return;
    }

    // El campo esta calculado en t = 0.5: buscar donde estaba entonces lo que aca se ve en uT
    vec2 u = textureLod(uSel, uv, 0.0).xy;
    vec4 s = textureLod(uSel, uv + (0.5 - uT) * u / uSrc, 0.0);
    u = s.xy;
    float e = s.z;

    vec2 q0 = uv - uT * u / uSrc;
    vec2 q1 = uv + (1.0 - uT) * u / uSrc;
    float w0 = 1.0;
    float w1 = 1.0;
    if (e > 0.03) {
        // Coincidencia dudosa: un lado vale solo si su propio campo dice lo mismo
        float tol = uTolerance + 0.1 * length(u);
        w0 = 1.0 - smoothstep(tol, 3.0 * tol, length(fromF(q0) - u));
        w1 = 1.0 - smoothstep(tol, 3.0 * tol, length(fromB(q1) - u));
    }
    // No arrastrar el HUD sobre el fondo
    if (textureLod(uHud, uv, 0.0).r < 0.9) {
        if (textureLod(uHud, q0, 0.0).r > 0.9) w0 *= 0.02;
        if (textureLod(uHud, q1, 0.0).r > 0.9) w1 *= 0.02;
    }
    // Lo que cae fuera de la pantalla no existe en ese frame
    if (any(lessThan(q0, vec2(0.0))) || any(greaterThan(q0, vec2(1.0)))) w0 = 0.0;
    if (any(lessThan(q1, vec2(0.0))) || any(greaterThan(q1, vec2(1.0)))) w1 = 0.0;

    if (w0 + w1 < 0.01) {
        fragColor = vec4(u, nearest);
        return;
    }
    if (e > 0.08) {
        // Las dos muestras no se parecen: mezclarlas daria imagen doble
        if (w0 * (1.0 - uT) >= w1 * uT) w1 = 0.0;
        else w0 = 0.0;
    }
    fragColor = vec4(u, w0, w1);
}
""";

    // ---- warp ----
    private static final String WARP = """
#version 300 es
// Arma el frame intermedio a resolucion completa.
precision highp float;
precision highp sampler2D;

uniform sampler2D uPrev;     // imagenes reales (ya escaladas si hay FSR)
uniform sampler2D uCur;
uniform sampler2D uMotion;   // salida de visibility.frag
uniform sampler2D uHud;
uniform vec2 uOut;
uniform vec2 uSrc;
uniform float uT;
out vec4 fragColor;

void main() {
    vec2 uv = gl_FragCoord.xy / uOut;
    vec4 m = textureLod(uMotion, uv, 0.0);
    vec2 u = m.xy / uSrc;
    float a = (1.0 - uT) * m.z;
    float b = uT * m.w;
    vec3 c = (textureLod(uPrev, uv - uT * u, 0.0).rgb * a
            + textureLod(uCur, uv + (1.0 - uT) * u, 0.0).rgb * b) / max(a + b, 1e-4);
    if (textureLod(uHud, uv, 0.0).r > 0.9) {
        vec3 p = textureLod(uPrev, uv, 0.0).rgb;
        vec3 n = textureLod(uCur, uv, 0.0).rgb;
        vec3 d = abs(p - n);
        if (max(d.r, max(d.g, d.b)) < 0.03) c = n;   // HUD: se copia tal cual
    }
    fragColor = vec4(c, 1.0);
}
""";
}
