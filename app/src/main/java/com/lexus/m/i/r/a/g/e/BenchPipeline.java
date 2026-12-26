package com.lexus.m.i.r.a.g.e;

import android.opengl.GLES30;

/**
 * El mismo camino que recorre un frame en ScalerRenderer, sobre una escena sintética y fuera de
 * pantalla: copia, [SIFG], [EASU], [RCAS]. Solo GL; los tiempos los toma BenchActivity.
 * La escena se dibuja antes de medir, así no cuenta. Todo se libera al destruir el contexto.
 */
final class BenchPipeline {
    static final int NONE = 0, LITE = 1, V10 = 2, V11 = 3;
    private static final int SCENES = 12;

    private final int outW, outH;
    private final boolean easu, rcas;
    private final Gl.Target[] scene = new Gl.Target[SCENES];
    private final Gl.Target[] low = new Gl.Target[SIFG.SLOTS], full = new Gl.Target[SIFG.SLOTS];
    private final Gl.Target[] out = new Gl.Target[2];
    private Gl.Target easuOut;
    private final int pBlit;
    private int pEasu, pRcas;
    private Generator fg;
    private long n;
    private int next;

    BenchPipeline(int srcW, int srcH, int outW, int outH, boolean easu, boolean rcas, int mode) {
        this.outW = outW;
        this.outH = outH;
        this.easu = easu;
        this.rcas = rcas;
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        pBlit = Gl.program(BLIT);

        int pScene = Gl.program(SCENE);
        GLES30.glUseProgram(pScene);
        for (int i = 0; i < SCENES; i++) {
            scene[i] = target(srcW, srcH);
            Gl.pass(scene[i]);
            Gl.f2(pScene, "uSize", srcW, srcH);
            Gl.f1(pScene, "uFrame", i);
            Gl.draw();
        }
        for (int i = 0; i < out.length; i++) out[i] = target(outW, outH);
        for (int i = 0; i < (mode == NONE ? 1 : SIFG.SLOTS); i++) {
            low[i] = target(srcW, srcH);
            if (mode != NONE && (easu || rcas)) full[i] = target(outW, outH);
        }
        if (easu) {
            pEasu = Gl.program(Fsr.EASU);
            GLES30.glUseProgram(pEasu);
            float rx = (float) srcW / outW, ry = (float) srcH / outH; // como en ScalerRenderer
            GLES30.glUniform4f(GLES30.glGetUniformLocation(pEasu, "uMap"),
                    rx, ry, 0.5f * rx - 0.5f, 0.5f * ry - 0.5f);
            Gl.f2(pEasu, "uTexel", 1f / srcW, 1f / srcH);
            if (rcas) easuOut = target(outW, outH);
        }
        if (rcas) {
            pRcas = Gl.program(Fsr.RCAS);
            GLES30.glUseProgram(pRcas);
            Gl.f1(pRcas, "uSharp", (float) Math.pow(2, -0.25)); // la nitidez de ViewerActivity
        }
        if (mode == LITE || mode == V10) fg = new SIFG(srcW, srcH, false, mode == LITE);
        if (mode == V11) fg = new SIFG11(srcW, srcH);
    }

    private static Gl.Target target(int w, int h) {
        return Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
    }

    /** Procesa un frame del juego. Devuelve cuántas imágenes salieron (1, o 2 generando). */
    int frame() {
        // La escena va y vuelve, así nunca se repite un frame ni salta de golpe
        int at = (int) (n % (2 * SCENES - 2));
        Gl.Target game = scene[at < SCENES ? at : 2 * SCENES - 2 - at];
        int slot = fg == null ? 0 : (int) (n % SIFG.SLOTS);
        int prev = (slot + SIFG.SLOTS - 1) % SIFG.SLOTS;
        draw(pBlit, game.tex, low[slot].fbo, low[slot].w, low[slot].h); // la copia del frame
        if (fg == null) {
            filter(low[slot].tex, nextOutput());
            GLES30.glFlush();
            n++;
            return 1;
        }
        if (n > 1) fg.pollDiff(prev);
        fg.pyramid(slot, low[slot].tex);
        if (n > 0) fg.beginDiff(slot, prev);
        if (full[slot] != null) filter(low[slot].tex, full[slot].fbo);
        int images = 1;
        if (n > 0) {
            fg.estimate(prev, slot, low[prev].tex, low[slot].tex);
            fg.interpolate(0.5f, image(prev), image(slot), nextOutput(), outW, outH, false);
            GLES30.glFlush();
            images++;
        }
        draw(pBlit, image(slot), nextOutput(), outW, outH); // el frame real
        GLES30.glFlush();
        n++;
        return images;
    }

