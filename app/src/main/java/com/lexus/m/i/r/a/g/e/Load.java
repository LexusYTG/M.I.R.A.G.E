package com.lexus.m.i.r.a.g.e;

import android.opengl.GLES30;
import android.os.Debug;
import android.os.Process;

/**
 * Carga durante una pasada: CPU y RAM del proceso, y tiempo de GPU de lo que quede entre
 * {@link #begin} y {@link #end}, estimado esperando a la GPU con un fence. Se usa en el hilo GL.
 */
final class Load {
    private final Debug.MemoryInfo memory = new Debug.MemoryInfo();
    private final long wall = System.nanoTime(), cpu = Process.getElapsedCpuTime();
    private long gpuNs, began, sampled, sumKb, samples, peakKb;

    Load() {
        sample();
    }

    void begin() {
        await();
        began = System.nanoTime();
    }

    void end() {
        await();
        gpuNs += System.nanoTime() - began;
    }

    /** Espera a la GPU con plazo: si no responde, la pasada falla en vez de colgar la prueba. */
    private static void await() {
        long fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        int state = GLES30.glClientWaitSync(fence, GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 2_000_000_000L);
        GLES30.glDeleteSync(fence);
        if (state == GLES30.GL_TIMEOUT_EXPIRED || state == GLES30.GL_WAIT_FAILED) {
            throw new RuntimeException("GPU timeout");
        }
    }

    /** RAM total del proceso (PSS), como mucho una vez por segundo: leerla cuesta. */
    void sample() {
        long now = System.nanoTime();
        if (samples > 0 && now - sampled < 1_000_000_000L) return;
        sampled = now;
        Debug.getMemoryInfo(memory);
        long kb = memory.getTotalPss();
        sumKb += kb;
        samples++;
        peakKb = Math.max(peakKb, kb);
    }

    /** Porcentaje de todos los núcleos usado por el proceso. */
    double cpu() {
        double ms = (System.nanoTime() - wall) / 1e6;
        return 100.0 * (Process.getElapsedCpuTime() - cpu) / (ms * Runtime.getRuntime().availableProcessors());
    }

    double gpu(long elapsedNs) {
        return Math.min(100, 100.0 * gpuNs / elapsedNs);
    }

    long peakMb() {
        return peakKb / 1024;
    }

    long averageMb() {
        return sumKb / samples / 1024;
    }
}
