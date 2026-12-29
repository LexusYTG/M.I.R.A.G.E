package com.lexus.m.i.r.a.g.e;

/**
 * Recorrido reciente del dedo que puede mover la cámara. Lo escribe el hilo de la interfaz y lo lee
 * el hilo GL. Es solo una pista: sin datos, todas las velocidades dan cero.
 */
final class Finger {
    private static final int N = 256;
    private final long[] at = new long[N];
    private final float[] x = new float[N], y = new float[N]; // desplazamiento acumulado, en pantallas
    private int count;

    synchronized void move(long time, float dx, float dy) {
        int last = (count + N - 1) % N, i = count % N;
        float px = count == 0 ? 0 : x[last], py = count == 0 ? 0 : y[last];
        at[i] = time;
        x[i] = px + dx;
        y[i] = py + dy;
        count++;
    }

    /** Velocidad media entre dos instantes, en pantallas por segundo. */
    synchronized void velocity(long from, long to, float[] out) {
        out[0] = out[1] = 0;
        if (to <= from || count == 0) return;
        int a = index(from), b = index(to);
        float s = (to - from) / 1e9f;
        out[0] = ((b < 0 ? 0 : x[b]) - (a < 0 ? 0 : x[a])) / s;
        out[1] = ((b < 0 ? 0 : y[b]) - (a < 0 ? 0 : y[a])) / s;
    }

    /** La última muestra anterior a {@code time}; -1 si no hubo ninguna. */
    private int index(long time) {
        for (int k = count - 1; k >= Math.max(0, count - N); k--) {
            if (at[k % N] <= time) return k % N;
        }
        return count > N ? count % N : -1;
    }
}
