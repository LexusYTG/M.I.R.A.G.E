package com.lexus.m.i.r.a.g.e;

import java.util.Arrays;

/**
 * Decide qué imagen toca en cada vsync. No usa OpenGL ni Android: solo tiempos en ns.
 *
 * Guarda los frames distintos del juego con la hora en que se produjeron y los reproduce con un
 * retraso chico: un "reloj de contenido" avanza junto con el vsync y cada imagen se interpola en el
 * instante exacto que marca. El reloj no salta hacia adelante (salvo pausas y cortes largos): las
 * diferencias de ritmo se absorben esperando, o acelerando como mucho un 10 %.
 */
final class Pacer {
    /** Un hueco mayor entre frames es una pausa: no se interpola a través de él. */
    static final long PAUSE_NS = 150_000_000L;

    private final int targetFps; // 0 = adaptativo
    private final int maxMult;   // tope del modo adaptativo

    // Frames en orden de llegada: slot donde está la imagen, hora y número correlativo
    private final int[] slots;
    private final long[] times, seqs;
    private int size;
    private long lastSeq;

    // Ritmo del juego
    private final long[] intervals = new long[8], sorted = new long[8];
    private int nIntervals;
    private long lastTime, period, periodHigh;
    private long average; // promedio largo, para no cambiar de modo por un par de frames raros

    // Ritmo de salida
    private boolean interpolating;
    private int mult = 1;
    private double step, credit; // imágenes por vsync, y las que ya toca presentar

    private long clock;
    private boolean running, flowing;
    private long slack, starved; // margen extra aprendido cuando un frame llega tarde

    // Solo para modelos que saben continuar el movimiento (hoy ninguno)
    private boolean extrapolate;
    private long span;    // duración del último par
    private long stalled; // cuánto hace que se está esperando el frame siguiente
    private int cap = Integer.MAX_VALUE; // tope de multiplicador puesto por el presupuesto de GPU

    // Salida sin atar al panel: el "vsync" que se recibe es el periodo de cada imagen de salida
    private boolean unbounded;

    void unbounded(boolean on) {
        unbounded = on;
    }

    Pacer(int capacity, int targetFps, int maxMult) {
        this.targetFps = targetFps;
        this.maxMult = maxMult;
        slots = new int[capacity];
        times = new long[capacity];
        seqs = new long[capacity];
    }

    // ---------------------------------------------------------------- frames del juego

    /** Entrega un frame distinto del anterior, producido en {@code time}. */
    void push(int slot, long time, long vsync) {
        if (size == slots.length) dropOldest();
        if (size > 0 && time <= times[size - 1]) time = times[size - 1] + 1_000_000L;
        long gap = time - lastTime;
        if (lastTime != 0 && gap > 0 && gap <= PAUSE_NS) {
            intervals[nIntervals++ % intervals.length] = gap;
            average += (gap - average) / Math.min(nIntervals, 32);
            // El reloj se quedó esperando este frame: desde ahora, un poco más de margen
            if (flowing && starved > 0 && gap < 2 * period) slack = Math.min(slack + starved, period / 2);
        }
        starved = stalled = 0;
        if (lastTime != 0 && gap > 0 && gap <= PAUSE_NS) span = gap;
        lastTime = time;
        slots[size] = slot;
        times[size] = time;
        seqs[size] = ++lastSeq;
        size++;
        plan(vsync);
        if (!interpolating) keepNewest();
    }

    /** Cuántas imágenes por segundo presentar y si hace falta generar. */
    private void plan(long vsync) {
        int n = Math.min(nIntervals, intervals.length);
        if (n < 2) return;
        System.arraycopy(intervals, 0, sorted, 0, n);
        Arrays.sort(sorted, 0, n);
        period = sorted[n / 2]; // la mediana ignora tirones sueltos
        periodHigh = Math.min(sorted[n - 1 - n / 8], period * 3 / 2);
        // Si el juego cambió de ritmo de verdad (menú -> partida), no esperar al promedio
        if (n == sorted.length && (sorted[0] * 2 > average * 3 || sorted[n - 1] * 3 < average * 2)) {
            average = period;
        }

        double panel = 1e9 / vsync;
        double fps;
        if (unbounded) {
            fps = panel; // una imagen por periodo; el periodo lo pone quien llama
            mult = 1;
        } else if (targetFps > 0) {
            // Objetivo: esos fps (o los del panel, si no llega), vaya a lo que vaya el juego
            fps = Math.min(targetFps, panel);
            if (cap < Integer.MAX_VALUE) fps = Math.min(fps, cap * 1e9 / average);
        } else {
            // Adaptativo: tantas veces el juego como entren en el panel, con histéresis
            double ratio = average / (double) vsync;
            int up = (int) Math.floor(ratio + 0.25), down = (int) Math.floor(ratio + 0.5);
            if (up > mult) mult = up;
            else if (down < mult) mult = down;
            mult = Math.max(2, Math.min(Math.min(maxMult, cap), mult)); // generar siempre
            fps = Math.min(mult * 1e9 / average, panel);
        }
        // Si el reparto es casi de 1 cada N vsyncs, usarlo exacto
        double every = panel / fps;
        step = Math.abs(every - Math.round(every)) < 0.06 ? 1.0 / Math.round(every) : 1 / every;

        if (!interpolating) { // un modo activo genera siempre: se arranca apenas se mide el ritmo
            interpolating = true;
            running = false;
            slack = 0;
            keepNewest();
        }
    }

