package com.lexus.m.i.r.a.g.e;

/**
 * Lo que GFFP aprende de un juego. Sin OpenGL ni Android.
 *
 * La pantalla se divide en 6x4 regiones. Cada vez que llega un fotograma real, se mide cuánto se
 * habría equivocado cada candidata (ganancia y aceleración del movimiento) al predecirlo; cada región
 * se queda con una mezcla de las que mejor aciertan. Así aprende solo que el HUD no se mueve, que el
 * personaje se mueve distinto del fondo o que la cámara frena. Aparte aprende cuánto mueve la cámara
 * el dedo; si no se puede leer el dedo, ese término queda en cero.
 */
final class GffpModel {
    static final int COLS = 6, ROWS = 4, REGIONS = COLS * ROWS;
    /** {ganancia, aceleración}. La primera es "no mover". Aceleración negativa = suavizar. */
    static final float[][] CANDIDATES = {
            {0, 0}, {0.5f, 0}, {0.8f, 0}, {1, 0}, {1.2f, 0}, {1, 0.5f}, {0.8f, 0.25f}, {1, -0.35f}};
    static final int N = CANDIDATES.length;
    /** Fotogramas reales con movimiento antes de empezar a predecir. */
    static final int TRAIN_SAMPLES = 150;
    /** Error de "no mover" (0..1) por debajo del cual una región está quieta y no enseña nada. */
    private static final float MOVING = 0.008f;
    private static final float FORGET = 0.97f;

    final float[] gain = new float[REGIONS], accel = new float[REGIONS];
    private final float[] score = new float[REGIONS * N]; // error relativo a "no mover"
    private final int[] seen = new int[REGIONS];
    private int samples;
    // Dedo -> cámara, con 0 y 1 intervalos de demora: {sff, sfc, scc} por eje
    private final float[] finger = new float[12];
    private final int[] fingerSamples = new int[2];

    GffpModel() {
        reset();
    }

    private void reset() {
        java.util.Arrays.fill(gain, 1);
        java.util.Arrays.fill(accel, 0);
        java.util.Arrays.fill(score, 0);
        java.util.Arrays.fill(seen, 0);
        java.util.Arrays.fill(finger, 0);
        java.util.Arrays.fill(fingerSamples, 0);
        samples = 0;
    }

    boolean training() {
        return samples < TRAIN_SAMPLES;
    }

    int progress() {
        return samples * 100 / TRAIN_SAMPLES;
    }

    /** error[r * N + c]: error medio (0..1) al predecir la región r con la candidata c. */
    void learn(float[] error) {
        int moving = 0;
        for (int r = 0; r < REGIONS; r++) {
            float hold = error[r * N], low = hold, high = hold;
            for (int c = 1; c < N; c++) {
                low = Math.min(low, error[r * N + c]);
                high = Math.max(high, error[r * N + c]);
            }
            // Quieta, o todas las candidatas fallan igual (no había movimiento que seguir)
            if (hold < MOVING || high - low < MOVING / 4) continue;
            moving++;
            seen[r] = Math.min(seen[r] + 1, 1000);
            float rate = Math.max(0.05f, 1f / seen[r]);
            for (int c = 0; c < N; c++) {
                float v = Math.min(2, error[r * N + c] / hold);
                score[r * N + c] += (v - score[r * N + c]) * rate;
            }
            fit(r);
        }
        // Con dos regiones alcanza: en un juego 2D puede moverse solo una parte de la pantalla
        if (moving >= 2 && samples < TRAIN_SAMPLES) samples++;
    }

    private void fit(int r) {
        float best = score[r * N];
        for (int c = 1; c < N; c++) best = Math.min(best, score[r * N + c]);
        double total = 0, g = 0, a = 0;
        for (int c = 0; c < N; c++) {
            double w = Math.exp((best - score[r * N + c]) / 0.03);
            total += w;
            g += w * CANDIDATES[c][0];
            a += w * CANDIDATES[c][1];
        }
        gain[r] = (float) (g / total);
        accel[r] = (float) (a / total);
    }

    /** Un par (velocidad del dedo, velocidad de la imagen), ambas en pantallas por segundo. */
    void learnFinger(int lag, float fx, float fy, float cx, float cy) {
        if (Math.abs(fx) + Math.abs(fy) < 0.05f) return; // sin dedo no hay nada que aprender
        fingerSamples[lag] = Math.min(fingerSamples[lag] + 1, 1000);
        for (int axis = 0; axis < 2; axis++) {
            float f = axis == 0 ? fx : fy, c = axis == 0 ? cx : cy;
            int i = lag * 6 + axis * 3;
            finger[i] = finger[i] * FORGET + f * f;
            finger[i + 1] = finger[i + 1] * FORGET + f * c;
            finger[i + 2] = finger[i + 2] * FORGET + c * c;
        }
    }

    private float confidence(int lag, int axis) {
        int i = lag * 6 + axis * 3;
        float d = finger[i] * finger[i + 2];
        return fingerSamples[lag] < 12 || d < 1e-9f ? 0 : finger[i + 1] * finger[i + 1] / d;
    }

    /** La demora (0 o 1 intervalos) con la que el dedo explica mejor la cámara. */
    int fingerLag() {
        return confidence(1, 0) + confidence(1, 1) > confidence(0, 0) + confidence(0, 1) ? 1 : 0;
    }

    /** Cuánto mueve la imagen el dedo en ese eje; 0 si no está claro que la mueva. */
    float fingerGain(int lag, int axis) {
        float trust = Math.min(1, (confidence(lag, axis) - 0.35f) / 0.3f);
        if (trust <= 0) return 0;
        int i = lag * 6 + axis * 3;
        return trust * finger[i + 1] / finger[i];
    }

    String serialize() {
        StringBuilder s = new StringBuilder("1 ").append(samples);
        for (float v : finger) s.append(' ').append(v);
        for (int v : fingerSamples) s.append(' ').append(v);
        for (int v : seen) s.append(' ').append(v);
        for (float v : score) s.append(' ').append(v);
        return s.toString();
    }

    /** Recupera un perfil guardado; si no se entiende, se empieza de cero. */
    void load(String saved) {
        reset();
        if (saved == null) return;
        String[] v = saved.split(" ");
        if (v.length != 2 + finger.length + fingerSamples.length + REGIONS + REGIONS * N || !v[0].equals("1")) return;
        try {
            int k = 1;
            samples = Integer.parseInt(v[k++]);
            for (int i = 0; i < finger.length; i++) finger[i] = Float.parseFloat(v[k++]);
            for (int i = 0; i < fingerSamples.length; i++) fingerSamples[i] = Integer.parseInt(v[k++]);
            for (int i = 0; i < REGIONS; i++) seen[i] = Integer.parseInt(v[k++]);
            for (int i = 0; i < score.length; i++) score[i] = Float.parseFloat(v[k++]);
            for (int r = 0; r < REGIONS; r++) if (seen[r] > 0) fit(r);
        } catch (NumberFormatException e) {
            reset();
        }
    }
}
