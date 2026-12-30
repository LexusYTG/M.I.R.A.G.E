package com.lexus.m.i.r.a.g.e;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES30;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.content.pm.ActivityInfo;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.LockSupport;

/**
 * Benchmark: cuántos frames entrega el dispositivo en un recorrido fijo por la ciudad, sin generar,
 * con cada SIFG y con GFFP (ver BenchPipeline).
 */
public class BenchActivity extends Activity {
    private static final int BG = 0xFF0B0D14, CARD = 0xFF161A26, LINE = 0xFF262C3D,
            TEXT = 0xFFF2F4FA, DIM = 0xFF8D95AD, A = 0xFF7C5CFF, B = 0xFF2FD6C3;
    private static final long WARMUP_NS = 1_000_000_000L,
            ROUTE_NS = Scene3D.ROUTE_SECONDS * 1_000_000_000L;
    /** FPS del "juego" en las pasadas de GFFP: con 15, los objetivos 30 y 60 dan justo. */
    private static final int GAME_FPS = 15;
    private static final String[] MODES = {"Sin generación", "Mezcla simple", "SIFG 1.0", "SIFG Mini",
            "GFFP entrenamiento", "GFFP 30 + SIFG Mini", "GFFP 60 + SIFG Mini", "GFFP máximo"};
    private static final int TRAIN = 4, P30 = 5, P60 = 6, MAX = 7;

    /** Una configuración medida: fps entregados[modo], 0 pendiente, -1 falló. */
    private static final class Result {
        final String title;
        final double[] fps = new double[MODES.length];
        final String[] value = new String[MODES.length], detail = new String[MODES.length];
        String error;
        Result(String title) { this.title = title; }
    }

    private final List<Result> results = new ArrayList<>(); // solo se toca en el hilo de la UI
    private SharedPreferences prefs;
    private int scale, fullW, fullH;
    private int mult = 2;
    private boolean easu, nearest, rcas, all;
    private volatile Thread worker;
    private volatile boolean cancel;
    private String status = "";
    private Panel panel;
    private SurfaceHolder holder;
    private volatile String live = "";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Idioma.cargar(this);
        prefs = getPreferences(MODE_PRIVATE);
        scale = prefs.getInt("scale", 70);
        easu = prefs.getBoolean("easu", true);
        nearest = prefs.getBoolean("near", false);
        if (nearest) easu = false;
        rcas = prefs.getBoolean("rcas", true);
        all = prefs.getBoolean("all", false);
        mult = prefs.getInt("mult", 2);
        Rect r = getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
        boolean land = getIntent().getBooleanExtra("land", true);
        int shortSide = Math.min(r.width(), r.height()), longSide = Math.max(r.width(), r.height());
        fullW = land ? longSide : shortSide;
        fullH = land ? shortSide : longSide;
        panel = new Panel(this);
        setRequestedOrientation(land ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        SurfaceView screen = new SurfaceView(this);
        holder = screen.getHolder();
        FrameLayout root = new FrameLayout(this);
        root.addView(screen);
        root.addView(panel);
        setContentView(root);
    }

    @Override
    protected void onStop() {
        cancel = true; // en segundo plano las medidas no sirven
        prefs.edit().putInt("scale", scale).putBoolean("easu", easu).putBoolean("near", nearest).putBoolean("rcas", rcas)
                .putBoolean("all", all).putInt("mult", mult).apply();
        super.onStop();
    }

    private static int even(float v) {
        int i = Math.round(v);
        return Math.max(2, i - (i % 2));
    }

    // ---------------------------------------------------------------- medición

