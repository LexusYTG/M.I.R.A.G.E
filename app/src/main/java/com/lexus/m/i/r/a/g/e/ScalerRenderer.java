package com.lexus.m.i.r.a.g.e;

import android.content.SharedPreferences;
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

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Pipeline: pantalla virtual (SurfaceTexture OES) -> textura baja -> [SIFG] -> [EASU] -> [RCAS] -> pantalla,
 * con fotogramas intermedios opcionales (ver SIFG; el ritmo lo decide Pacer). Usa un hilo EGL propio.
 *
 * Con GFFP, cuando al juego le faltan fotogramas para el objetivo se predicen (ver Gffp) y entran en
 * la misma cola que los reales, así que SIFG interpola entre ellos como si fueran del juego.
 *
 * Para que presentar no sea nunca el cuello de botella:
 * - no se espera a la GPU: comparaciones e imágenes en vuelo se consultan sin bloquear;
 * - la generación va antes o después de reescalar, según se elija; EASU y RCAS van por separado;
 * - generando, como mucho una imagen por vsync y dos en vuelo: si la GPU no llega, se saltea;
 * - sin generar, una sola en vuelo, y apenas la GPU se libera sale el frame más nuevo.
 *
 * EASU y RCAS son los de FidelityFX FSR 1 portados a media precisión para Mali (ver Fsr).
 * Requiere OpenGL ES 3.1+ (textureGather).
 */
final class ScalerRenderer implements SurfaceTexture.OnFrameAvailableListener, Choreographer.FrameCallback {

    /** Se llama desde el hilo GL. */
    interface Callback {
        void onSourceSurface(Surface s);
        void onFilterError(String log);
        void onStats(String text);
        /** Aviso corto para mostrar al usuario. */
        default void onNotice(String text) {}
        /** Estado de Training; value: segundos que faltan (-1: a mano); aprendiendo, porcentaje (o segundos, si se corta a mano). */
        default void onTraining(int state, int value) {}
    }

    private static final String TAG = "MIRAGE";
    private static final long STATS_NS = 500_000_000L;
    /** Si la GPU no contesta en este tiempo, se deja de esperar esa respuesta. */
    private static final long GIVE_UP_NS = 100_000_000L;
    /** Tope de la espera del camino directo: unos dos vsync a 60 Hz. */
    private static final long MAX_WAIT_NS = 32_000_000L;
    private static final int SLOTS = SIFG.MAX_SLOTS; // tamaño de las listas; en uso, ver slots

