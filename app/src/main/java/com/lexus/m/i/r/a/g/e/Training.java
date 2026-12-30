package com.lexus.m.i.r.a.g.e;

/**
 * Cuándo aprende GFFP. Primero espera (la carga del juego no enseña nada útil), por tiempo o hasta
 * que se toque el botón; después aprende hasta juntar las muestras y el tiempo con movimiento
 * pedidos. Sin OpenGL ni Android.
 */
final class Training {
    static final int WAITING = 0, LEARNING = 1, DONE = 2;
    /** Lo máximo que suma una muestra: una pausa no cuenta como tiempo aprendiendo. */
    private static final long MAX_STEP_NS = 500_000_000L;

    private final long delay, goal; // negativo: solo a mano
    private long first, last, learned;
    private int state = WAITING;

    Training(long delay, long goal, long learned, boolean done) {
        this.delay = delay;
        this.goal = goal;
        this.learned = learned;
        if (done) state = DONE;
    }

    int state() {
        return state;
    }

    long learned() {
        return learned;
    }

    /** Llegó un fotograma real: si venció la espera, se empieza. */
    void frame(long at) {
        if (state != WAITING) return;
        if (first == 0) first = at;
        if (delay >= 0 && at - first >= delay) start();
    }

    void start() {
        if (state == WAITING) state = LEARNING;
    }

    /** Cortar a mano. */
    void finish() {
        if (state == LEARNING) state = DONE;
    }

    /** Segundos que faltan para empezar solo, o -1 si hay que tocar el botón. */
    int secondsLeft(long now) {
        if (delay < 0) return -1;
        long left = first == 0 ? delay : delay - (now - first);
        return (int) Math.max(0, (left + 999_999_999L) / 1_000_000_000L);
    }

    /** Una muestra con movimiento; {@code samples}: porcentaje de las muestras mínimas. */
    void sample(long at, int samples) {
        if (state != LEARNING) return;
        if (last != 0) learned += Math.max(0, Math.min(MAX_STEP_NS, at - last));
        last = at;
        if (goal >= 0 && samples >= 100 && learned >= goal) state = DONE;
    }

    int progress(int samples) {
        long time = goal <= 0 ? 100 : Math.min(100, learned * 100 / goal);
        return (int) Math.min(samples, time);
    }
}
