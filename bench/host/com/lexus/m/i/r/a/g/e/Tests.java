package com.lexus.m.i.r.a.g.e;

import android.opengl.GLES30;

/** Pruebas de ritmo, regulador, pista del dedo y del camino GL de 1.1. */
public final class Tests {
    static final long V = 8_333_333L, F = 33_333_333L; // panel 120 Hz, juego 30 fps

    static void check(boolean ok, String what) {
        System.out.println((ok ? "bien  " : "FALLA ") + what);
        if (!ok) failed = true;
    }

    static boolean failed;

    /** Juego a 30 fps; desde el frame 30 uno llega 25 ms tarde. Devuelve {máx. ahead, vsyncs quietos}. */
    static float[] late(boolean extrapolation) {
        Pacer p = new Pacer(4, 0, 4);
        p.extrapolation(extrapolation);
        float max = 0, frozen = 0;
        double last = -1;
        int next = 0;
        for (long now = 0; now < 40 * F; now += V) {
            long due = next * F + (next == 30 ? 25_000_000L : 0);
            if (now >= due) p.push(next++ % 4, due + 1, V);
            if (!p.interpolating() || !p.advance(now + 1, V, V)) continue;
            p.presented(V);
            double what = p.seq(0) + (p.ahead() > 0 ? p.ahead() : p.phase());
            if (next >= 29 && next <= 33) {
                max = Math.max(max, p.ahead());
                if (what == last) frozen++;
            }
            last = what;
        }
        return new float[]{max, frozen};
    }

    static void pacing() {
        float[] off = late(false), on = late(true);
        check(off[0] == 0, "sin extrapolación (1.0) nunca pasa del último frame");
        check(on[0] > 0.05f && on[0] <= 0.35f, "1.1 extrapola un poco con un frame tarde: " + on[0]);
        check(on[1] < off[1], "y queda menos tiempo quieto: " + (int) on[1] + " vs " + (int) off[1] + " vsyncs");
        Pacer p = new Pacer(4, 0, 4);
        p.limit(2);
        for (int i = 0; i < 40; i++) p.push(i % 4, i * F + 1, V);
        check(p.mult() == 2, "tope de multiplicador: x" + p.mult());
    }

    static void budget() {
        Budget b = new Budget(4);
        for (int i = 0; i < 3; i++) b.window(250_000_000L, 500_000_000L, 60, 0);
        check(b.level() == 1, "GPU cara: baja la finura");
        for (int i = 0; i < 10; i++) b.window(40_000_000L, 500_000_000L, 60, 0);
        check(b.level() == 2, "GPU holgada: la recupera");
        b.window(-1, 500_000_000L, 60, 20);
        check(b.cap() == 4 && b.level() == 1, "salteos sin medidor: primero finura");
        b.window(-1, 500_000_000L, 60, 20);
        b.window(-1, 500_000_000L, 60, 20);
        check(b.cap() == 3, "salteos que siguen: baja el multiplicador a x" + b.cap());
    }

    static void finger() {
        Hint h = new Hint();
        java.util.Random r = new java.util.Random(1);
        float[] moves = new float[200];
        for (int i = 0; i < 200; i++) {
            moves[i] = r.nextFloat() * 40 - 20;
            h.push(moves[i], 0);
            if (i > 3) h.learn(-2.5f * moves[i - 2], 0, 1); // par anterior, con 1 de demora
        }
        h.push(10, 0);
        float want = -2.5f * moves[199];
        check(Math.abs(h.predict(0) - want) < 1, "pista del dedo: ganancia y demora (" + h.predict(0) + " / " + want + ")");
        check(h.predict(1) == 0, "sin movimiento en Y no propone nada");
    }

