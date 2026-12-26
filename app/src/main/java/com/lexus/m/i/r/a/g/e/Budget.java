package com.lexus.m.i.r.a.g.e;

/**
 * Regulador: con el tiempo de GPU medido decide la finura de la búsqueda, y con las imágenes que no
 * llegaron a salir decide el tope del multiplicador (un x2 parejo se ve mejor que un x3 que saltea).
 * Sin OpenGL ni Android.
 */
final class Budget {
    private final int maxMult;
    private int level = 2, cap;
    private double load;          // fracción del tiempo que la GPU pasa en SIFG
    private int heavy, light;     // ventanas seguidas por encima o por debajo
    private int clean;            // ventanas seguidas sin salteos

    Budget(int maxMult) {
        this.maxMult = maxMult;
        cap = maxMult;
    }

    /** Una ventana (unos 500 ms): ns de GPU usados por SIFG (-1 si no se pueden medir). */
    void window(long gpuNs, long windowNs, int due, int skipped) {
        if (gpuNs >= 0 && windowNs > 0) {
            load = gpuNs / (double) windowNs;
            heavy = load > 0.35 ? heavy + 1 : 0;
            light = load < 0.18 ? light + 1 : 0;
            if (heavy >= 3 && level > 0) {
                level--;
                heavy = 0;
            } else if (light >= 10 && level < 2) {
                level++;
                light = 0;
            }
        }
        if (due <= 0) return;
        if (skipped > due / 10) {
            clean = 0;
            if (level > 0 && gpuNs < 0) level--;
            else if (cap > 2) cap--;
        } else if (skipped == 0 && ++clean >= 20) {
            clean = 0;
            if (cap < maxMult) cap++;
            else if (gpuNs < 0 && level < 2) level++;
        }
    }

    int level() { return level; }
    int cap() { return cap; }
}
