package com.lexus.m.i.r.a.g.e;

import android.content.res.AssetManager;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES30;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.util.Log;
import android.view.Choreographer;
import android.view.Surface;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Pipeline: pantalla virtual (SurfaceTexture OES) -> textura baja -> [EASU] -> [RCAS] -> pantalla,
 * con fotogramas intermedios opcionales (ver SIFG; el ritmo lo decide Pacer). Usa un hilo EGL propio.
 *
 * Para que presentar no sea nunca el cuello de botella:
 * - no se espera a la GPU: comparaciones e imágenes en vuelo se consultan sin bloquear;
 * - FSR se hace una vez por frame del juego, así cada imagen presentada cuesta una sola pasada;
 * - como mucho una imagen por vsync y dos en vuelo: si la GPU no llega, se saltea, no se encola.
 *
 * EASU y RCAS son los shaders oficiales de AMD FidelityFX FSR 1 (MIT), tomados de
 * assets/ffx_a.h y assets/ffx_fsr1.h sin modificar. Requiere OpenGL ES 3.1+ (textureGather).
 */
final class ScalerRenderer implements SurfaceTexture.OnFrameAvailableListener, Choreographer.FrameCallback {

    /** Se llama desde el hilo GL. */
    interface Callback {
        void onSourceSurface(Surface s);
        void onFilterError(String log);
        void onStats(String text);
    }

    static final int MODE_BILINEAR = 0, MODE_EASU = 1, MODE_EASU_RCAS = 2;

    private static final String TAG = "MIRAGE";
    private static final long STATS_NS = 500_000_000L;
    /** Si la GPU no contesta en este tiempo, se deja de esperar esa respuesta. */
    private static final long GIVE_UP_NS = 100_000_000L;
    private static final int SLOTS = SIFG.SLOTS;

    private final AssetManager assets;
    private final int srcW, srcH;
    private final float sharpStops;
    private final boolean generate, highQuality, showStats;
    private final int targetFps; // 0 = adaptativo
    private final Callback cb;
    private final HandlerThread thread = new HandlerThread("gamescaler-gl", Process.THREAD_PRIORITY_DISPLAY);
    private Handler handler;
    private final Runnable consume = this::consumeFrame;
    private final float[] stm = new float[16];
    private int mode;
    private SIFG fg;
    private final Pacer pacer;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLConfig config;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface offscreen = EGL14.EGL_NO_SURFACE, window = EGL14.EGL_NO_SURFACE;

    private SurfaceTexture st;
    private Surface input;
    private int oesTex, pCopy, pBlit, pEasu, pRcas, uSt;
    private final Gl.Target[] low = new Gl.Target[SLOTS];  // copia del juego, a resolución de origen
    private final Gl.Target[] full = new Gl.Target[SLOTS]; // ya filtrada, a resolución de pantalla
    private Gl.Target easuOut;                             // paso previo a RCAS
    private int outW, outH;

    // Frames del juego
    private int pending;
    private long arrival;
    private boolean hasImage;
    private final boolean[] ready = new boolean[SLOTS];    // full[i] está al día
    private final boolean[] checking = new boolean[SLOTS]; // esperando saber si es repetido
    private final boolean[] compared = new boolean[SLOTS];
    private final long[] stamp = new long[SLOTS], asked = new long[SLOTS];
    private final int[] checks = new int[SLOTS];           // slots en comparación, en orden
    private int nChecks;
    private int ref = -1;     // último frame copiado: contra él se compara el siguiente
    private int waiting = -1; // frame a mostrar directo en cuanto la GPU pueda
    private long estSeq, prevSeq; // pares cuyo movimiento tiene SIFG (número del frame final)
    private double shown = -1;

    // Presentación
    private Choreographer choreographer;
    private boolean ticking, released;
    private long vsync, lastVsync;
    private final long[] vsyncs = new long[9], vsyncSort = new long[9];
    private int nVsyncs;
    private final long[] flight = new long[2], flightAt = new long[2]; // imágenes que la GPU no terminó
    private int nextFlight;

    private long statsStart;
    private int realCount, outCount;

