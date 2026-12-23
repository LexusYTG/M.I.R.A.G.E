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
 * con fotogramas intermedios opcionales (ver SIFG). Usa un hilo EGL propio para que cada imagen
 * salga en el vsync que le toca.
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
    /** Un hueco mayor entre frames es una pausa: no se interpola a través de él. */
    private static final long PAUSE_NS = 150_000_000L;
    private static final long STATS_NS = 500_000_000L;

    private final AssetManager assets;
    private final int srcW, srcH;
    private final float sharpStops;
    private final int maxMult; // 1 = sin generación
    private final boolean highQuality, showStats;
    private final boolean fixedRate; // x2 siempre, sin adaptarse al panel
    private boolean midShown;
    private long midAt;
    private final Callback cb;
    private final HandlerThread thread = new HandlerThread("gamescaler-gl", Process.THREAD_PRIORITY_DISPLAY);
    private Handler handler;
    private final Runnable consume = this::consumeFrame;
    private final float[] stm = new float[16];
    private int mode;
    private SIFG fg;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLConfig config;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface offscreen = EGL14.EGL_NO_SURFACE, window = EGL14.EGL_NO_SURFACE;

    private SurfaceTexture st;
    private Surface input;
    private int oesTex, pCopy, pBlit, pEasu, pRcas;
    private final Gl.Target[] low = new Gl.Target[SIFG.SLOTS], up = new Gl.Target[SIFG.SLOTS];
    private Gl.Target generated;
    private int outW, outH;

    private int prevSlot = 0, curSlot = 1, spareSlot = 2;
    private int frames; // frames reales seguidos disponibles
    private int pending;
    private long arrival, lastUnique;

    // Ritmo de presentación (todo en ns, reloj monotónico)
    private Choreographer choreographer;
    private boolean ticking, released;
    private long vsync, lastVsync, period, pairStart;
    private final long[] intervals = new long[7], vsyncs = new long[9];
    private int nIntervals, nVsyncs;
    private int mult = 1;
    private double shown = -1;

    private long statsStart;
    private int realCount, outCount;

    ScalerRenderer(AssetManager assets, int srcW, int srcH, int mode, float sharpStops, int maxMult,
                   boolean highQuality, boolean showStats, boolean fixedRate, float hz, Callback cb) {
        this.fixedRate = fixedRate;
        this.assets = assets;
        this.srcW = srcW;
        this.srcH = srcH;
        this.mode = mode;
        this.sharpStops = sharpStops;
        this.maxMult = maxMult;
        this.highQuality = highQuality;
        this.showStats = showStats;
        this.vsync = (long) (1e9 / hz);
        this.cb = cb;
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
        try {
            if (mode >= MODE_EASU) pEasu = Gl.program(easuSource());
            if (mode == MODE_EASU_RCAS) pRcas = Gl.program(rcasSource());
        } catch (IOException | RuntimeException | LinkageError e) {
            Log.e(TAG, "FSR falló", e);
            mode = MODE_BILINEAR; // sigue andando sin FSR y muestra el motivo
            cb.onFilterError(e.toString());
        }

        int[] t = new int[1];
        GLES30.glGenTextures(1, t, 0);
        oesTex = t[0];
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);

        for (int i = 0; i < low.length; i++) {
            low[i] = Gl.target(srcW, srcH, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        }
        if (maxMult > 1) {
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
        resize(w, h);
        pairStart = 0;
        tick(); // empieza a medir el vsync real
        if (frames > 0) {
            upscale(curSlot);
            if (fg != null && frames > 1) upscale(prevSlot);
            showReal(curSlot);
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
        for (int i = 0; i < up.length; i++) {
            if (up[i] != null) up[i].delete();
            up[i] = null;
        }
        if (generated != null) generated.delete();
        generated = null;
        boolean keepUpscaled = mode == MODE_EASU_RCAS || (mode == MODE_EASU && fg != null);
        if (!keepUpscaled) return;
        for (int i = 0; i < up.length; i++) {
            // Sin generación solo se usa curSlot
            if (fg != null || i == curSlot) up[i] = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        }
        if (fg != null && mode == MODE_EASU_RCAS) {
            generated = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        }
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
        for (int i = 0; i < n; i++) st.updateTexImage();
        st.getTransformMatrix(stm);

        boolean visible = window != EGL14.EGL_NO_SURFACE;
        if (fg == null || !visible) { // camino directo, sin agregar latencia
            copy(curSlot);
            frames = 1;
            pairStart = 0;
            lastUnique = visible ? arrival : 0;
            if (fg != null) fg.reset();
            if (visible) {
                realCount++;
                upscale(curSlot);
                showReal(curSlot);
                report();
            }
            return;
        }

        int slot = spareSlot;
        copy(slot);
        fg.pyramid(slot, low[slot].tex);
        if (frames > 0 && lastUnique != 0 && fg.isDuplicate(slot, curSlot)) { // el juego repitió la imagen
            report();
            return;
        }

        long gap = arrival - lastUnique;
        lastUnique = arrival;
        realCount++;
        if (frames == 0 || gap > PAUSE_NS) {
            frames = 0;
            nIntervals = 0;
            pairStart = 0;
            fg.reset();
        } else {
            intervals[nIntervals++ % intervals.length] = gap;
        }
        updateRate();
        if (mult >= 2 && frames > 0) {
            fg.estimate(curSlot, slot, low[curSlot].tex, low[slot].tex);
        } else {
            fg.reset();
        }
        upscale(slot);

        int old = prevSlot;
        prevSlot = curSlot;
        curSlot = slot;
        spareSlot = old;
        frames = Math.min(frames + 1, 1000);
        shown = -1;
        midShown = false;

        tick();
        if (mult >= 2 && frames >= 2) {
            schedule();
        } else {
            pairStart = 0;
            showReal(curSlot);
        }
        report();
    }

    /** Período del juego (mediana, para ignorar tirones) y cuántas imágenes entran en cada uno. */
    private void updateRate() {
        int n = Math.min(nIntervals, intervals.length);
        mult = 1;
        if (n < 2) return;
        long[] sorted = Arrays.copyOf(intervals, n);
        Arrays.sort(sorted);
        period = sorted[n / 2];
        if (fixedRate) {
            mult = maxMult;
            return;
        }
        mult = (int) Math.max(1, Math.min(maxMult, Math.floor(period / (double) vsync + 0.35)));
    }

    // ---------------------------------------------------------------- ritmo

    /**
     * Fija cuándo empieza el par actual: el primer intermedio sale en el próximo vsync y el frame
     * real queda (mult-1)/mult de período después. Se corrige de a poco para absorber el jitter.
     */
    private void schedule() {
        long next = lastVsync == 0 ? arrival
                : lastVsync + (Math.floorDiv(arrival - lastVsync, vsync) + 1) * vsync;
        long target = next - period / mult;
        if (pairStart == 0) {
            pairStart = target;
            return;
        }
        long predicted = pairStart + period;
        long error = target - predicted;
        pairStart = Math.abs(error) > period / 2 ? target : predicted + error / 4;
    }

    private void tick() {
        if (ticking || released) return;
        ticking = true;
        choreographer.postFrameCallback(this);
    }

    private void measureVsync(long delta) {
        if (delta < 3_000_000L || delta > 40_000_000L) return;
        vsyncs[nVsyncs++ % vsyncs.length] = delta;
        if (nVsyncs < vsyncs.length) return;
        long[] sorted = vsyncs.clone();
        Arrays.sort(sorted);
        vsync = sorted[1]; // los callbacks salteados dan múltiplos: vale de los más cortos
    }

    @Override
    public void doFrame(long frameTime) {
        ticking = false;
        if (released || window == EGL14.EGL_NO_SURFACE) return;
        measureVsync(frameTime - lastVsync);
        lastVsync = frameTime;
        // Se sigue midiendo el panel mientras el juego dibuje, se esté generando o no
        if (nVsyncs < vsyncs.length || System.nanoTime() - lastUnique < PAUSE_NS) tick();
        if (fg == null || mult < 2 || frames < 2 || pairStart == 0) return;

        if (fixedRate) {
            // Por orden y no por fase: primero el intermedio, medio período después el real.
            // Así el jitter nunca saltea el fotograma generado.
            if (!midShown) {
                showGenerated(0.5f);
                midShown = true;
                midAt = frameTime;
                tick();
            } else if (shown < 1) {
                if (frameTime - midAt >= period / 2 - vsync * 7 / 10) {
                    showReal(curSlot);
                    shown = 1;
                } else {
                    tick();
                }
            }
            return;
        }

        // Fase dentro del par: 0 = frame anterior, 1 = frame actual
        double t = (frameTime - pairStart) / (double) period;
        double ratio = period / (double) vsync;
        if (mult < Math.round(ratio) || Math.abs(ratio - Math.round(ratio)) < 0.2) {
            // Pasos parejos de 1/mult, cada uno durante la misma cantidad de vsyncs
            long hold = Math.max(1, Math.round(ratio / mult));
            t = Math.floor(t * mult + 0.5 / hold) / mult;
        }
        if (t > 0.9) t = 1;
        else if (t < 0.1) t = 0;

        if (t != shown) {
            if (t >= 1) showReal(curSlot);
            else if (t <= 0) showReal(prevSlot);
            else showGenerated((float) t);
            shown = t;
        }
        if (t < 1) tick();
    }

    // ---------------------------------------------------------------- dibujo

    private void copy(int slot) {
        Gl.pass(low[slot]);
        GLES30.glUseProgram(pCopy);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pCopy, "uSt"), 1, false, stm, 0);
        Gl.draw();
    }

    /** EASU una sola vez por frame real; los intermedios se arman a partir de estas imágenes. */
    private void upscale(int slot) {
        if (up[slot] != null) easu(low[slot].tex, up[slot].fbo);
    }

    private int image(int slot) {
        return up[slot] != null ? up[slot].tex : low[slot].tex;
    }

    private void showReal(int slot) {
        if (window == EGL14.EGL_NO_SURFACE) return;
        if (mode == MODE_EASU_RCAS) rcas(image(slot));
        else if (mode == MODE_EASU && up[slot] == null) easu(low[slot].tex, 0);
        else blit(image(slot));
        swap();
    }

    private void showGenerated(float t) {
        if (mode == MODE_EASU_RCAS) {
            // El mismo afilado que los reales, para que no parpadee la nitidez
            fg.interpolate(t, image(prevSlot), image(curSlot), generated.fbo, outW, outH);
            rcas(generated.tex);
        } else {
            fg.interpolate(t, image(prevSlot), image(curSlot), 0, outW, outH);
        }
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
        setEasuUniforms();
        Gl.draw();
    }

    private void rcas(int tex) {
        Gl.pass(0, outW, outH);
        GLES30.glUseProgram(pRcas);
        Gl.texture(0, tex);
        // Igual que FsrRcasCon: el shader de 32 bits solo usa el primer valor.
        GLES30.glUniform4ui(GLES30.glGetUniformLocation(pRcas, "uCon"),
                Float.floatToRawIntBits((float) Math.pow(2, -sharpStops)), 0, 0, 0);
        Gl.draw();
    }

    private void swap() {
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
            if (fg != null) text += mult > 1 ? " · x" + mult : Idioma.t(" · sin generar");
            if (fg != null && fixedRate) {
                text += " fijo";
                // El panel no puede mostrar más imágenes que sus Hz
                if (realCount / seconds * mult > 1e9 / vsync * 1.05) text += Idioma.t(" (el panel no alcanza: limitá los FPS)");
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
