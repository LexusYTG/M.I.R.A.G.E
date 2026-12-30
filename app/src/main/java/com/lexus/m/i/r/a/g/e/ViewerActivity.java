package com.lexus.m.i.r.a.g.e;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Build;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;
import android.content.ComponentName;
import android.content.ServiceConnection;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.RemoteException;
import android.util.Log;
import android.util.SparseArray;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Display;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.content.pm.ActivityInfo;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import rikka.shizuku.Shizuku;

public class ViewerActivity extends Activity implements ScalerRenderer.Callback, SurfaceHolder.Callback {

    private static final Pattern DISPLAY_ID = Pattern.compile("displayId=(\\d+)");

    private final Handler ui = new Handler(Looper.getMainLooper());
    private ScalerRenderer renderer;
    private TextView stats;
    private IUserService svc;
    private Surface srcSurface;
    // Paso directo: el juego dibuja en la superficie visible, sin pasar por la GPU de la app
    private boolean passthrough;
    private Surface screenSurface;
    private Shizuku.UserServiceArgs args;
    private int displayId = -1;
    private boolean hidden; // en segundo plano: la pantalla virtual queda sin superficie
    private int srcW, srcH;
    private float scale;
    private String pkg, comp;
    private long lastBack;
    private volatile boolean closed; // la actividad se destruyó: dejar de vigilar el juego
    private Display.Mode outMode;
    private int gffp;
    private TextView learn; // botón de aprendizaje de GFFP; desaparece al terminar
    private final SparseArray<float[]> fingers = new SparseArray<>(); // dedos que pueden mover la cámara

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            svc = IUserService.Stub.asInterface(binder);
            ui.post(ViewerActivity.this::maybeStart);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            svc = null;
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Idioma.cargar(this);
        pkg = getIntent().getStringExtra("pkg");
        comp = getIntent().getStringExtra("comp");
        scale = getIntent().getFloatExtra("scale", 0.7f);
        boolean easu = getIntent().getBooleanExtra("easu", true);
        boolean rcas = getIntent().getBooleanExtra("rcas", true);
        boolean nearest = getIntent().getBooleanExtra("nearest", false);
        boolean land = getIntent().getBooleanExtra("land", false);

        setRequestedOrientation(land
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);

        Rect bounds = getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
        int shortSide = Math.min(bounds.width(), bounds.height());
        int longSide = Math.max(bounds.width(), bounds.height());
        int fullW = land ? longSide : shortSide;
        int fullH = land ? shortSide : longSide;
        srcW = even(fullW * scale);
        srcH = even(fullH * scale);