    ScalerRenderer(AssetManager assets, int srcW, int srcH, int mode, float sharpStops, boolean generate,
                   int targetFps, int maxMult, boolean highQuality, boolean showStats, float hz, Callback cb) {
        this.assets = assets;
        this.srcW = srcW;
        this.srcH = srcH;
        this.mode = mode;
        this.sharpStops = sharpStops;
        this.generate = generate;
        this.targetFps = targetFps;
        this.highQuality = highQuality;
        this.showStats = showStats;
        this.vsync = (long) (1e9 / hz);
        this.cb = cb;
        pacer = new Pacer(SLOTS, targetFps, maxMult);
    }

    // ---------------------------------------------------------------- llamadas desde la UI

    void start() {
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(this::init);
    }

    void setWindow(Surface surface, int w, int h) {
        handler.post(() -> attach(surface, w, h));
    }

    /** Bloquea hasta que el hilo GL suelta la superficie, como exige SurfaceHolder. */
    void removeWindow() {
        CountDownLatch done = new CountDownLatch(1);
        boolean posted = handler.post(() -> {
            destroyWindow();
            done.countDown();
        });
        if (!posted) return;
        try {
            done.await(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void release() {
        handler.post(() -> {
            released = true;
            if (choreographer != null) choreographer.removeFrameCallback(this);
            destroyWindow();
            if (input != null) input.release();
            if (st != null) st.release();
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                EGL14.eglDestroySurface(display, offscreen);
                EGL14.eglDestroyContext(display, context); // libera texturas y programas
                context = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglReleaseThread();
            thread.quitSafely();
        });
    }

    // ---------------------------------------------------------------- inicio

    private void init() {
        try {
            initEgl();
            initGl();
        } catch (RuntimeException e) {
            Log.e(TAG, "No se pudo iniciar OpenGL", e);
            cb.onFilterError(e.toString());
            return;
        }
        cb.onSourceSurface(input);
    }

    private void initEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        EGL14.eglInitialize(display, version, 0, version, 1);
        int[] wanted = {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, count, 0) || count[0] == 0) {
            throw new RuntimeException("Sin configuración EGL");
        }
        config = configs[0];
        // Prioridad alta (EGL_IMG_context_priority): que el juego no atrase la presentación.
        // Si el driver no la acepta, se crea sin ella.
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, 0x3100, 0x3101, EGL14.EGL_NONE}, 0);
        if (context == null || context == EGL14.EGL_NO_CONTEXT) {
            EGL14.eglGetError();
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
        }
        offscreen = EGL14.eglCreatePbufferSurface(display, config,
                new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        makeCurrent(offscreen);
    }

    private void initGl() {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_BLEND);
        pCopy = Gl.program(FS_COPY);
        pBlit = Gl.program(FS_BLIT);
        uSt = GLES30.glGetUniformLocation(pCopy, "uSt");
        try {
            if (mode >= MODE_EASU) pEasu = Gl.program(easuSource());
            if (mode == MODE_EASU_RCAS) pRcas = Gl.program(rcasSource());
        } catch (IOException | RuntimeException | LinkageError e) {
            Log.e(TAG, "FSR falló", e);
            mode = MODE_BILINEAR; // sigue andando sin FSR y muestra el motivo
            cb.onFilterError(e.toString());
        }
        if (mode == MODE_EASU_RCAS) {
            // Igual que FsrRcasCon: el shader de 32 bits solo usa el primer valor.
            GLES30.glUseProgram(pRcas);
            GLES30.glUniform4ui(GLES30.glGetUniformLocation(pRcas, "uCon"),
                    Float.floatToRawIntBits((float) Math.pow(2, -sharpStops)), 0, 0, 0);
        }