    private void startOrStop() {
        if (worker != null) {
            cancel = true;
            return;
        }
        cancel = false;
        results.clear();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        int srcW = even(fullW * scale / 100f), srcH = even(fullH * scale / 100f), pct = scale;
        List<boolean[]> combos = new ArrayList<>(); // {easu, rcas, nearest}
        if (all) {
            for (int i = 0; i < 6; i++) { // bilineal, nearest y EASU, cada uno sin y con RCAS
                combos.add(new boolean[]{i >= 4, (i & 1) == 1, i == 2 || i == 3});
            }
        } else {
            combos.add(new boolean[]{easu, rcas, nearest});
        }
        List<Result> rows = new ArrayList<>();
        for (boolean[] c : combos) {
            // Sin EASU ni Nearest la salida queda en la resolución de render y estira el compositor, como en el visor
            int outW = c[0] || c[2] ? fullW : srcW, outH = c[0] || c[2] ? fullH : srcH;
            rows.add(new Result(String.format(Locale.US, "%s%s · %d %% · %d×%d → %d×%d · x%d",
                    c[0] ? "EASU" : c[2] ? "Nearest" : Idioma.t("Bilineal"), c[1] ? " + RCAS" : "", pct, srcW, srcH, outW, outH, mult)));
        }
        results.addAll(rows);
        worker = new Thread(() -> {
            int done = 0;
            for (int i = 0; i < combos.size() && !cancel; i++) {
                boolean[] c = combos.get(i);
                Result row = rows.get(i);
                for (int mode = 0; mode < MODES.length && !cancel; mode++) {
                    String now = String.format(Locale.US, "%d/%d · %s", ++done,
                            combos.size() * MODES.length, Idioma.t(MODES[mode]));
                    runOnUiThread(() -> {
                        status = now;
                        panel.invalidate();
                    });
                    int w = c[0] || c[2] ? fullW : srcW, h = c[0] || c[2] ? fullH : srcH;
                    runOnUiThread(() -> holder.setFixedSize(w, h)); // como el visor
                    SystemClock.sleep(600); // un respiro entre pruebas, por el calor
                    double fps;
                    String[] text = new String[2]; // {resultado, detalle}
                    String error = null;
                    try {
                        fps = measure(srcW, srcH, w, h, c[0], c[2], c[1], mode, text);
                    } catch (RuntimeException | OutOfMemoryError e) {
                        Log.e("MIRAGE", "Falló el benchmark", e);
                        fps = -1;
                        error = Idioma.t(MODES[mode]) + ": " + e.getMessage();
                    }
                    double value = fps;
                    String why = error;
                    int m = mode;
                    runOnUiThread(() -> {
                        row.fps[m] = value;
                        row.value[m] = text[0];
                        row.detail[m] = text[1];
                        if (why != null) row.error = why;
                        panel.invalidate();
                    });
                }
            }
            runOnUiThread(() -> {
                worker = null;
                status = "";
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                panel.invalidate();
            });
        }, "mirage-bench");
        worker.start();
    }