        boolean showStats = getIntent().getBooleanExtra("fps", false);
        int target = getIntent().getIntExtra("target", 0); // 0 = adaptativo
        outMode = pickMode(target);
        boolean interpolate = getIntent().getBooleanExtra("gen", false); // SIFG o mezcla elegidos
        gffp = getIntent().getIntExtra("gffp", 0); // fps a completar prediciendo; 0 = apagado
        boolean hold = gffp > 0 && !interpolate;    // solo GFFP
        boolean gen = interpolate || gffp > 0;
        if (hold) target = Math.round(outMode.getRefreshRate());
        // Sin EASU ni Nearest se dibuja a resolución de origen y estira el compositor.
        // Sin RCAS, generación ni contador, no queda nada que hacer en el medio.
        boolean compositorScales = !easu && !nearest;
        passthrough = compositorScales && !rcas && !gen && !showStats;
        renderer = new ScalerRenderer(srcW, srcH, easu, nearest, rcas, 0.25f,
                gen, getIntent().getBooleanExtra("genfirst", false), target, getIntent().getIntExtra("mult", 4),
                getIntent().getBooleanExtra("fgq", false), hold || getIntent().getBooleanExtra("lite", false),
                getIntent().getBooleanExtra("mini", false),
                showStats, outMode.getRefreshRate(), this);
        if (gffp > 0) renderer.gffp(gffp, hold, getSharedPreferences("gffp", MODE_PRIVATE), pkg,
                getIntent().getIntExtra("gffpdelay", 60), getIntent().getIntExtra("gffptrain", 60),
                getIntent().getIntExtra("gffpboost", 125) / 100f,
                b == null && getIntent().getBooleanExtra("relearn", false));
        SurfaceView screen = new SurfaceView(this);
        screen.getHolder().addCallback(this);
        if (compositorScales) screen.getHolder().setFixedSize(srcW, srcH);
        if (passthrough) screen.getHolder().setFormat(PixelFormat.RGBA_8888);
        screen.setOnTouchListener(this::onTouch);
        FrameLayout root = new FrameLayout(this);
        root.addView(screen);
        if (showStats) {
            stats = new TextView(this);
            stats.setTextColor(0xFFFFFFFF);
            stats.setBackgroundColor(0x99000000);
            stats.setTextSize(11);
            stats.setPadding(12, 4, 12, 4);
            FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
            int margin = Math.round(28 * getResources().getDisplayMetrics().density);
            at.setMargins(margin, margin / 4, 0, 0);
            root.addView(stats, at);
        }
        if (gffp > 0) {
            learn = new TextView(this);
            learn.setTextColor(0xFFFFFFFF);
            learn.setBackgroundColor(0x99000000);
            learn.setTextSize(13);
            float dp = getResources().getDisplayMetrics().density;
            learn.setPadding((int) (14 * dp), (int) (10 * dp), (int) (14 * dp), (int) (10 * dp));
            learn.setVisibility(View.GONE);
            learn.setOnClickListener(v -> renderer.startTraining());
            // Mantener apretado: un toque sin querer jugando no corta el aprendizaje
            learn.setOnLongClickListener(v -> {
                renderer.finishTraining();
                return true;
            });
            FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            at.topMargin = (int) (8 * dp);
            root.addView(learn, at);
        }
        setContentView(root);
        // Los toques llegan apenas ocurren, sin agruparlos por vsync
        screen.post(() -> screen.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER));
        renderer.start();

        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setDecorFitsSystemWindows(false);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.preferredRefreshRate = outMode.getRefreshRate();
        lp.preferredDisplayModeId = outMode.getModeId();
        getWindow().setAttributes(lp);
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }

        args = new Shizuku.UserServiceArgs(new ComponentName(getPackageName(), UserService.class.getName()))
                .daemon(false)
                .processNameSuffix("service")
                .version(3);
        Shizuku.bindUserService(args, conn);
    }

    /**
     * Modo de pantalla (a la resolución actual) para presentar. Con objetivo, el más rápido que sea
     * múltiplo suyo, para repartir parejo (90 fps en 90 Hz, no en 120); si no, el más rápido.
     */
    private Display.Mode pickMode(int target) {
        Display d = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        Display.Mode now = d.getMode(), fastest = now, exact = null;
        for (Display.Mode m : d.getSupportedModes()) {
            if (m.getPhysicalWidth() != now.getPhysicalWidth()
                    || m.getPhysicalHeight() != now.getPhysicalHeight()) continue;
            float hz = m.getRefreshRate();
            if (hz > fastest.getRefreshRate()) fastest = m;
            if (target <= 0) continue;
            float times = hz / target;
            if (times > 0.98f && Math.abs(times - Math.round(times)) < 0.03f
                    && (exact == null || hz > exact.getRefreshRate())) {
                exact = m;
            }
        }
        return exact != null ? exact : fastest;
    }

    private static int even(float v) {
        int i = Math.round(v);
        return Math.max(2, i - (i % 2));
    }

    /** Se llama desde el hilo GL. */
    @Override
    public void onSourceSurface(Surface s) {
        ui.post(() -> {
            srcSurface = s;
            maybeStart();
        });
    }

    /** Se llama desde el hilo GL. */
    @Override
    public void onStats(String text) {
        ui.post(() -> {
            if (stats != null) stats.setText(text);
        });
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        holder.getSurface().setFrameRate(outMode.getRefreshRate(), Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (!passthrough) {
            renderer.setWindow(holder.getSurface(), width, height);
            return;
        }
        screenSurface = holder.getSurface();
        retarget();
        maybeStart();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        if (!passthrough) {
            renderer.removeWindow();
            return;
        }
        screenSurface = null;
        retarget(); // el juego vuelve a dibujar en la superficie interna, que lo descarta
    }

    /** Destino de la pantalla virtual: la superficie visible en paso directo, si no la del renderer. */
    private Surface target() {
        if (hidden) return null; // pantalla apagada: el juego deja de dibujar, sin cerrarse
        return screenSurface != null ? screenSurface : srcSurface;
    }

    private void retarget() {
        if (svc == null || displayId < 0) return;
        try {
            svc.setSurface(target());
        } catch (RemoteException | RuntimeException e) {
            Log.w("MIRAGE", "No se pudo cambiar el destino de la pantalla", e);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        hidden = false;
        retarget();
    }

    @Override
    protected void onStop() {
        hidden = true;
        retarget();
        super.onStop();
    }

    /** Se llama desde el hilo GL. */
    @Override
    public void onFilterError(String log) {
        ui.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            TextView tv = new TextView(this);
            tv.setText(log);
            tv.setTextIsSelectable(true);
            tv.setPadding(32, 32, 32, 32);
            ScrollView sv = new ScrollView(this);
            sv.addView(tv);
            new AlertDialog.Builder(this)
                    .setTitle(Idioma.t("Falló un filtro de video"))
                    .setView(sv)
                    .setPositiveButton("OK", null)
                    .show();
        });
    }

    private void maybeStart() {
        if (displayId >= 0 || srcSurface == null || svc == null) return;
        int dpi = Math.max(60, Math.round(getResources().getDisplayMetrics().densityDpi * scale));
        try {
            displayId = svc.createDisplay(srcW, srcH, dpi, target());
        } catch (Exception e) {
            Toast.makeText(this, Idioma.t("No se pudo crear la pantalla virtual: ") + e, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        final IUserService s = svc;
        final int id = displayId;
        new Thread(() -> {
            try {
                s.shell("am force-stop '" + pkg + "'");
                String r = s.shell("am start --display " + id + " -n '" + comp + "'");
                if (r.contains("Error") || r.contains("Exception") || r.contains("Permission")) {
                    ui.post(() -> Toast.makeText(this, r, Toast.LENGTH_LONG).show());
                }
                watchGame(s, id);
            } catch (RemoteException ignored) {
            }
        }).start();
    }

    /** Si la pantalla virtual se queda sin tareas (el juego se cerró), vuelve al menú. */
    private void watchGame(IUserService s, int id) throws RemoteException {
        boolean seen = false;
        int missing = 0;
        while (!closed && missing < 3) {
            SystemClock.sleep(1000);
            boolean here = false, alive = false;
            for (String line : s.shell("am stack list").split("\n")) {
                Matcher m = DISPLAY_ID.matcher(line);
                if (m.find()) here = Integer.parseInt(m.group(1)) == id;
                if (here && line.contains("taskId=")) alive = true;
            }
            seen |= alive;
            missing = seen && !alive ? missing + 1 : 0;
        }
        if (!closed) ui.post(this::finish);
    }

    private boolean onTouch(View v, MotionEvent ev) {
        if (svc == null || displayId < 0 || v.getWidth() == 0 || v.getHeight() == 0) return true;
        if (gffp > 0) trackFinger(v, ev);
        MotionEvent c = MotionEvent.obtain(ev);
        Matrix m = new Matrix();
        m.setScale((float) srcW / v.getWidth(), (float) srcH / v.getHeight());
        c.transform(m);
        try {
            svc.inject(c, displayId);
        } catch (RemoteException ignored) {
        }
        c.recycle();
        return true;
    }

    /** Pista para GFFP: cuánto se arrastran los dedos que no empezaron en la zona de la palanca. */
    private void trackFinger(View v, MotionEvent ev) {
        int action = ev.getActionMasked(), i = ev.getActionIndex();
        if (action == MotionEvent.ACTION_DOWN) fingers.clear(); // gesto nuevo: nada de restos
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            // Abajo a la izquierda suele estar la palanca de movimiento, que no gira la cámara
            if (ev.getX(i) >= v.getWidth() / 2f || ev.getY(i) <= v.getHeight() / 2f) {
                fingers.put(ev.getPointerId(i), new float[]{ev.getX(i), ev.getY(i)});
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            float dx = 0, dy = 0;
            for (int k = 0; k < ev.getPointerCount(); k++) {
                float[] last = fingers.get(ev.getPointerId(k));
                if (last == null) continue;
                dx += ev.getX(k) - last[0];
                dy += ev.getY(k) - last[1];
                last[0] = ev.getX(k);
                last[1] = ev.getY(k);
            }
            // En las texturas, y crece hacia arriba
            if (dx != 0 || dy != 0) {
                renderer.finger().move(System.nanoTime(), dx / v.getWidth(), -dy / v.getHeight());
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            fingers.clear();
        } else if (action == MotionEvent.ACTION_POINTER_UP) {
            fingers.remove(ev.getPointerId(i));
        }
    }

    /** Se llama desde el hilo GL. */
    @Override
    public void onTraining(int state, int value) {
        ui.post(() -> {
            if (learn == null) return;
            if (state == Training.DONE) {
                learn.setVisibility(View.GONE);
                return;
            }
            learn.setVisibility(View.VISIBLE);
            learn.setLongClickable(state == Training.LEARNING);
            boolean manualStop = getIntent().getIntExtra("gffptrain", 60) < 0;
            learn.setText(state == Training.LEARNING
                    ? manualStop
                    ? String.format(Locale.US, Idioma.t("Aprendiendo %d:%02d · mantené para terminar"), value / 60, value % 60)
                    : String.format(Locale.US, Idioma.t("Aprendiendo %d %% · mantené para terminar"), value)
                    : value < 0 ? Idioma.t("Tocá para aprender")
                    : String.format(Locale.US, Idioma.t("Aprende en %d s · tocá para empezar"), value));
        });
    }

    /** Se llama desde el hilo GL. */
    @Override
    public void onNotice(String text) {
        ui.post(() -> {
            if (!isFinishing() && !isDestroyed()) Toast.makeText(this, text, Toast.LENGTH_LONG).show();
        });
    }

    /** Atrás se reenvía al juego; dos veces seguidas (1,5 s) salen de M.I.R.A.G.E. */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() { // solo Android 11 y 12
        handleBack();
    }

    private void handleBack() {
        long now = System.currentTimeMillis();
        if (now - lastBack < 1500) {
            finish();
            return;
        }
        lastBack = now;
        if (svc != null && displayId >= 0) {
            try {
                svc.key(KeyEvent.KEYCODE_BACK, displayId);
            } catch (RemoteException ignored) {
            }
        }
        Toast.makeText(this, Idioma.t("Atrás otra vez para salir"), Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        closed = true;
        final IUserService s = svc;
        final String p = pkg;
        new Thread(() -> {
            try {
                if (s != null) {
                    String r = s.shell("am force-stop '" + p + "' 2>&1; echo salida=$?");
                    Log.i("MIRAGE", "Cerrar " + p + ": " + r.trim());
                    s.releaseDisplay();
                }
            } catch (RemoteException ignored) {
            }
            try {
                Shizuku.unbindUserService(args, conn, true);
            } catch (Throwable ignored) {
            }
        }).start();
        renderer.release();
        super.onDestroy();
    }
}