        int[] t = new int[1];
        GLES30.glGenTextures(1, t, 0);
        oesTex = t[0];
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);

        for (int i = 0; i < SLOTS; i++) {
            low[i] = Gl.target(srcW, srcH, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        }
        if (generate) {
            try {
                fg = new SIFG(srcW, srcH, highQuality);
            } catch (RuntimeException e) {
                Log.e(TAG, "Falló la generación de fotogramas", e);
                cb.onFilterError(e.toString());
            }
        }

        choreographer = Choreographer.getInstance();
        st = new SurfaceTexture(oesTex);
        st.setDefaultBufferSize(srcW, srcH);
        st.setOnFrameAvailableListener(this, handler);
        input = new Surface(st);
    }

    // ---------------------------------------------------------------- superficie de salida

    private void makeCurrent(EGLSurface s) {
        EGL14.eglMakeCurrent(display, s, s, context);
    }

    private void attach(Surface surface, int w, int h) {
        if (released || context == EGL14.EGL_NO_CONTEXT) return;
        destroyWindow();
        EGLSurface s = EGL14.eglCreateWindowSurface(display, config, surface, new int[]{EGL14.EGL_NONE}, 0);
        if (s == null || s == EGL14.EGL_NO_SURFACE) {
            cb.onFilterError("eglCreateWindowSurface: 0x" + Integer.toHexString(EGL14.eglGetError()));
            return;
        }
        window = s;
        makeCurrent(window);
        // Modo buzón: eglSwapBuffers no se frena esperando lugar en la cola y gana la imagen más nueva
        EGL14.eglSwapInterval(display, 0);
        resize(w, h);
        forget();
        lastVsync = 0;
        tick(); // empieza a medir el vsync real
        if (hasImage) {
            copy(low[0]);
            showDirect(0);
        }
    }

    private void destroyWindow() {
        if (window == EGL14.EGL_NO_SURFACE) return;
        makeCurrent(offscreen);
        EGL14.eglDestroySurface(display, window);
        window = EGL14.EGL_NO_SURFACE;
    }

    private void resize(int w, int h) {
        outW = w;
        outH = h;
        for (int i = 0; i < SLOTS; i++) {
            if (full[i] != null) full[i].delete();
            full[i] = null;
        }
        if (easuOut != null) easuOut.delete();
        easuOut = null;
        if (mode == MODE_BILINEAR) return;
        GLES30.glUseProgram(pEasu);
        setEasuUniforms(); // solo cambian con el tamaño
        if (mode == MODE_EASU_RCAS) easuOut = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        if (fg == null) return; // sin generación todo va directo a la pantalla
        for (int i = 0; i < SLOTS; i++) full[i] = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
    }

    /** Olvida los frames guardados: cambió la superficie o el juego dibuja sin que se vea. */
    private void forget() {
        pacer.clear();
        nChecks = 0;
        Arrays.fill(checking, false);
        Arrays.fill(ready, false);
        ref = waiting = -1;
        shown = -1;
        resetMotion();
    }

    private void resetMotion() {
        estSeq = prevSeq = 0;
        if (fg != null) fg.reset();
    }

    // ---------------------------------------------------------------- frames del juego

    @Override
    public void onFrameAvailable(SurfaceTexture s) { // llega en el hilo GL
        arrival = System.nanoTime();
        pending++;
        handler.removeCallbacks(consume);
        handler.post(consume);
    }

    private void consumeFrame() {
        int n = pending;
        pending = 0;
        if (released || n == 0) return;
        for (int i = 0; i < n; i++) st.updateTexImage(); // siempre se consume: al juego no se lo frena
        st.getTransformMatrix(stm);
        hasImage = true;
        if (window == EGL14.EGL_NO_SURFACE) {
            forget();
            return;
        }

        if (fg == null) { // camino directo, sin agregar latencia
            realCount++;
            if (mode != MODE_BILINEAR) copy(low[0]);
            if (gpuFree()) showDirect(0);
            else waiting = 0;
        } else {
            int slot = freeSlot();
            if (slot >= 0) {
                copy(low[slot]);
                ready[slot] = false;
                fg.pyramid(slot, low[slot].tex);
                compared[slot] = ref >= 0;
                if (compared[slot]) fg.beginDiff(slot, ref);
                stamp[slot] = producedAt(arrival);
                asked[slot] = arrival;
                checking[slot] = true;
                checks[nChecks++] = slot;
                ref = slot;
                if (!pacer.interpolating()) { // sin generar no hace falta esperar la comparación
                    if (gpuFree()) showDirect(slot);
                    else waiting = slot;
                }
            }
        }
        report();
        tick();
    }

    /** Cuándo produjo el juego el frame (hora del buffer); si no es creíble, cuándo llegó. */
    private long producedAt(long arrived) {
        long t = st.getTimestamp();
        long age = arrived - t;
        return t > 0 && age > -5_000_000L && age < Pacer.PAUSE_NS ? t : arrived;
    }

    /** Un slot que no esté en uso; si no queda ninguno, se descarta el frame más viejo. */
    private int freeSlot() {
        for (int i = 0; i < SLOTS; i++) {
            if (i != ref && !checking[i] && !pacer.holds(i)) return i;
        }
        if (pacer.size() < 2) return -1;
        pacer.dropOldest();
        return freeSlot();
    }

    /**
     * Muchos juegos entregan cada imagen dos veces. Acá se leen, sin esperar, las comparaciones que
     * ya terminaron, y los frames distintos pasan al Pacer.
     */
    private void resolveChecks() {
        while (nChecks > 0) {
            int slot = checks[0];
            int same = compared[slot] ? fg.pollDiff(slot) : 0;
            if (same < 0 && System.nanoTime() - asked[slot] < GIVE_UP_NS) return;
            System.arraycopy(checks, 1, checks, 0, --nChecks);
            checking[slot] = false;
            if (same == 1) {
                if (ref == slot) ref = pacer.newestSlot();
                continue;
            }
            realCount++;
            boolean was = pacer.interpolating();
            pacer.push(slot, stamp[slot], vsync);
            if (was == pacer.interpolating()) continue;
            resetMotion();
            shown = -1;
            waiting = was ? slot : -1; // al dejar de generar hay que mostrar el más nuevo
        }
    }

    // ---------------------------------------------------------------- ritmo

    private void tick() {
        if (ticking || released) return;
        ticking = true;
        choreographer.postFrameCallback(this);
    }

    private void measureVsync(long delta) {
        if (delta < 3_000_000L || delta > 40_000_000L) return;
        vsyncs[nVsyncs++ % vsyncs.length] = delta;
        if (nVsyncs < vsyncs.length) return;
        System.arraycopy(vsyncs, 0, vsyncSort, 0, vsyncs.length);
        Arrays.sort(vsyncSort);
        vsync = vsyncSort[1]; // los callbacks salteados dan múltiplos: vale de los más cortos
    }

    @Override
    public void doFrame(long frameTime) {
        ticking = false;
        if (released || window == EGL14.EGL_NO_SURFACE) return;
        long delta = vsync;
        if (lastVsync != 0) {
            measureVsync(frameTime - lastVsync);
            delta = Math.min(frameTime - lastVsync, Pacer.PAUSE_NS);
        }
        lastVsync = frameTime;

        if (fg != null) resolveChecks();
        if (fg != null && pacer.interpolating()) {
            if (pacer.advance(frameTime, delta, vsync) && gpuFree()) {
                present();
                pacer.presented(vsync);
            }
            prepareAhead();
        } else if (waiting >= 0 && gpuFree()) {
            showDirect(waiting);
        }
        report();

        // Se sigue mientras quede algo por hacer o el juego esté dibujando
        boolean unfinished = nChecks > 0 || waiting >= 0
                || (pacer.interpolating() && (pacer.size() > 1 || shown != pacer.seq(0)));
        if (unfinished || nVsyncs < vsyncs.length || System.nanoTime() - arrival < Pacer.PAUSE_NS) tick();
    }

    /** Dibuja lo que marca el reloj: un frame real o uno generado entre los dos más viejos. */
    private void present() {
        float t = pacer.phase();
        double what = (double) pacer.seq(0) + t; // en float se perdería precisión
        if (what == shown) return; // ya está en pantalla
        shown = what;
        if (t <= 0) showReal(pacer.slot(0));
        else if (t >= 1) showReal(pacer.slot(1));
        else showGenerated(t);
    }

    /** Adelanta, un paso por vsync y después de presentar, el trabajo de lo que viene. */
    private void prepareAhead() {
        int n = pacer.size();
        for (int i = 0; i < n; i++) {
            int slot = pacer.slot(i);
            if (full[slot] != null && !ready[slot]) {
                prepare(slot);
                return;
            }
        }
        if (n < 2) return;
        long current = pacer.seq(1);
        if (current != estSeq && current != prevSeq) motion(pacer.slot(0), pacer.slot(1), current);
        else if (n > 2 && current == estSeq) motion(pacer.slot(1), pacer.slot(2), pacer.seq(2));
    }

    /** Calcula, si falta, el movimiento del par que termina en seq. True si quedó en el juego anterior. */
    private boolean motion(int a, int b, long seq) {
        if (seq == estSeq) return false;
        if (seq == prevSeq) return true;
        fg.estimate(a, b, low[a].tex, low[b].tex);
        prevSeq = estSeq;
        estSeq = seq;
        return false;
    }

    // ---------------------------------------------------------------- dibujo

    private void drawGame(int fbo, int w, int h) {
        Gl.pass(fbo, w, h);
        GLES30.glUseProgram(pCopy);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES30.glUniformMatrix4fv(uSt, 1, false, stm, 0);
        Gl.draw();
    }

    private void copy(Gl.Target t) {
        drawGame(t.fbo, t.w, t.h);
    }

    /** FSR del frame a tamaño de pantalla, una sola vez: reales e intermedios salen de ahí. */
    private void prepare(int slot) {
        if (full[slot] == null || ready[slot]) return;
        if (mode == MODE_EASU_RCAS) {
            easu(low[slot].tex, easuOut.fbo);
            rcas(easuOut.tex, full[slot].fbo);
        } else {
            easu(low[slot].tex, full[slot].fbo);
        }
        ready[slot] = true;
    }

    private int image(int slot) {
        return full[slot] != null ? full[slot].tex : low[slot].tex;
    }

    /** El frame actual derecho a la pantalla con los filtros elegidos, sin guardar el resultado. */
    private void showDirect(int slot) {
        if (mode == MODE_EASU_RCAS) {
            easu(low[slot].tex, easuOut.fbo);
            rcas(easuOut.tex, 0);
        } else if (mode == MODE_EASU) {
            easu(low[slot].tex, 0);
        } else if (fg == null) {
            drawGame(0, outW, outH); // sin filtros ni generación: una sola pasada
        } else {
            blit(low[slot].tex);
        }
        swap();
        waiting = -1;
    }

    private void showReal(int slot) {
        prepare(slot);
        blit(image(slot));
        swap();
    }

    private void showGenerated(float t) {
        int a = pacer.slot(0), b = pacer.slot(1);
        prepare(a);
        prepare(b);
        boolean older = motion(a, b, pacer.seq(1));
        fg.interpolate(t, image(a), image(b), 0, outW, outH, older);
        swap();
    }

    private void blit(int tex) {
        Gl.pass(0, outW, outH);
        GLES30.glUseProgram(pBlit);
        Gl.texture(0, tex);
        Gl.draw();
    }

    private void easu(int tex, int fbo) {
        Gl.pass(fbo, outW, outH);
        GLES30.glUseProgram(pEasu);
        Gl.texture(0, tex);
        Gl.draw();
    }

    private void rcas(int tex, int fbo) {
        Gl.pass(fbo, outW, outH);
        GLES30.glUseProgram(pRcas);
        Gl.texture(0, tex);
        Gl.draw();
    }

    /** false si la GPU todavía no terminó las dos imágenes anteriores: mejor saltear que encolar. */
    private boolean gpuFree() {
        long fence = flight[nextFlight];
        return fence == 0 || System.nanoTime() - flightAt[nextFlight] > GIVE_UP_NS
                || GLES30.glClientWaitSync(fence, GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 0) != GLES30.GL_TIMEOUT_EXPIRED;
    }

    private void swap() {
        if (flight[nextFlight] != 0) GLES30.glDeleteSync(flight[nextFlight]);
        flight[nextFlight] = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        flightAt[nextFlight] = System.nanoTime();
        nextFlight ^= 1;
        EGL14.eglSwapBuffers(display, window);
        outCount++;
    }

    private void report() {
        if (!showStats) return;
        long now = System.nanoTime();
        if (now - statsStart < STATS_NS) return;
        double seconds = (now - statsStart) / 1e9;
        if (statsStart != 0 && seconds < 5) {
            String text = String.format(Locale.US, Idioma.t("juego %.0f → salida %.0f fps · panel %.0f Hz"),
                    realCount / seconds, outCount / seconds, 1e9 / vsync);
            if (fg != null) {
                if (targetFps > 0) text += String.format(Locale.US, Idioma.t(" · objetivo %d"), targetFps);
                if (!pacer.interpolating()) text += Idioma.t(" · sin generar");
                else if (targetFps == 0) text += " · x" + pacer.mult();
            }
            cb.onStats(text);
        }
        statsStart = now;
        realCount = outCount = 0;
    }

    // ---------------------------------------------------------------- shaders

    private static final String FS_COPY = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            uniform samplerExternalOES uTex;
            uniform mat4 uSt;
            in vec2 vUv;
            out vec4 fragColor;
            void main() {
                fragColor = texture(uTex, (uSt * vec4(vUv, 0.0, 1.0)).xy);
            }
            """;

    private static final String FS_BLIT = """
            #version 300 es
            precision highp float;
            uniform sampler2D uTex;
            in vec2 vUv;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(texture(uTex, vUv).rgb, 1.0);
            }
            """;

    private static final String PREAMBLE = """
            #version 310 es
            precision highp float;
            precision highp int;
            precision highp sampler2D;
            #define A_GPU 1
            #define A_GLSL 1
            """;

    /**
     * ffx_fsr1.h asigna int a uint en FsrEasuCon y FsrRcasCon. GLSL de escritorio lo admite, GLSL ES no.
     * Se corrige solo en memoria: el archivo de assets queda igual al de AMD.
     */
    private String fsr1() throws IOException {
        return Gl.asset(assets, "ffx_fsr1.h")
                .replace("con3[2]=con3[3]=0;", "con3[2]=con3[3]=AU1_(0);")
                .replace("con[2]=0;", "con[2]=AU1_(0);")
                .replace("con[3]=0;", "con[3]=AU1_(0);");
    }

    private String easuSource() throws IOException {
        return PREAMBLE
                + Gl.asset(assets, "ffx_a.h") + "\n"
                + "#define FSR_EASU_F 1\n"
                + """
                uniform sampler2D uTex;
                uniform uvec4 uCon0, uCon1, uCon2, uCon3;
                out vec4 fragColor;
                AF4 FsrEasuRF(AF2 p) { return AF4(textureGather(uTex, p, 0)); }
                AF4 FsrEasuGF(AF2 p) { return AF4(textureGather(uTex, p, 1)); }
                AF4 FsrEasuBF(AF2 p) { return AF4(textureGather(uTex, p, 2)); }
                """
                + fsr1() + "\n"
                + """
                void main() {
                    AU2 ip = AU2(gl_FragCoord.xy);
                    AF3 c;
                    FsrEasuF(c, ip, uCon0, uCon1, uCon2, uCon3);
                    fragColor = vec4(c, 1.0);
                }
                """;
    }

    private String rcasSource() throws IOException {
        return PREAMBLE
                + Gl.asset(assets, "ffx_a.h") + "\n"
                + "#define FSR_RCAS_F 1\n"
                + """
                uniform sampler2D uTex;
                uniform uvec4 uCon;
                out vec4 fragColor;
                AF4 FsrRcasLoadF(ASU2 p) {
                    return AF4(texelFetch(uTex, clamp(p, ASU2(0), textureSize(uTex, 0) - 1), 0));
                }
                void FsrRcasInputF(inout AF1 r, inout AF1 g, inout AF1 b) {}
                """
                + fsr1() + "\n"
                + """
                void main() {
                    AU2 ip = AU2(gl_FragCoord.xy);
                    AF3 c;
                    FsrRcasF(c.r, c.g, c.b, ip, uCon);
                    fragColor = vec4(c, 1.0);
                }
                """;
    }

    /** Mismas cuentas que FsrEasuCon, hechas en CPU. */
    private void setEasuUniforms() {
        float rx = (float) srcW / outW, ry = (float) srcH / outH;
        float px = 1f / srcW, py = 1f / srcH;
        con("uCon0", rx, ry, 0.5f * rx - 0.5f, 0.5f * ry - 0.5f);
        con("uCon1", px, py, px, -py);
        con("uCon2", -px, 2f * py, px, 2f * py);
        con("uCon3", 0f, 4f * py, 0f, 0f);
    }

    private void con(String name, float x, float y, float z, float w) {
        GLES30.glUniform4ui(GLES30.glGetUniformLocation(pEasu, name), Float.floatToRawIntBits(x),
                Float.floatToRawIntBits(y), Float.floatToRawIntBits(z), Float.floatToRawIntBits(w));
    }
}