    private final int srcW, srcH;
    private final float sharpStops;
    private final boolean generate, genFirst, highQuality, lite, showStats;
    private final boolean mini; // SIFG Mini
    private final int targetFps; // 0 = adaptativo
    private final Callback cb;
    private final HandlerThread thread = new HandlerThread("gamescaler-gl", Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private Handler handler;
    private final Runnable consume = this::consumeFrame;
    private final float[] stm = new float[16];
    private boolean useEasu, useRcas; // useEasu: hay un paso de reescalado propio
    private final boolean nearest;       // y ese paso es vecino más cercano en vez de EASU
    private Generator fg;
    private final Pacer pacer;

    // GFFP (predicción)
    private final Finger finger = new Finger();
    private int slots = SIFG.SLOTS;   // lugares en uso
    private int gffpFps;              // 0 = apagado
    private boolean hold;             // solo GFFP: se muestran fotogramas enteros, sin interpolar
    private SharedPreferences profiles;
    private String game;
    private Gffp gffp;
    private int predicted;
    private int trainDelay, trainSeconds;
    private float boost;
    private boolean relearn;
    private int sentState = -1, sentValue;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLConfig config;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface offscreen = EGL14.EGL_NO_SURFACE, window = EGL14.EGL_NO_SURFACE;

    private SurfaceTexture st;
    private Surface input;
    private int oesTex, pCopy, pBlit, pEasu, pRcas, uSt;
    private final Gl.Target[] low = new Gl.Target[SLOTS];  // copia del juego, a resolución de origen
    private final Gl.Target[] full = new Gl.Target[SLOTS]; // reescalado antes de generar
    private final boolean[] ready = new boolean[SLOTS];    // full[i] está al día
    private Gl.Target mid;                                 // generado antes de reescalar
    private Gl.Target easuOut;                             // paso previo a RCAS
    private int outW, outH;

    // Frames del juego
    private int pending;
    private long arrival;
    private boolean hasImage;
    private boolean fresh; // camino directo: hay un frame tomado que todavía no se dibujó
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

    // Salida por encima del panel: bucle propio en vez de una imagen por vsync
    private final Runnable freeLoop = this::freeStep;
    private boolean looping;
    private long due, lastStep, lastOut;
    private long outPeriod; // automático: cuánto tarda cada imagen, medido

    private long statsStart;
    private int realCount, outCount;

    ScalerRenderer(int srcW, int srcH, boolean easu, boolean nearest, boolean rcas, float sharpStops, boolean generate,
                   boolean genFirst, int targetFps, int maxMult, boolean highQuality, boolean lite, boolean mini, boolean showStats,
                   float hz, Callback cb) {
        this.srcW = srcW;
        this.srcH = srcH;
        this.nearest = nearest;
        useEasu = easu || nearest;
        useRcas = rcas;
        this.genFirst = genFirst;
        this.sharpStops = sharpStops;
        this.generate = generate;
        this.targetFps = targetFps;
        this.highQuality = highQuality;
        this.lite = lite;
        this.mini = mini && !lite;
        this.showStats = showStats;
        this.vsync = (long) (1e9 / hz);
        this.cb = cb;
        pacer = new Pacer(SLOTS, targetFps, maxMult);
        outPeriod = vsync;
        pacer.unbounded(unbounded());
    }

    // ---------------------------------------------------------------- llamadas desde la UI

    /** Activa la predicción. Antes de {@link #start()}. {@code hold}: no hay SIFG ni mezcla elegidos. */
    void gffp(int fps, boolean hold, SharedPreferences profiles, String game,
              int trainDelay, int trainSeconds, float boost, boolean relearn) {
        this.trainDelay = trainDelay;
        this.trainSeconds = trainSeconds;
        this.boost = boost;
        this.relearn = relearn;
        gffpFps = fps;
        this.hold = hold;
        this.profiles = profiles;
        this.game = game;
        slots = SIFG.MAX_SLOTS;
    }

    /** El botón en pantalla: empieza a aprender ya. */
    void startTraining() {
        handler.post(() -> {
            if (gffp == null) return;
            gffp.startTraining();
            trainingStatus();
        });
    }

    void finishTraining() {
        handler.post(() -> {
            if (gffp == null) return;
            gffp.finishTraining();
            trainingStatus();
        });
    }

    Finger finger() {
        return finger;
    }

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
            if (gffp != null) gffp.save();
            handler.removeCallbacks(freeLoop);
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
        // En automático se genera sin parar: con prioridad alta se le quitaría la GPU al juego
        int[] attribs = generate && targetFps == 0
                ? new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}
                : new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, 0x3100, 0x3101, EGL14.EGL_NONE};
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, attribs, 0);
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
        pCopy = Gl.program(VS_COPY, FS_COPY);
        pBlit = Gl.program(FS_BLIT);
        uSt = GLES30.glGetUniformLocation(pCopy, "uSt");
        try {
            if (useEasu) pEasu = Gl.program(nearest ? Gl.FS_NEAREST : Fsr.EASU);
            if (useRcas) pRcas = Gl.program(Fsr.RCAS);
        } catch (RuntimeException e) {
            Log.e(TAG, "FSR falló", e);
            useEasu = useRcas = false; // sigue andando sin FSR y muestra el motivo
            cb.onFilterError(e.toString());
        }
        if (useRcas) {
            GLES30.glUseProgram(pRcas);
            Gl.f1(pRcas, "uSharp", (float) Math.pow(2, -sharpStops));
        }

        int[] t = new int[1];
        GLES30.glGenTextures(1, t, 0);
        oesTex = t[0];
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);

        for (int i = 0; i < (generate ? slots : 1); i++) { // sin generar solo se usa el primero
            low[i] = Gl.target(srcW, srcH, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        }
        if (generate) {
            try {
                fg = new SIFG(srcW, srcH, highQuality, lite, mini);
                pacer.extrapolation(fg.extrapolates());
                if (genFirst && filtering()) mid = Gl.target(srcW, srcH, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
            } catch (RuntimeException e) {
                Log.e(TAG, "Falló la generación de fotogramas", e);
                cb.onFilterError(e.toString());
            }
            if (fg != null && gffpFps > 0) {
                try {
                    gffp = new Gffp(srcW, srcH, gffpFps, profiles, game, finger,
                            trainDelay, trainSeconds, boost, relearn);
                } catch (RuntimeException e) {
                    Log.e(TAG, "Falló GFFP", e);
                    cb.onFilterError(e.toString());
                }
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
        if (easuOut != null) easuOut.delete();
        easuOut = null;
        for (int i = 0; i < SLOTS; i++) {
            if (full[i] != null) full[i].delete();
            full[i] = null;
        }
        Arrays.fill(ready, false);
        if (useEasu) {
            GLES30.glUseProgram(pEasu);
            setEasuUniforms(); // solo cambian con el tamaño
            if (useRcas) easuOut = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        }
        if (fg == null || genFirst || !filtering()) return;
        for (int i = 0; i < slots; i++) full[i] = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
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
        if (gffp != null) {
            gffp.reset(); // puede cerrar la última comparación
            trainingStatus();
        }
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
        if (released) return;
        int n = pending;
        pending = 0;
        for (int i = 0; i < n; i++) st.updateTexImage(); // siempre se consume: al juego no se lo frena
        if (n == 0 && !fresh) return;
        if (n > 0) {
            st.getTransformMatrix(stm);
            hasImage = true;
            if (fg == null && window != EGL14.EGL_NO_SURFACE) realCount++;
        }
        if (window == EGL14.EGL_NO_SURFACE) {
            fresh = false;
            forget();
            return;
        }

        if (fg == null) { // camino directo, sin agregar latencia
            if (waitForGpu()) {
                fresh = true;
                handler.post(consume); // detrás de los avisos llegados en la espera: sale el más nuevo
                return;
            }
            fresh = false;
            if (filtering()) copy(low[0]);
            showDirect(0);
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
        for (int i = 0; i < slots; i++) {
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
                if (gffp != null) gffp.duplicate(stamp[slot]); // ref se queda: es la misma imagen
                else if (ref == slot) ref = pacer.newestSlot();
                continue;
            }
            realCount++;
            if (gffp != null) learn(slot);
            boolean was = pacer.interpolating();
            pacer.push(slot, stamp[slot], outputPeriod());
            if (was == pacer.interpolating()) continue;
            resetMotion();
            shown = -1;
            waiting = was ? slot : -1; // al dejar de generar hay que mostrar el más nuevo
        }
    }

    // ---------------------------------------------------------------- GFFP

    private void learn(int slot) {
        gffp.real(low[slot].tex, stamp[slot]);
        trainingStatus();
    }

    /** Avisa a la UI cuando cambia el estado del aprendizaje. */
    private void trainingStatus() {
        int state = gffp.state();
        int value = state == Training.WAITING ? gffp.secondsLeft()
                : state != Training.LEARNING ? 0
                : trainSeconds < 0 ? gffp.learnedSeconds() : gffp.progress();
        if (state == sentState && value == sentValue) return;
        if (state != sentState) {
            resetMotion(); // SIFG arranca sin historia
            shown = -1;
            if (state == Training.DONE && sentState == Training.LEARNING) {
                gffp.save();
                cb.onNotice(Idioma.t("GFFP ya aprendió este juego: empieza a predecir"));
            }
        }
        sentState = state;
        sentValue = value;
        cb.onTraining(state, value);
    }

    private boolean learning() {
        return gffp != null && gffp.state() == Training.LEARNING;
    }

    private boolean predicting() {
        return gffp != null && gffp.state() == Training.DONE && gffp.pending(System.nanoTime());
    }

    /**
     * Si toca, predice el fotograma que falta y lo encola con su hora, como si fuera del juego. Con
     * una comparación en curso se espera: puede ser el fotograma real que se iba a reemplazar.
     */
    private void fillGap() {
        if (gffp == null || gffp.state() != Training.DONE || nChecks > 0 || pending > 0) return;
        long at = gffp.due(System.nanoTime());
        if (at == 0) return;
        int slot = freeSlot();
        if (slot < 0) return;
        gffp.done();
        if (!gffp.predict(at, low[slot])) return;
        ready[slot] = false;
        fg.pyramid(slot, low[slot].tex);
        predicted++;
        boolean was = pacer.interpolating();
        pacer.push(slot, at, outputPeriod());
        if (was != pacer.interpolating()) {
            resetMotion();
            shown = -1;
        }
        waiting = pacer.interpolating() ? -1 : slot; // todavía sin ritmo medido: se muestra ya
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

        pacer.unbounded(unbounded());
        if (fg != null) {
            resolveChecks();
            fillGap();
        }
        if (fg != null && pacer.interpolating() && unbounded()) {
            if (!looping) {
                looping = true;
                due = lastStep = System.nanoTime();
                lastOut = 0;
                handler.post(freeLoop);
            }
        } else if (fg != null && pacer.interpolating()) {
            if (pacer.advance(frameTime, delta, vsync)) {
                if (gpuFree()) {
                    present();
                    pacer.presented(vsync);
                }
            }
            prepareAhead();
        } else if (waiting >= 0 && gpuFree()) {
            showDirect(waiting);
        }
        report();

        // Se sigue mientras quede algo por hacer o el juego esté dibujando
        boolean unfinished = nChecks > 0 || waiting >= 0 || predicting()
                || (pacer.interpolating() && (pacer.size() > 1 || shown != pacer.seq(0)));
        if (unfinished || nVsyncs < vsyncs.length || System.nanoTime() - arrival < Pacer.PAUSE_NS) tick();
    }

    /** Automático, u objetivo mayor que los Hz del panel. */
    private boolean unbounded() {
        return generate && (targetFps == 0 || targetFps > 1e9 / vsync + 1);
    }

    /** Cada cuánto sale una imagen. */
    private long outputPeriod() {
        if (!unbounded()) return vsync;
        return targetFps > 0 ? (long) (1e9 / targetFps) : outPeriod;
    }

    /**
     * Genera sin esperar al vsync: al ritmo del objetivo o, en automático, todo lo que dé la GPU.
     * El buzón (swap interval 0) descarta lo que el panel no llegue a mostrar. Cada paso es un
     * mensaje aparte para que los frames del juego entren entre uno y otro.
     */
    private void freeStep() {
        if (released || window == EGL14.EGL_NO_SURFACE || !unbounded()) {
            looping = false;
            return;
        }
        resolveChecks();
        fillGap();
        if (!pacer.interpolating()
                || (nChecks == 0 && pacer.size() < 2 && System.nanoTime() - arrival > Pacer.PAUSE_NS
                && !predicting())) {
            looping = false; // el juego paró: doFrame lo vuelve a arrancar
            tick();
            return;
        }
        long now = System.nanoTime();
        if (targetFps > 0 && now < due) {
            LockSupport.parkNanos(Math.min(due - now, 500_000L));
        } else if (flight[nextFlight] != 0 && GLES30.glClientWaitSync(flight[nextFlight],
                GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 0) == GLES30.GL_TIMEOUT_EXPIRED) {
            GLES30.glClientWaitSync(flight[nextFlight], GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 500_000L);
        } else {
            long period = outputPeriod();
            int before = outCount;
            if (pacer.advance(now, Math.min(now - lastStep, Pacer.PAUSE_NS), period)) {
                present();
                pacer.presented(period);
            }
            lastStep = now;
            if (targetFps > 0) due = Math.max(due + period, now - period);
            prepareAhead();
            if (outCount == before) {
                LockSupport.parkNanos(500_000L); // nada nuevo que dibujar
            } else {
                long gap = now - lastOut;
                if (lastOut != 0 && gap < 50_000_000L) outPeriod += (gap - outPeriod) / 16;
                outPeriod = Math.max(1_000_000L, outPeriod);
                lastOut = now;
            }
        }
        report();
        handler.post(freeLoop);
    }

    /** Dibuja lo que marca el reloj: un frame real o uno generado entre los dos más viejos. */
    private void present() {
        float a = pacer.ahead();
        if (a > 0 && (pacer.seq(0) == estSeq || pacer.seq(0) == prevSeq)) {
            double beyond = (double) pacer.seq(0) + a;
            if (beyond != shown) {
                shown = beyond;
                showAhead(a, pacer.seq(0) == prevSeq);
            }
            return;
        }
        float t = pacer.phase();
        if (hold && !learning()) t = t < 1 ? 0 : 1; // solo GFFP: fotogramas enteros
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
        if (hold || learning()) return; // no se interpola con movimiento: nada que estimar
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

    private boolean filtering() {
        return useEasu || useRcas;
    }

    /** Filtra una imagen de resolución de origen y la deja en fbo a tamaño de salida. */
    private void filter(int tex, int fbo) {
        if (useEasu && useRcas) {
            easu(tex, easuOut.fbo);
            rcas(easuOut.tex, fbo);
        } else if (useEasu) {
            easu(tex, fbo);
        } else if (useRcas) {
            rcas(tex, fbo); // sin EASU la salida es del tamaño de origen y estira el compositor
        } else {
            blit(tex, fbo);
        }
    }

    private void prepare(int slot) {
        filter(low[slot].tex, full[slot].fbo);
        ready[slot] = true;
    }

    /** La imagen de la que se genera: reescalada si la generación va después. */
    private int image(int slot) {
        if (full[slot] == null) return low[slot].tex;
        if (!ready[slot]) prepare(slot);
        return full[slot].tex;
    }

    /** El frame actual derecho a la pantalla con los filtros elegidos. */
    private void showDirect(int slot) {
        if (!filtering() && fg == null) {
            drawGame(0, outW, outH); // sin filtros ni generación: una sola pasada
        } else {
            filter(low[slot].tex, 0);
        }
        swap();
        waiting = -1;
    }

    private void showReal(int slot) {
        if (full[slot] != null) blit(image(slot), 0);
        else filter(low[slot].tex, 0);
        swap();
    }

    private void showGenerated(float t) {
        int a = pacer.slot(0), b = pacer.slot(1);
        if (learning()) { // mientras GFFP aprende: mezcla simple, sin gastar en SIFG
            SIFG simple = (SIFG) fg;
            if (genFirst && filtering()) {
                simple.blend(t, low[a].tex, low[b].tex, mid.fbo, srcW, srcH);
                filter(mid.tex, 0);
            } else {
                simple.blend(t, image(a), image(b), 0, outW, outH);
            }
            swap();
            return;
        }
        boolean older = motion(a, b, pacer.seq(1));
        if (genFirst && filtering()) { // generar y después reescalar
            fg.interpolate(t, low[a].tex, low[b].tex, mid.fbo, srcW, srcH, older);
            filter(mid.tex, 0);
        } else {                       // reescalar (una vez por frame real) y después generar
            fg.interpolate(t, image(a), image(b), 0, outW, outH, older);
        }
        swap();
    }

    /** El frame siguiente no llegó: se continúa el movimiento de cámara desde el actual. */
    private void showAhead(float alpha, boolean older) {
        int slot = pacer.slot(0);
        if (genFirst && filtering()) {
            fg.extrapolate(alpha, low[slot].tex, mid.fbo, srcW, srcH, older);
            filter(mid.tex, 0);
        } else {
            fg.extrapolate(alpha, image(slot), 0, outW, outH, older);
        }
        swap();
    }

    private void blit(int tex, int fbo) {
        Gl.pass(fbo, outW, outH);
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

    /**
     * Camino directo: una sola imagen en vuelo. Si la anterior sigue en la GPU se la espera acá,
     * no hasta el vsync siguiente. True si hubo que esperar.
     */
    private boolean waitForGpu() {
        int last = nextFlight ^ 1;
        long fence = flight[last];
        if (fence == 0 || GLES30.glClientWaitSync(fence, GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 0)
                != GLES30.GL_TIMEOUT_EXPIRED) return false;
        GLES30.glClientWaitSync(fence, GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, MAX_WAIT_NS);
        GLES30.glDeleteSync(fence); // terminó o se la da por perdida: no se vuelve a esperar
        flight[last] = 0;
        return true;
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
                if (targetFps > 0 && !hold) text += String.format(Locale.US, Idioma.t(" · objetivo %d"), targetFps);
                if (targetFps == 0 && pacer.interpolating() && realCount > 0) {
                    text += String.format(Locale.US, " · x%.1f", outCount / (double) realCount);
                }
            }
            if (gffp != null) {
                if (gffp.state() == Training.LEARNING) {
                    text += String.format(Locale.US, Idioma.t(" · GFFP aprendiendo %d %%"), gffp.progress());
                } else if (gffp.state() == Training.DONE) {
                    text += String.format(Locale.US, " · GFFP %d (+%.0f/s)", gffpFps, predicted / seconds);
                }
            }
            cb.onStats(text);
        }
        statsStart = now;
        realCount = outCount = predicted = 0;
    }

    // ---------------------------------------------------------------- shaders

    /** La transformación del SurfaceTexture va por vértice: el fragmento solo lee la textura. */
    private static final String VS_COPY = """
            #version 300 es
            uniform mat4 uSt;
            out highp vec2 vUv;
            void main() {
                vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
                vUv = (uSt * vec4(p, 0.0, 1.0)).xy;
                gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
            """;

    private static final String FS_COPY = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform mediump samplerExternalOES uTex;
            in highp vec2 vUv;
            out vec4 fragColor;
            void main() {
                fragColor = texture(uTex, vUv);
            }
            """;

    private static final String FS_BLIT = """
            #version 300 es
            precision mediump float;
            uniform mediump sampler2D uTex;
            in highp vec2 vUv;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(texture(uTex, vUv).rgb, 1.0);
            }
            """;

    /** Mismas cuentas que FsrEasuCon, hechas en CPU. */
    private void setEasuUniforms() {
        float rx = (float) srcW / outW, ry = (float) srcH / outH;
        GLES30.glUniform4f(GLES30.glGetUniformLocation(pEasu, "uMap"),
                rx, ry, 0.5f * rx - 0.5f, 0.5f * ry - 0.5f);
        Gl.f2(pEasu, "uTexel", 1f / srcW, 1f / srcH);
    }
}