    private int image(int slot) {
        return full[slot] != null ? full[slot].tex : low[slot].tex;
    }

    /** Dos salidas alternadas, para que el driver no descarte una imagen que se pisa enseguida. */
    private int nextOutput() {
        next ^= 1;
        return out[next].fbo;
    }

    private void filter(int tex, int fbo) {
        if (easu && rcas) {
            draw(pEasu, tex, easuOut.fbo, outW, outH);
            draw(pRcas, easuOut.tex, fbo, outW, outH);
        } else {
            draw(easu ? pEasu : rcas ? pRcas : pBlit, tex, fbo, outW, outH);
        }
    }

    private static void draw(int program, int tex, int fbo, int w, int h) {
        Gl.pass(fbo, w, h);
        GLES30.glUseProgram(program);
        Gl.texture(0, tex);
        Gl.draw();
    }

    private static final String BLIT = """
#version 300 es
precision mediump float;
uniform mediump sampler2D uTex;
in highp vec2 vUv;
out vec4 fragColor;
void main() { fragColor = vec4(texture(uTex, vUv).rgb, 1.0); }
""";

    // Un "juego": cámara que panea, dos objetos que se mueven y una interfaz fija
    private static final String SCENE = """
#version 300 es
precision highp float;
uniform vec2 uSize;
uniform float uFrame;
out vec4 fragColor;

float hash(vec2 p) {
    vec3 q = fract(vec3(p.xyx) * 0.1031);
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}
float noise(vec2 p) {
    vec2 i = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(hash(i), hash(i + vec2(1, 0)), f.x), mix(hash(i + vec2(0, 1)), hash(i + vec2(1, 1)), f.x), f.y);
}
void main() {
    float unit = max(uSize.x, uSize.y);
    vec2 s = gl_FragCoord.xy / unit;
    vec2 w = s + vec2(0.01, 0.002) * uFrame;
    float n = 0.5 * noise(w * 9.0) + 0.3 * noise(w * 31.0) + 0.2 * noise(w * 127.0);
    vec3 c = n * vec3(0.8, 0.9, 0.7) + 0.25 * step(0.62, noise(floor(w * 24.0) * 0.7)) * vec3(0.9, 0.4, 0.2);
    vec2 size = uSize / unit;
    for (int i = 0; i < 2; i++) {
        vec2 at = size * vec2(0.25 + 0.4 * float(i), 0.6 - 0.2 * float(i)) + vec2(0.02, 0.006) * uFrame;
        if (distance(s, at) < 0.025) c = mod(floor((s.x - at.x) * 150.0) + floor((s.y - at.y) * 150.0), 2.0) < 1.0
                ? vec3(1.0, 0.85, 0.1) : vec3(0.1, 0.2, 0.8);
    }
    vec2 d = abs(gl_FragCoord.xy - uSize * 0.5);
    if ((d.x < 1.5 && d.y < 12.0) || (d.y < 1.5 && d.x < 12.0)) c = vec3(0.2, 1.0, 0.2);
    for (int i = 0; i < 2; i++) {
        float r = distance(s, size * vec2(0.1 + 0.8 * float(i), 0.18));
        if (r < 0.05) c = mix(c, vec3(1.0), r > 0.044 ? 0.6 : 0.25);
    }
    fragColor = vec4(c, 1.0);
}
""";
}