    /** Fondo de ruido con un borde fuerte, desplazado dx; y un contador que puede cambiar. */
    static byte[] image(int w, int h, int dx, int counter) {
        byte[] out = new byte[w * h * 4];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int u = (x + dx) / 6, v = y / 6;
                int c = (u * 7349 ^ v * 1931 ^ u * v * 31) & 255;
                if (x >= 20 && x < 120 && y >= 20 && y < 40) c = ((x / 5 + y / 5) & 1) == 0 ? 255 : 0;
                // Un contador: trazos finos cuyo brillo cambia, como un número animado
                if (x >= 130 && x < 146 && y >= 20 && y < 40) c = (x / 2 & 1) == 0 ? counter : 0;
                int i = (y * w + x) * 4;
                out[i] = out[i + 1] = out[i + 2] = (byte) c;
                out[i + 3] = -1;
            }
        }
        return out;
    }

    static int diff(Generator fg, int slot, int ref) {
        fg.beginDiff(slot, ref);
        int r;
        while ((r = fg.pollDiff(slot)) < 0) Thread.onSpinWait();
        return r;
    }

    static void gl(int w, int h) {
        SIFG11 fg = new SIFG11(w, h);
        Gl.Target[] low = new Gl.Target[4];
        for (int i = 0; i < 4; i++) low[i] = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        Gl.Target out = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        long t0 = System.nanoTime();
        for (int f = 0; f < 8; f++) {
            int s = f % 4, p = (f + 3) % 4;
            Bench.upload(low[s].tex, w, h, image(w, h, f * 14, 255));
            fg.pyramid(s, low[s].tex);
            if (f > 0) fg.estimate(p, s, low[p].tex, low[s].tex);
        }
        Bench.upload(low[0].tex, w, h, image(w, h, 98, 205)); // igual que el último salvo el contador
        fg.pyramid(0, low[0].tex);
        check(diff(fg, 0, 3) == 1, w + "x" + h + ": si solo cambió la interfaz, el frame es repetido");
        Bench.upload(low[1].tex, w, h, image(w, h, 112, 255));
        fg.pyramid(1, low[1].tex);
        check(diff(fg, 1, 3) == 0, "y si se movió el fondo, es nuevo");
        for (int level = 0; level <= 2; level++) {
            fg.quality(level);
            fg.estimate(3, 1, low[3].tex, low[1].tex);
            fg.interpolate(0.5f, low[3].tex, low[1].tex, out.fbo, w, h, level == 1);
        }
        byte[] px = new byte[w * h * 4], cur = image(w, h, 112, 255), ahead = image(w, h, 115, 255);
        fg.extrapolate(0.25f, low[1].tex, out.fbo, w, h, false);
        Bench.read(out.fbo, w, h, px);
        check(error(px, ahead, w, h) < 0.6 * error(cur, ahead, w, h), "la extrapolación continúa el paneo");
        int hud = 0;
        for (int y = 22; y < 38; y++) for (int x = 22; x < 118; x++) {
            int i = (y * w + x) * 4;
            if (Math.abs((px[i] & 255) - (cur[i] & 255)) > 8) hud++;
        }
        check(hud < 80, "sin mover la interfaz (" + hud + " px distintos)");
        fg.takeGpuNs();
        int e = Bench.glError();
        check(e == 0, "sin errores de GL (0x" + Integer.toHexString(e) + "), " + (System.nanoTime() - t0) / 1_000_000 + " ms");
    }

    static double error(byte[] a, byte[] b, int w, int h) {
        long sum = 0;
        for (int y = 60; y < h - 10; y++) for (int x = 20; x < w - 20; x++) {
            int i = (y * w + x) * 4;
            sum += Math.abs((a[i] & 255) - (b[i] & 255));
        }
        return sum;
    }

    /** El camino del benchmark de la app: cada modo con cada filtro. */
    static void benchmark() {
        for (int f = 0; f < 4; f++) {
            boolean easu = f >= 2, rcas = (f & 1) == 1;
            for (int mode = 0; mode < 4; mode++) {
                BenchPipeline p = new BenchPipeline(448, 202, easu ? 640 : 448, easu ? 288 : 202, easu, false, rcas, mode);
                int images = 0;
                for (int i = 0; i < 30; i++) images += p.frame();
                GLES30.glFinish();
                int e = Bench.glError();
                check(e == 0 && images == (mode == 0 ? 30 : 59), "benchmark modo " + mode + (easu ? " EASU" : " bilineal")
                        + (rcas ? "+RCAS" : "") + ": " + images + " imágenes, GL 0x" + Integer.toHexString(e));
            }
        }
    }

    public static void main(String[] args) {
        System.loadLibrary("sifgbench");
        pacing();
        budget();
        finger();
        if (!Bench.context()) throw new IllegalStateException("sin contexto OpenGL ES 3.1");
        gl(640, 288);
        gl(756, 342);
        benchmark();
        System.exit(failed ? 1 : 0);
    }
}