    // ---------------------------------------------------------------- reloj

    /** Avanza un vsync. Devuelve true si en este toca presentar. Solo si {@link #interpolating()}. */
    boolean advance(long now, long delta, long vsync) {
        if (size == 0) return false;
        credit = Math.min(1.5, credit + step * Math.max(1, Math.round(delta / (double) vsync)));
        if (!running) {
            running = true;
            flowing = false;
            clock = times[0];
            credit = 1;
        } else {
            if (size > 1) flowing = true;
            long out = (long) (vsync / step); // cada cuánto sale una imagen
            // Retraso buscado: lo justo para que el frame siguiente ya esté cuando haga falta
            long delay = Math.min(PAUSE_NS, Math.max(0, periodHigh - out)
                    + (unbounded ? Math.max(vsync * 3 / 2, 10_000_000L) : vsync * 3 / 2) + slack);
            long next = clock + delta;
            long error = now - delay - next; // > 0: el reloj va atrasado
            if (error > Math.max(PAUSE_NS, 3 * period)) {
                next = now - delay; // quedó muy atrás (un corte largo): reengancharse
            } else if (Math.abs(error) > out / 2) {
                long excess = error - Long.signum(error) * (out / 2);
                next += Math.max(-delta / 10, Math.min(delta / 10, excess / 8));
            }
            long newest = times[size - 1];
            if (next > newest) { // el frame siguiente no llegó
                stalled += delta;
                // Se puede seguir un poco con la cámara; pasado eso, esperar sin saltar después
                long limit = newest + (extrapolate && flowing ? period * 35 / 100 : 0);
                if (next > limit) {
                    starved += Math.min(delta, next - limit);
                    next = limit;
                }
            }
            clock = Math.max(clock, next);
        }
        slack -= slack * delta / 4_000_000_000L;
        while (size > 1 && clock >= times[1]) dropOldest();
        // No interpolar a través de una pausa: se pasa directo al frame nuevo
        while (size > 1 && times[1] - times[0] > PAUSE_NS) {
            dropOldest();
            flowing = false;
        }
        return credit >= 0.99;
    }

    /** Posición entre el primer frame y el segundo: 0 = el primero, 1 = el segundo. */
    float phase() {
        if (size < 2) return 0;
        double t = (clock - times[0]) / (double) (times[1] - times[0]);
        double snap = unbounded ? 0.01 : 0.06; // con muchas imágenes por par, redondear las repite
        return t < snap ? 0 : t > 1 - snap ? 1 : (float) t;
    }

    /** Cuánto se pasó del último frame, en pares: 0 si no hay que extrapolar. */
    float ahead() {
        // Si la espera ya es de más de un frame, el juego paró: volver a la imagen real
        if (!extrapolate || size != 1 || span == 0 || clock <= times[0] || stalled > period) return 0;
        float a = (float) ((clock - times[0]) / (double) span);
        return a < 0.06f ? 0 : Math.min(a, 0.35f);
    }

    void extrapolation(boolean on) {
        extrapolate = on;
    }

    /** Tope de multiplicador: mejor un x2 parejo que un x3 que saltea. */
    void limit(int mult) {
        cap = mult;
    }

    /** Se presentó la imagen de este vsync. */
    void presented(long vsync) {
        credit = Math.max(0, credit - 1);
        if (size < 2 || unbounded && targetFps == 0) return;
        // Con un multiplicador entero, correr de a poco el reloj para que caigan los frames reales
        long span = times[1] - times[0];
        double perPair = span * step / vsync;
        long m = Math.round(perPair);
        if (m < 2 || Math.abs(perPair - m) > 0.15) return;
        double t = (clock - times[0]) / (double) span;
        double off = t - Math.round(t * m) / (double) m;
        clock = Math.min(times[size - 1], clock - (long) (off * span / 8));
    }

    // ---------------------------------------------------------------- cola

    void dropOldest() {
        if (size == 0) return;
        size--;
        System.arraycopy(slots, 1, slots, 0, size);
        System.arraycopy(times, 1, times, 0, size);
        System.arraycopy(seqs, 1, seqs, 0, size);
        if (size > 0 && clock < times[0]) clock = times[0];
    }

    private void keepNewest() {
        while (size > 1) dropOldest();
    }

    /** Olvida los frames guardados. El ritmo del juego ya medido se conserva. */
    void clear() {
        size = 0;
        lastTime = 0;
        interpolating = false;
        running = false;
        mult = 1;
        credit = 0;
        slack = starved = stalled = span = 0;
    }

    int size() { return size; }
    int slot(int i) { return slots[i]; }
    long seq(int i) { return seqs[i]; }
    int newestSlot() { return size == 0 ? -1 : slots[size - 1]; }
    boolean interpolating() { return interpolating; }
    int mult() { return mult; }

    boolean holds(int slot) {
        for (int i = 0; i < size; i++) if (slots[i] == slot) return true;
        return false;
    }
}
