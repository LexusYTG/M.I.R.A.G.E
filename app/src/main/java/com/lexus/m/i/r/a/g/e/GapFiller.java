package com.lexus.m.i.r.a.g.e;

import java.util.Arrays;

/**
 * Cuándo tiene que predecir GFFP para que la base de fotogramas no baje del objetivo.
 * No usa OpenGL ni Android: solo tiempos en ns.
 *
 * Con el juego por debajo del objetivo, reparte los que faltan dentro del intervalo típico. Si el
 * fotograma real se atrasa (caída o tirón), sigue al ritmo del objetivo hasta el horizonte.
 * Con el juego por encima del objetivo solo actúa cuando un hueco supera el periodo objetivo.
 */
final class GapFiller {
    static final long SECOND = 1_000_000_000L;

    private final long period;
    private final long[] gaps = new long[5], sorted = new long[5];
    private int nGaps;
    private long lastReal, lastDuplicate, typical; // typical = intervalo habitual del juego
    private int next = 1; // próximo hueco a predecir desde el último fotograma real

    GapFiller(int fps) {
        period = SECOND / fps;
    }

    /** Llegó un fotograma real distinto, producido en {@code time}. */
    void real(long time) {
        long gap = time - lastReal;
        if (lastReal != 0 && gap > 0) {
            if (gap < SECOND) {
                gaps[nGaps++ % gaps.length] = gap;
                int n = Math.min(nGaps, gaps.length);
                System.arraycopy(gaps, 0, sorted, 0, n);
                Arrays.sort(sorted, 0, n);
                typical = sorted[n / 2];
            } else {
                nGaps = 0; // pausa
            }
        }
        lastReal = time;
        lastDuplicate = 0;
        next = 1;
    }

    /** El juego entregó otra vez la misma imagen. */
    void duplicate(long time) {
        lastDuplicate = time;
    }

    void clear() {
        nGaps = 0;
        lastReal = 0;
    }

    /** Cuántos fotogramas faltan en cada intervalo del juego para llegar al objetivo. */
    int fill() {
        return (int) Math.max(0, Math.ceil(typical / (double) period - 0.1) - 1);
    }

    /** Hora nominal del hueco i-ésimo desde el último fotograma real. */
    private long slot(int i) {
        int fill = fill();
        long step = typical / (fill + 1);
        if (i <= fill) return lastReal + i * step;
        // Desde aquí se esperaba el real: recién falta una imagen si además se pasa del periodo objetivo
        return lastReal + Math.max(typical, fill * step + period) + (i - fill - 1) * period;
    }

    /** Más allá de esto la predicción ya es inventar: la imagen se deja quieta. */
    static final long HORIZON_NS = SECOND / 2;

    /** El juego sigue entregando imágenes pero hace rato que son la misma: la escena está quieta. */
    private boolean still() {
        return lastDuplicate > lastReal + typical * 3 / 2;
    }

    /** True si todavía puede tocar predecir algo. */
    boolean pending(long now) {
        return nGaps >= 2 && !still() && now - lastReal <= HORIZON_NS + period;
    }

    /** Hora del fotograma que ya toca predecir, o 0 si ninguno. */
    long due(long now) {
        if (nGaps < 2 || still()) return 0;
        // Si quedó atrás, saltear: nunca se emite una ráfaga de imágenes viejas
        while (slot(next) < now - period && slot(next) - lastReal <= HORIZON_NS) next++;
        long at = slot(next);
        if (at - lastReal > HORIZON_NS) return 0;
        // Donde se espera el real, darle un margen antes de reemplazarlo
        long margin = next > fill() ? Math.max(3_000_000L, Math.min(8_000_000L, typical / 8)) : 0;
        return now >= at + margin ? at : 0;
    }

    /** Ya se predijo (o se descartó) el que devolvió {@link #due}. */
    void done() {
        next++;
    }
}
