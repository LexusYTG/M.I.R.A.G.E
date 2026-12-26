package com.lexus.m.i.r.a.g.e;

import android.opengl.GLES30;

import java.io.*;
import java.nio.file.*;

/**
 * Banco de pruebas en la PC: corre los SIFG reales sobre Mesa.
 * Entrada: líneas "modelo ancho alto t entrada.rgba salida.rgba" (entrada = frames seguidos).
 * Se estima cada par en orden y se genera el instante t del último.
 */
public final class Bench {
    static native boolean context();
    static native int glError();
    static native void upload(int tex, int w, int h, byte[] rgba);
    static native void read(int fbo, int w, int h, byte[] rgba);

    static native void readf(int fbo, int w, int h, float[] rgba);

    /** Con SIFG_DUMP=carpeta, guarda las texturas internas de 1.1 para depurar. */
    private static void dump(Object fg, String dir) throws IOException {
        for (String name : fg instanceof SIFG11
                ? new String[]{"camera", "conf", "selected", "motion", "projected", "wide", "hudMask"}
                : new String[]{"motion"}) {
            try {
                var f = fg.getClass().getDeclaredField(name);
                f.setAccessible(true);
                Object v = f.get(fg);
                Gl.Target tg;
                if (v instanceof Gl.Target[] arr) {
                    var s = fg.getClass().getDeclaredField(name.equals("hudMask") ? "hudSet" : "set");
                    s.setAccessible(true);
                    tg = arr[name.equals("wide") ? 0 : s.getInt(fg)];
                } else tg = (Gl.Target) v;
                float[] px = new float[tg.w * tg.h * 4];
                if (name.equals("conf") || name.equals("hudMask")) {
                    byte[] b = new byte[px.length];
                    read(tg.fbo, tg.w, tg.h, b);
                    for (int i = 0; i < b.length; i++) px[i] = (b[i] & 0xFF) / 255f;
                } else readf(tg.fbo, tg.w, tg.h, px);
                var bb = java.nio.ByteBuffer.allocate(px.length * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                bb.asFloatBuffer().put(px);
                Files.write(Path.of(dir, name + "_" + tg.w + "x" + tg.h), bb.array());
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    public static void main(String[] args) throws IOException {
        System.loadLibrary("sifgbench");
        if (!context()) throw new IllegalStateException("sin contexto OpenGL ES 3.1");
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        String line, key = "";
        Generator fg = null;
        Gl.Target[] low = new Gl.Target[SIFG.SLOTS];
        Gl.Target out = null;
        while ((line = in.readLine()) != null) {
            String[] a = line.split(" ");
            int w = Integer.parseInt(a[1]), h = Integer.parseInt(a[2]);
            float t = Float.parseFloat(a[3]);
            String k = a[0] + " " + w + " " + h;
            if (!k.equals(key)) {
                key = k;
                fg = a[0].equals("10") ? new SIFG(w, h, false, false) : new SIFG11(w, h);
                for (int i = 0; i < low.length; i++) low[i] = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
                out = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
            }
            if (fg instanceof SIFG11 s) s.forgetHud(); else fg.reset();
            byte[] all = Files.readAllBytes(Path.of(a[4]));
            byte[] one = new byte[w * h * 4];
            int n = all.length / one.length, prev = -1;
            for (int f = 0; f < n; f++) {
                int slot = f % SIFG.SLOTS;
                System.arraycopy(all, f * one.length, one, 0, one.length);
                upload(low[slot].tex, w, h, one);
                fg.pyramid(slot, low[slot].tex);
                if (prev >= 0) fg.estimate(prev, slot, low[prev].tex, low[slot].tex);
                prev = slot;
            }
            int cur = (n - 1) % SIFG.SLOTS, before = (n - 2) % SIFG.SLOTS;
            if (t <= 1) fg.interpolate(t, low[before].tex, low[cur].tex, out.fbo, w, h, false);
            else fg.extrapolate(t - 1, low[cur].tex, out.fbo, w, h, false);
            String dir = System.getenv("SIFG_DUMP");
            if (dir != null) dump(fg, dir);
            read(out.fbo, w, h, one);
            Files.write(Path.of(a[5]), one);
            System.out.println("ok");
            System.out.flush();
        }
    }
}