    /** FPS entregados en el recorrido, con un contexto GL propio. 0 si se canceló. */
    private double measure(int srcW, int srcH, int outW, int outH, boolean easu, boolean nearest, boolean rcas,
                           int mode, String[] text) {
        EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        EGL14.eglInitialize(display, version, 0, version, 1);
        int[] wanted = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, count, 0) || count[0] == 0) {
            throw new RuntimeException("EGL config");
        }
        EGLContext context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
        EGLSurface surface = EGL14.eglCreateWindowSurface(display, configs[0], holder.getSurface(),
                new int[]{EGL14.EGL_NONE}, 0);
        try {
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) throw new RuntimeException("EGL");
            EGL14.eglSwapInterval(display, 0);
            Runnable swap = () -> EGL14.eglSwapBuffers(display, surface);
            progress(mode, 0, 0); // que se vea en qué pasada está desde el principio
            Log.i("MIRAGE", "Benchmark: " + MODES[mode]);
            double fps;
            if (mode < TRAIN) {
                BenchPipeline pipe = new BenchPipeline(srcW, srcH, outW, outH, easu, nearest, rcas, mode);
                pipe.mult = mult;
                fps = route(pipe, swap, mode, text);
            } else {
                boolean raw = mode == MAX; // el algoritmo solo: sin SIFG ni filtros
                BenchPipeline pipe = new BenchPipeline(srcW, srcH, outW, outH, !raw && easu, !raw && nearest,
                        !raw && rcas, mode == P30 || mode == P60 ? BenchPipeline.MINI : BenchPipeline.NONE);
                pipe.mult = mult;
                fps = gffpRoute(pipe, srcW, srcH, swap, mode, text);
            }
            int e = GLES30.glGetError();
            if (e != GLES30.GL_NO_ERROR) throw new RuntimeException("GL 0x" + Integer.toHexString(e));
            return cancel ? 0 : fps;
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(display, surface);
            EGL14.eglDestroyContext(display, context); // libera todo lo que creó la prueba
            EGL14.eglReleaseThread();
        }
    }

    /** Recorrido sin límite de ritmo, con dos frames como mucho en vuelo. */
    private double route(BenchPipeline pipe, Runnable swap, int mode, String[] text) {
        long[] flight = new long[2];
        long warm = System.nanoTime() + WARMUP_NS;
        for (int i = 0; System.nanoTime() < warm && !cancel; i ^= 1) {
            await(flight, i);
            pipe.frame(0, swap);
            fence(flight, i);
        }
        GLES30.glFinish();
        long start = System.nanoTime(), since = start, now;
        long game = 0, images = 0, shown = 0;
        for (int i = 0; (now = System.nanoTime()) - start < ROUTE_NS && !cancel; i ^= 1) {
            await(flight, i);
            images += pipe.frame((now - start) / 1e9f, swap);
            game++;
            fence(flight, i);
            if (now - since > 500_000_000L) {
                progress(mode, now - start, (images - shown) * 1e9 / (now - since));
                since = now;
                shown = images;
            }
        }
        GLES30.glFinish(); // cuenta hasta que la GPU termina de verdad
        double s = (System.nanoTime() - start) / 1e9;
        text[0] = String.format(Locale.US, "%d frames · %.0f fps", images, images / s);
        text[1] = String.format(Locale.US, "%s %.0f fps", Idioma.t("juego"), game / s);
        return images / s;
    }

    /**
     * Las pasadas de GFFP: el juego entrega {@link #GAME_FPS} y GFFP aprende (TRAIN), completa hasta
     * 30 o 60 con SIFG Mini (P30, P60) o predice todo lo que pueda (MAX).
     */
    private double gffpRoute(BenchPipeline pipe, int srcW, int srcH, Runnable swap, int mode, String[] text) {
        int target = mode == P60 ? 60 : 30;
        boolean train = mode == TRAIN, normal = mode == P30 || mode == P60;
        SharedPreferences profile = getSharedPreferences("bench_gffp", MODE_PRIVATE);
        Gffp gffp = new Gffp(srcW, srcH, target, profile, "bench", new Finger(), 0, -1, 1f, train);
        // Con límite: las imágenes salen repartidas, como mucho target × mult por segundo
        long step = normal ? 1_000_000_000L / (target * mult) : 0;
        long[] due = new long[1], delivered = new long[1];
        Runnable present = () -> {
            if (step > 0) {
                long now;
                while ((now = System.nanoTime()) < due[0]) LockSupport.parkNanos(due[0] - now);
                due[0] = Math.max(due[0] + step, now);
            }
            swap.run();
            delivered[0]++;
        };
        Load gffpGpu = train ? new Load() : null;
        Load total = new Load();
        long[] flight = new long[2];
        long start = System.nanoTime(), since = start, nextReal = start, now, real = 0, predicted = 0, shown = 0;
        for (int i = 0; (now = System.nanoTime()) - start < ROUTE_NS && !cancel; ) {
            long at = 0;
            boolean isReal = now >= nextReal;
            if (!isReal && normal) {
                at = gffp.due(now);
                if (at != 0) gffp.done();
            }
            if (isReal || at != 0 || mode == MAX) {
                if (!train) await(flight, i);
                Gl.Target out = pipe.next();
                boolean ready = true;
                if (isReal) {
                    nextReal = Math.max(nextReal + 1_000_000_000L / GAME_FPS, now);
                    if (train) total.begin();
                    pipe.game((now - start) / 1e9f, out);
                    if (train) total.end();
                    if (train) gffpGpu.begin();
                    gffp.real(out.tex, now);
                    if (train) gffpGpu.end();
                    real++;
                } else {
                    ready = gffp.predict(mode == MAX ? now : at, out);
                    if (ready) predicted++;
                }
                if (ready) {
                    if (train) total.begin();
                    pipe.emit(present);
                    if (train) total.end();
                    if (!train) {
                        fence(flight, i);
                        i ^= 1;
                    }
                }
            } else {
                LockSupport.parkNanos(1_000_000L);
            }
            total.sample();
            if (now - since > 500_000_000L) {
                progress(mode, now - start, (delivered[0] - shown) * 1e9 / (now - since));
                since = now;
                shown = delivered[0];
            }
        }
        GLES30.glFinish();
        long elapsed = System.nanoTime() - start;
        double s = elapsed / 1e9;
        if (train) {
            gffp.finishTraining();
            gffp.save();
            text[0] = String.format(Locale.US, "%d %% · CPU %.0f %% · RAM %d MB", Math.min(100, gffp.progress()),
                    total.cpu(), total.peakMb());
            text[1] = String.format(Locale.US, "GPU (~): GFFP %.0f %% + %s %.0f %% · RAM ~%d MB · %d frames",
                    gffpGpu.gpu(elapsed), Idioma.t("juego"), total.gpu(elapsed),
                    total.averageMb(), delivered[0]);
        } else {
            text[0] = String.format(Locale.US, "%d frames · %.0f fps", delivered[0], delivered[0] / s);
            text[1] = String.format(Locale.US, "base %.0f (%.0f real + %.0f GFFP) · CPU %.0f %% · RAM %d MB",
                    (real + predicted) / s, real / s, predicted / s, total.cpu(), total.peakMb());
        }
        return delivered[0] / s;
    }

    private static void await(long[] flight, int i) {
        if (flight[i] == 0) return;
        GLES30.glClientWaitSync(flight[i], GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 1_000_000_000L);
        GLES30.glDeleteSync(flight[i]);
        flight[i] = 0;
    }

    private static void fence(long[] flight, int i) {
        flight[i] = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        GLES30.glFlush();
    }

    private void progress(int mode, long at, double fps) {
        live = String.format(Locale.US, "%s · %d/%d s · %.0f fps", Idioma.t(MODES[mode]),
                at / 1_000_000_000L, Scene3D.ROUTE_SECONDS, fps);
        runOnUiThread(panel::invalidate);
    }

    private void copyResults() {
        StringBuilder s = new StringBuilder("M.I.R.A.G.E benchmark · " + Build.MANUFACTURER + " " + Build.MODEL + "\n");
        for (Result r : results) {
            s.append('\n').append(r.title).append('\n');
            for (int m = 0; m < MODES.length; m++) {
                if (r.value[m] != null) s.append("  ").append(Idioma.t(MODES[m])).append(": ").append(r.value[m])
                        .append(" (").append(r.detail[m]).append(")\n");
            }
            if (r.error != null) s.append("  ").append(r.error).append('\n');
        }
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("benchmark", s));
        Toast.makeText(this, Idioma.t("Copiado"), Toast.LENGTH_SHORT).show();
    }

    // ---------------------------------------------------------------- interfaz

    /** Dibujada a mano, como la del menú principal. */
    private final class Panel extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d = getResources().getDisplayMetrics().density;
        private final int slop = ViewConfiguration.get(BenchActivity.this).getScaledTouchSlop();
        private final List<RectF> areas = new ArrayList<>();
        private final List<Runnable> actions = new ArrayList<>();
        private final RectF slider = new RectF();
        private float scroll, max, y, left, width, top, bottom, downX, downY, lastY;
        private boolean moved, sliding;

        Panel(Context c) {
            super(c);
            setBackgroundColor(BG);
        }

        @Override public WindowInsets onApplyWindowInsets(WindowInsets in) {
            Insets s = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            top = s.top;
            bottom = s.bottom;
            setPadding(s.left, 0, s.right, 0);
            invalidate();
            return in;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX(), ey = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    downX = x;
                    downY = lastY = ey;
                    moved = false;
                    sliding = worker == null && slider.contains(x, ey);
                }
                case MotionEvent.ACTION_MOVE -> {
                    float dx = Math.abs(x - downX), dy = Math.abs(ey - downY);
                    if (!moved && (dx > slop || dy > slop)) {
                        moved = true;
                        if (dy > dx) sliding = false; // de costado mueve el deslizador; si no, la pantalla
                    }
                    if (moved && sliding) slide(x);
                    else if (moved) scroll = Math.max(0, Math.min(max, scroll + lastY - ey));
                    lastY = ey;
                    invalidate();
                }
                case MotionEvent.ACTION_UP -> {
                    if (moved) break;
                    if (sliding) slide(x);
                    for (int i = 0; i < areas.size(); i++) {
                        if (areas.get(i).contains(x, ey)) {
                            performClick();
                            actions.get(i).run();
                            break;
                        }
                    }
                    invalidate();
                }
                default -> { }
            }
            return true;
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        private void slide(float x) {
            float f = Math.max(0, Math.min(1, (x - slider.left - 12 * d) / (slider.width() - 24 * d)));
            scale = 30 + Math.round(14 * f) * 5;
        }

        private void hit(RectF r, Runnable run) {
            areas.add(r);
            actions.add(run);
        }

        private RectF row(float h) {
            RectF r = new RectF(left, y, left + width, y + h * d);
            y = r.bottom + 8 * d;
            return r;
        }

        private void box(Canvas c, RectF r, int color) {
            p.setColor(color);
            c.drawRoundRect(r, 14 * d, 14 * d, p);
        }

        private void text(Canvas c, String s, float x, float base, float size, int color, boolean bold, float room) {
            p.setTextSize(size * d);
            p.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
            while (size > 8 && p.measureText(s) > room) p.setTextSize(--size * d); // se achica hasta entrar
            p.setColor(color);
            c.drawText(s, x, base, p);
        }

        private void option(Canvas c, RectF r, String name, boolean on, Runnable run) {
            box(c, r, on ? LINE : CARD);
            text(c, name, r.left + 14 * d, r.centerY() + 5 * d, 15, on ? TEXT : DIM, true, r.width() - 40 * d);
            p.setColor(on ? B : LINE);
            c.drawCircle(r.right - 18 * d, r.centerY(), 7 * d, p);
            if (worker == null) hit(r, run);
        }

        @Override protected void onDraw(Canvas c) {
            areas.clear();
            actions.clear();
            width = Math.min(getWidth() - getPaddingLeft() - getPaddingRight() - 32 * d, 520 * d);
            left = (getWidth() - width) / 2;
            c.save();
            c.clipRect(0, top, getWidth(), getHeight() - bottom);
            setBackgroundColor(worker == null ? BG : Color.TRANSPARENT);
            if (worker != null) { // corriendo: solo el contador sobre la escena
                RectF bar = new RectF(left, top + 8 * d, left + width, top + 52 * d);
                box(c, bar, 0xC0161A26);
                text(c, live, bar.left + 12 * d, bar.centerY() + 5 * d, 14, TEXT, true, width - 110 * d);
                text(c, "■ " + Idioma.t("Detener"), bar.right - 90 * d, bar.centerY() + 5 * d, 14, B, true, 80 * d);
                hit(bar, BenchActivity.this::startOrStop);
                c.restore();
                return;
            }
            y = top + 12 * d - scroll;

            RectF head = row(44);
            text(c, "‹  Benchmark", head.left, head.centerY() + 8 * d, 22, TEXT, true, width);
            hit(head, BenchActivity.this::finish);

            RectF scalers = row(48);
            float third = (width - 16 * d) / 3;
            boolean free = !all;
            RectF s0 = new RectF(left, scalers.top, left + third, scalers.bottom);
            RectF s1 = new RectF(s0.right + 8 * d, scalers.top, s0.right + 8 * d + third, scalers.bottom);
            RectF s2 = new RectF(s1.right + 8 * d, scalers.top, left + width, scalers.bottom);
            option(c, s0, Idioma.t("Bilineal"), free && !easu && !nearest,
                    () -> { easu = nearest = false; all = false; });
            option(c, s1, "Nearest", free && nearest, () -> { nearest = true; easu = false; all = false; });
            option(c, s2, "EASU", free && easu, () -> { easu = true; nearest = false; all = false; });
            option(c, row(48), "RCAS", free && rcas, () -> { rcas = !rcas; all = false; });
            option(c, row(48), Idioma.t("Todas las combinaciones"), all, () -> all = !all);
            option(c, row(48), Idioma.t("Multiplicador") + ": x" + mult, mult > 2,
                    () -> mult = mult == 4 ? 2 : mult + 1); // tocar recorre x2, x3, x4

            RectF label = row(20);
            text(c, Idioma.t("Resolución de render") + ": " + scale + " % · " + even(fullW * scale / 100f)
                    + "×" + even(fullH * scale / 100f), left, label.bottom - 4 * d, 13, DIM, true, width);
            slider.set(row(36));
            float x0 = slider.left + 12 * d, x1 = slider.right - 12 * d, cy = slider.centerY();
            float x = x0 + (x1 - x0) * (scale - 30) / 70f;
            p.setColor(LINE);
            c.drawRoundRect(x0, cy - 3 * d, x1, cy + 3 * d, 3 * d, 3 * d, p);
            p.setColor(A);
            c.drawRoundRect(x0, cy - 3 * d, x, cy + 3 * d, 3 * d, 3 * d, p);
            p.setColor(TEXT);
            c.drawCircle(x, cy, 11 * d, p);

            RectF go = row(52);
            box(c, go, worker == null ? A : LINE);
            String name = worker == null ? Idioma.t("Iniciar") : Idioma.t("Detener") + "  ·  " + status;
            text(c, name, go.left + 16 * d, go.centerY() + 6 * d, 16, TEXT, true, width - 32 * d);
            hit(go, BenchActivity.this::startOrStop);

            for (Result r : results) draw(c, r);

            if (worker == null && !results.isEmpty()) {
                RectF copy = row(44);
                box(c, copy, CARD);
                text(c, Idioma.t("Copiar resultados"), copy.left + 14 * d, copy.centerY() + 5 * d, 14, TEXT, true, width);
                hit(copy, BenchActivity.this::copyResults);
            }
            for (String line : new String[]{
                    Idioma.t("Recorrido fijo de 15 s: cuentan los frames entregados."),
                    Idioma.t("GFFP: el juego va a 15 fps y predice el resto."),
                    Idioma.t("Bilineal sale en la resolución de render.")}) {
                RectF r = row(14);
                text(c, line, left, r.bottom - 2 * d, 12, DIM, false, width);
            }
            c.restore();
            max = Math.max(0, y + scroll + bottom + 12 * d - getHeight());
            if (scroll > max) {
                scroll = max;
                invalidate();
            }
        }

        private void draw(Canvas c, Result r) {
            y += 6 * d;
            RectF title = row(18);
            text(c, r.title, left, title.bottom - 3 * d, 13, TEXT, true, width);
            double best = 1;
            for (double f : r.fps) best = Math.max(best, f);
            for (int m = 0; m < MODES.length; m++) {
                RectF bar = row(34);
                box(c, bar, CARD);
                double f = r.fps[m];
                if (f > 0) {
                    p.setColor(m == BenchPipeline.NONE ? LINE : Color.argb(110, 124, 92, 255));
                    c.drawRoundRect(bar.left, bar.top, bar.left + (float) (width * f / best), bar.bottom,
                            14 * d, 14 * d, p);
                }
                text(c, Idioma.t(MODES[m]), bar.left + 12 * d, bar.centerY() + 5 * d, 13, TEXT, false, width / 2);
                String value = f < 0 ? "✕" : r.value[m] == null ? "…" : r.value[m];
                text(c, value, bar.left + width / 2, bar.centerY() + 5 * d, 13, TEXT, true, width / 2 - 10 * d);
                if (m >= TRAIN && r.detail[m] != null) {
                    RectF more = row(14);
                    text(c, r.detail[m], left, more.bottom - 3 * d, 11, DIM, false, width);
                }
            }
            if (r.error != null) {
                RectF e = row(16);
                text(c, r.error, left, e.bottom - 3 * d, 12, 0xFFFFB454, false, width);
            }
        }
    }
}
