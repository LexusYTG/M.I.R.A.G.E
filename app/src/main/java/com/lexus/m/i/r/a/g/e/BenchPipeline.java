package com.lexus.m.i.r.a.g.e;

import android.opengl.GLES30;

/**
 * El mismo camino que recorre un frame en ScalerRenderer, sobre una escena 3D que se dibuja en
 * cada frame del juego: copia, [SIFG], [EASU], [RCAS]. Solo GL; los tiempos los toma BenchActivity.
 * La escena cuenta en el tiempo, como un juego de verdad. Todo se libera al destruir el contexto.
 */
final class BenchPipeline {
    static final int NONE = 0, LITE = 1, V10 = 2, MINI = 3;
    private final int outW, outH;
    private final boolean easu, rcas;
    private final Scene3D scene;
    private final Gl.Target[] low = new Gl.Target[SIFG.SLOTS], full = new Gl.Target[SIFG.SLOTS];
    private Gl.Target easuOut;
    private final int pBlit;
    private int pEasu, pRcas;
    private Generator fg;
    int mult = 2; // imágenes por cada frame del juego: 1 real y mult-1 generadas
    private long n;

    BenchPipeline(int srcW, int srcH, int outW, int outH, boolean easu, boolean nearest, boolean rcas, int mode) {
        this.outW = outW;
        this.outH = outH;
        this.easu = easu || nearest; // como en el visor: ambos son un paso de reescalado
        this.rcas = rcas;
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        pBlit = Gl.program(BLIT);

        scene = new Scene3D(srcW, srcH);
        for (int i = 0; i < (mode == NONE ? 1 : SIFG.SLOTS); i++) {
            low[i] = target(srcW, srcH);
            if (mode != NONE && (this.easu || rcas)) full[i] = target(outW, outH);
        }
        if (this.easu) {
            pEasu = Gl.program(nearest ? Gl.FS_NEAREST : Fsr.EASU);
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
        if (mode == MINI) fg = new SIFG(srcW, srcH, false, false, true);
    }

    private static Gl.Target target(int w, int h) {
        return Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
    }

    /** Donde tiene que quedar la próxima imagen base antes de {@link #emit}. */
    Gl.Target next() {
        return low[fg == null ? 0 : (int) (n % SIFG.SLOTS)];
    }

    /** Un frame del juego en el instante {@code time} del recorrido, copiado a {@code out}. */
    void game(float time, Gl.Target out) {
        scene.render(time);
        draw(pBlit, scene.color.tex, out.fbo, out.w, out.h); // la copia del frame
    }

    int frame(Runnable present) {
        return frame(n / 30f, present);
    }

    /** Un frame del juego, presentado en pantalla. Devuelve cuántas imágenes salieron. */
    int frame(float time, Runnable present) {
        game(time, next());
        return emit(present);
    }

    /** Presenta lo que haya en {@link #next}: tal cual, o interpolando desde la imagen anterior. */
    int emit(Runnable present) {
        int slot = fg == null ? 0 : (int) (n % SIFG.SLOTS);
        int prev = (slot + SIFG.SLOTS - 1) % SIFG.SLOTS;
        if (fg == null) {
            filter(low[slot].tex, 0);
            present.run();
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
            for (int k = 1; k < mult; k++) { // el movimiento se estima una vez; cada imagen solo se arma
                fg.interpolate(k / (float) mult, image(prev), image(slot), 0, outW, outH, false);
                present.run();
                images++;
            }
        }
        draw(pBlit, image(slot), 0, outW, outH);
        present.run();
        n++;
        return images;
    }

    private int image(int slot) {
        return full[slot] != null ? full[slot].tex : low[slot].tex;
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
}
