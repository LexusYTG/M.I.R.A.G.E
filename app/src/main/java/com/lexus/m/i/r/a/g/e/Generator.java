package com.lexus.m.i.r.a.g.e;

/** Lo que el renderer le pide a un modelo de generación. Todo corre en el hilo GL. */
interface Generator {
    void pyramid(int slot, int color);

    void beginDiff(int slot, int reference);

    /** -1 la GPU no terminó, 0 imagen nueva, 1 repetida. */
    int pollDiff(int slot);

    void estimate(int prev, int cur, int prevColor, int curColor);

    void reset();

    void interpolate(float t, int prevImage, int curImage, int fbo, int w, int h, boolean older);

    /** True si sabe continuar el movimiento cuando el frame siguiente se atrasa. */
    default boolean extrapolates() { return false; }

    /** Continúa {@code alpha} pares más allá del frame actual. */
    default void extrapolate(float alpha, int curImage, int fbo, int w, int h, boolean older) { }

}
