package com.lexus.m.i.r.a.g.e;

/**
 * La pista del dedo (experimental): aprende cuántos píxeles de cámara produce cada píxel de arrastre
 * y con cuántos pares de demora. Solo propone un candidato a la búsqueda. Sin OpenGL ni Android.
 */
final class Hint {
    private static final int LAGS = 4;
    private final float[] fx = new float[LAGS], fy = new float[LAGS]; // [0] = par más nuevo
    // Sumas olvidadizas por demora y eje: cámara·dedo, dedo², cámara²
    private final double[][] cf = new double[LAGS][2], ff = new double[LAGS][2], cc = new double[LAGS][2];

    void push(float dx, float dy) {
        System.arraycopy(fx, 0, fx, 1, LAGS - 1);
        System.arraycopy(fy, 0, fy, 1, LAGS - 1);
        fx[0] = dx;
        fy[0] = dy;
    }

    /** Cámara medida para un par que se estimó {@code age} pares antes del último {@link #push}. */
    void learn(float camX, float camY, int age) {
        for (int lag = 0; lag + age < LAGS; lag++) {
            for (int a = 0; a < 2; a++) {
                double c = a == 0 ? camX : camY, f = a == 0 ? fx[lag + age] : fy[lag + age];
                cf[lag][a] = 0.97 * cf[lag][a] + c * f;
                ff[lag][a] = 0.97 * ff[lag][a] + f * f;
                cc[lag][a] = 0.97 * cc[lag][a] + c * c;
            }
        }
    }

    /** Movimiento de cámara esperado para el último par. Cero si todavía no hay una relación clara. */
    float predict(int axis) {
        int best = -1;
        double score = 0.6; // correlación² mínima para animarse
        for (int lag = 0; lag < LAGS; lag++) {
            double den = ff[lag][axis] * cc[lag][axis];
            if (ff[lag][axis] < 400 || den <= 0) continue;
            double r2 = cf[lag][axis] * cf[lag][axis] / den;
            if (r2 > score) {
                score = r2;
                best = lag;
            }
        }
        if (best < 0) return 0;
        return (float) (cf[best][axis] / ff[best][axis]) * (axis == 0 ? fx[best] : fy[best]);
    }
}
