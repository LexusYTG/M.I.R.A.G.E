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
    /** La tabla más fina: 12x8 zonas, cada una con 4 velocidades de movimiento. */
    static final int COLS = 12, ROWS = 8, BINS = 4, FINE = COLS * ROWS * BINS;
    private static final int MAX_LEVEL = 3;
    /** Muestras con movimiento para pasar al nivel 2 (x4) y al 3 (x16). */
    private static final int[] GROW_AT = {2_000, 10_000};
    /** Hasta acá se promedia todo lo visto; después lo viejo se olvida muy de a poco. */
    private static final int MEMORY = 10_000;
    /** {ganancia, aceleración}. La primera es "no mover". Aceleración negativa = suavizar. */
    static final float[][] CANDIDATES = {
            {0, 0}, {0.5f, 0}, {0.8f, 0}, {1, 0}, {1.2f, 0}, {1, 0.5f}, {0.8f, 0.25f}, {1, -0.35f}};
    static final int N = CANDIDATES.length;
    /** Fotogramas reales con movimiento antes de empezar a predecir. */
    static final int TRAIN_SAMPLES = 150;
    /** Error de "no mover" (0..1) por debajo del cual una región está quieta y no enseña nada. */
    private static final float MOVING = 0.008f;
    private static final float FORGET = 0.97f;

    final float[] gain = new float[FINE], accel = new float[FINE]; // por celda del nivel actual
    private final float[] score = new float[FINE * N]; // error relativo a "no mover"
    private final int[] seen = new int[FINE];
    private final float[] sum = new float[FINE * N];
    private final int[] n = new int[FINE];
    private int samples, total, level;
    // Dedo -> cámara, con 0 y 1 intervalos de demora: {sff, sfc, scc} por eje
    private final float[] finger = new float[12];
    private final int[] fingerSamples = new int[2];

    GffpModel() {
        reset();
    }

    private void reset() {
        java.util.Arrays.fill(score, 0);
        java.util.Arrays.fill(seen, 0);
        java.util.Arrays.fill(finger, 0);
        java.util.Arrays.fill(fingerSamples, 0);
        samples = total = 0;
        level = 1;
        refit();
    }

    int progress() {
        return samples * 100 / TRAIN_SAMPLES;
    }

    private static int cells(int level) {
        return level == 1 ? 24 : level == 2 ? 24 * BINS : FINE;
    }

    /** La celda de ese nivel para la entrada i = (velocidad * ROWS + fila) * COLS + columna. */
    private static int cell(int i, int level) {
        if (level == MAX_LEVEL) return i;
        int region = i / COLS % ROWS / 2 * 6 + i % COLS / 2;
        return level == 1 ? region : region * BINS + i / (COLS * ROWS);
    }

    int cellOf(int i) {
        return cell(i, level);
    }

    /** e[i * N + c]: suma de errores (0..255) de la candidata c en la entrada i; k[i]: muestras. */
    boolean learn(float[] e, int[] k) {
        java.util.Arrays.fill(sum, 0);
        java.util.Arrays.fill(n, 0);
        for (int i = 0; i < FINE; i++) {
            int to = cell(i, level);
            n[to] += k[i];
            for (int c = 0; c < N; c++) sum[to * N + c] += e[i * N + c];
        }
        int moving = 0;
        for (int r = 0; r < cells(level); r++) {
            if (n[r] < 3) continue;
            float per = 1f / (n[r] * 255f * 4);
            float hold = sum[r * N] * per, low = hold, high = hold;
            for (int c = 1; c < N; c++) {
                low = Math.min(low, sum[r * N + c] * per);
                high = Math.max(high, sum[r * N + c] * per);
            }
            // Quieta, o todas las candidatas fallan igual (no había movimiento que seguir)
            if (hold < MOVING || high - low < MOVING / 4) continue;
            moving++;
            seen[r] = Math.min(seen[r] + 1, MEMORY);
            for (int c = 0; c < N; c++) {
                float v = Math.min(2, sum[r * N + c] * per / hold);
                score[r * N + c] += (v - score[r * N + c]) / seen[r];
            }
            fit(r);
        }
        // Con dos zonas alcanza: en un juego 2D puede moverse solo una parte de la pantalla
        if (moving < 2) return false;
        if (samples < TRAIN_SAMPLES) samples++;
        total = Math.min(total + 1, 1_000_000_000);
        if (level < MAX_LEVEL && total >= GROW_AT[level - 1]) grow();
        return true;
    }

    /** Cada celda nueva arranca con lo que sabía la madre, con poco peso para especializarse. */
    private void grow() {
        float[] s = score.clone();
        int[] k = seen.clone();
        for (int i = 0; i < FINE; i++) {
            int from = cell(i, level), to = cell(i, level + 1);
            System.arraycopy(s, from * N, score, to * N, N);
            seen[to] = Math.min(k[from], 20);
        }
        level++;
        refit();
    }

    private void refit() {
        java.util.Arrays.fill(gain, 1);
        java.util.Arrays.fill(accel, 0);
        for (int r = 0; r < cells(level); r++) if (seen[r] > 0) fit(r);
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
        StringBuilder s = new StringBuilder("2 ").append(level).append(' ').append(total).append(' ').append(samples);
        for (float v : finger) s.append(' ').append(v);
        for (int v : fingerSamples) s.append(' ').append(v);
        for (int r = 0; r < cells(level); r++) s.append(' ').append(seen[r]);
        for (int i = 0; i < cells(level) * N; i++) s.append(' ').append(score[i]);
        return s.toString();
    }

    /** Recupera un perfil (formato 1 o 2); si no se entiende, se empieza de cero y da false. */
    boolean load(String saved) {
        reset();
        if (saved == null) return false;
        String[] v = saved.split(" ");
        try {
            boolean old = v[0].equals("1");
            if (!old && !v[0].equals("2")) return false;
            int k = 1;
            if (!old) {
                level = Integer.parseInt(v[k++]);
                total = Integer.parseInt(v[k++]);
            }
            if (level < 1 || level > MAX_LEVEL
                    || v.length != (old ? 2 : 4) + finger.length + fingerSamples.length + cells(level) * (N + 1)) {
                throw new NumberFormatException();
            }
            samples = Integer.parseInt(v[k++]);
            for (int i = 0; i < finger.length; i++) finger[i] = Float.parseFloat(v[k++]);
            for (int i = 0; i < fingerSamples.length; i++) fingerSamples[i] = Integer.parseInt(v[k++]);
            for (int r = 0; r < cells(level); r++) seen[r] = Integer.parseInt(v[k++]);
            for (int i = 0; i < cells(level) * N; i++) score[i] = Float.parseFloat(v[k++]);
            if (old) { // solo recordaba unas 20 muestras: que pese eso
                total = samples;
                for (int r = 0; r < cells(level); r++) seen[r] = Math.min(seen[r], 20);
            }
            for (float x : finger) if (!Float.isFinite(x)) throw new NumberFormatException();
            for (float x : score) if (!Float.isFinite(x)) throw new NumberFormatException();
            refit();
            return true;
        } catch (NumberFormatException e) {
            reset();
            return false;
        }
    }

    private static final String HEADER = "MIRAGE-GFFP 1";

    /** El archivo que se exporta: cabecera, paquete del juego y perfil. */
    static String export(String game, String profile) {
        return HEADER + "\n" + game + "\n" + profile + "\n";
    }

    /** {paquete, perfil} de un archivo exportado, o null si no sirve. */
    static String[] parse(String file) {
        String[] l = file.trim().split("\\r?\\n");
        if (l.length != 3 || !l[0].equals(HEADER) || !l[1].matches("[A-Za-z0-9_.]+")
                || !new GffpModel().load(l[2])) return null;
        return new String[]{l[1], l[2]};
    }
}
