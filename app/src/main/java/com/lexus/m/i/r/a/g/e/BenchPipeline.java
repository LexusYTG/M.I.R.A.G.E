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
    private Gl.Target mix; // generado, para la pantalla partida
    private final Gl.Target[] low = new Gl.Target[SIFG.SLOTS], full = new Gl.Target[SIFG.SLOTS];
    private Gl.Target easuOut;
    private final int pBlit;
    private int pEasu, pRcas;
    private Generator fg;
    private long n;

    BenchPipeline(int srcW, int srcH, int outW, int outH, boolean easu, boolean rcas, int mode) {
        this.outW = outW;
        this.outH = outH;
        this.easu = easu;
        this.rcas = rcas;
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        pBlit = Gl.program(BLIT);

        scene = new Scene3D(srcW, srcH);
        if (mode != NONE) mix = target(outW, outH);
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
        if (mode == MINI) fg = new SIFG(srcW, srcH, false, false, true);
    }

    private static Gl.Target target(int w, int h) {
        return Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
    }

    /**
     * Un frame del juego, presentado en pantalla. split: mitad izquierda sin generar y derecha
     * generando. Devuelve cuántas imágenes salieron (1, o 2 generando).
     */
    int frame(boolean split, Runnable present) {
        scene.render(n / 30f); // mismo movimiento por frame en todos los modos
        int slot = fg == null ? 0 : (int) (n % SIFG.SLOTS);
        int prev = (slot + SIFG.SLOTS - 1) % SIFG.SLOTS;
        draw(pBlit, scene.color.tex, low[slot].fbo, low[slot].w, low[slot].h); // la copia del frame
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
            fg.interpolate(0.5f, image(prev), image(slot), split ? mix.fbo : 0, outW, outH, false);
            if (split) halves(image(prev), mix.tex);
            present.run();
            images++;
        }
        if (split) halves(image(slot), image(slot)); // el frame real
        else draw(pBlit, image(slot), 0, outW, outH);
        present.run();
        n++;
        return images;
    }

    private int image(int slot) {
        return full[slot] != null ? full[slot].tex : low[slot].tex;
    }

    private void halves(int left, int right) {
        Gl.pass(0, outW, outH);
        GLES30.glUseProgram(pBlit);
        GLES30.glEnable(GLES30.GL_SCISSOR_TEST);
        GLES30.glScissor(0, 0, outW / 2 - 2, outH);
        Gl.texture(0, left);
        Gl.draw();
        GLES30.glScissor(outW / 2 + 2, 0, outW - outW / 2 - 2, outH);
        Gl.texture(0, right);
        Gl.draw();
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST);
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
