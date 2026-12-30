package com.lexus.m.i.r.a.g.e;

import android.app.Activity;
import android.content.*;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.hardware.display.DisplayManager;
import android.os.*;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.*;
import android.widget.OverScroller;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.util.*;
import rikka.shizuku.Shizuku;

/** Interfaz dibujada a mano sobre una sola View: sin widgets del sistema. */
public class MainActivity extends Activity {
    private static final String NOMBRE = "M.I.R.A.G.E";
    private static final int BG = 0xFF0B0D14, CARD = 0xFF161A26, LINE = 0xFF262C3D,
            TEXT = 0xFFF2F4FA, DIM = 0xFF8D95AD, A = 0xFF7C5CFF, B = 0xFF2FD6C3;
    private static final int MIN_TARGET = 30, MAX_TARGET = 240;
    private static final int[] GFFP_FPS = {20, 30, 45, 60}; // hasta cuánto completa la predicción

    private static final class App { String name, pkg, comp; Drawable icon; }
    private static final class Hit { final RectF r; final Runnable run;
        Hit(RectF r, Runnable run) { this.r = r; this.run = run; } }

    private final List<App> apps = new ArrayList<>();
    private SharedPreferences prefs;
    private App app;
    private int scale, target, maxHz; // target 0 = adaptativo
    private boolean gffp;
    private int gffpFps;
    private int gffpDelay, gffpTrain, gffpBoost; // segundos (-1: a mano), segundos, %
    private boolean relearn; // solo para el próximo inicio
    private static final int[] DELAYS = {-1, 0, 30, 60, 120}, TRAINS = {0, 60, 120, -1}, BOOSTS = {100, 125, 150, 175};
    private boolean land, picking, showFps, bilinear, nearest, easu, rcas, fg, mini, lite, genFirst;
    private Ui ui;

    private final Shizuku.OnRequestPermissionResultListener perm = (c, r) -> redraw();
    private final Shizuku.OnBinderReceivedListener received = this::redraw;
    private final Shizuku.OnBinderDeadListener dead = this::redraw;
    private final OnBackInvokedCallback back = () -> pick(false);

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getPreferences(MODE_PRIVATE);
        Idioma.cargar(this);
        scale = prefs.getInt("scale", 70);
        land = prefs.getBoolean("land", true);
        showFps = prefs.getBoolean("fps", true);
        // Los valores por defecto salen de los ajustes de la versión anterior
        int mode = prefs.getInt("mode", 2);
        boolean res = prefs.getBoolean("res", true);
        bilinear = prefs.getBoolean("bil", res && mode == 0);
        nearest = prefs.getBoolean("near", false);
        easu = prefs.getBoolean("easu", res && mode > 0);
        rcas = prefs.getBoolean("rcas", res && mode == 2);
        int gen = prefs.getInt("gen", prefs.getInt("fgm", 0) == 0 ? 0 : 1);
        fg = prefs.getBoolean("fg", gen != 0);
        lite = prefs.getBoolean("lite", false);
        mini = prefs.getBoolean("mini", false);
        genFirst = prefs.getBoolean("genfirst", false);
        gffp = prefs.getBoolean("gffp", false);
        gffpFps = prefs.getInt("gffpfps", 30);
        gffpDelay = prefs.getInt("gffpdelay", 60);
        gffpTrain = prefs.getInt("gffptrain", 60);
        gffpBoost = prefs.getInt("gffpboost", 125);
        maxHz = Math.max(MAX_TARGET, maxRefresh()); // el objetivo puede superar al panel
        target = Math.min(maxHz, prefs.getInt("tgt", gen == 2 ? prefs.getInt("target", 90) : 0));
        PackageManager pm = getPackageManager();
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo ri : pm.queryIntentActivities(i, 0)) {
            if (ri.activityInfo.packageName.equals(getPackageName())) continue;
            App a = new App();
            a.name = ri.loadLabel(pm).toString();
            a.pkg = ri.activityInfo.packageName;
            a.comp = new ComponentName(a.pkg, ri.activityInfo.name).flattenToString();
            a.icon = ri.loadIcon(pm);
            apps.add(a);
            if (a.comp.equals(prefs.getString("comp", ""))) app = a;
        }
        apps.sort(Comparator.comparing(a -> a.name.toLowerCase()));
        ui = new Ui(this);
        setContentView(ui);
        Shizuku.addRequestPermissionResultListener(perm);
        Shizuku.addBinderReceivedListenerSticky(received);
        Shizuku.addBinderDeadListener(dead);
    }

    /** Hz del modo más rápido de la pantalla. */
    private int maxRefresh() {
        Display d = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        Display.Mode now = d.getMode();
        float best = now.getRefreshRate();
        for (Display.Mode m : d.getSupportedModes()) {
            if (m.getPhysicalWidth() == now.getPhysicalWidth()
                    && m.getPhysicalHeight() == now.getPhysicalHeight()) {
                best = Math.max(best, m.getRefreshRate());
            }
        }
        return Math.round(best);
    }

    private void redraw() { runOnUiThread(() -> ui.invalidate()); }

    private void pick(boolean open) {
        if (picking == open) return;
        picking = open;
        ui.scroller.forceFinished(true);
        ui.scroll = 0;
        if (Build.VERSION.SDK_INT >= 33) {
            if (open) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
            else getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        }
        ui.invalidate();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() { if (picking) pick(false); else super.onBackPressed(); }

    private static final int EXPORT = 10, IMPORT = 11;

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    private void exportProfile() {
        if (app == null || !getSharedPreferences("gffp", MODE_PRIVATE).getBoolean(app.pkg + ":done", false)) {
            toast(Idioma.t("Este juego todavía no tiene un perfil entrenado"));
            return;
        }
        prefs.edit().putString("export", app.pkg).apply(); // sobrevive si Android recrea la actividad
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, app.pkg + ".gffp"), EXPORT);
    }

    private void importProfile() {
        if (app == null) return;
        prefs.edit().putString("import", app.pkg).apply(); // va al juego elegido, venga de donde venga
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*"), IMPORT);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        SharedPreferences store = getSharedPreferences("gffp", MODE_PRIVATE);
        try {
            if (request == EXPORT) {
                String pkg = prefs.getString("export", ""), model = store.getString(pkg, null);
                if (model == null) return;
                try (java.io.OutputStream out = getContentResolver().openOutputStream(data.getData(), "wt")) {
                    out.write(GffpModel.export(pkg, model).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                toast(Idioma.t("Perfil exportado"));
            } else if (request == IMPORT) {
                byte[] buffer = new byte[1 << 20]; // un perfil x16 ocupa decenas de KB
                int size = 0, read;
                try (java.io.InputStream in = getContentResolver().openInputStream(data.getData())) {
                    while (size < buffer.length && (read = in.read(buffer, size, buffer.length - size)) > 0) size += read;
                }
                String[] file = GffpModel.parse(new String(buffer, 0, size, java.nio.charset.StandardCharsets.UTF_8));
                if (file == null) {
                    toast(Idioma.t("Ese archivo no es un perfil de GFFP"));
                    return;
                }
                String to = prefs.getString("import", file[0]);
                store.edit().putString(to, file[1]).putBoolean(to + ":done", true).remove(to + ":ns").apply();
                relearn = false; // si no, el próximo inicio lo borraría
                ui.invalidate();
                toast(String.format(Locale.US, Idioma.t("Perfil importado: %s"), file[0] + " → " + to));
            }
        } catch (java.io.IOException | RuntimeException e) {
            toast(Idioma.t("No se pudo usar el archivo: ") + e);
        }
    }

    private void launch() {
        App a = app;
        prefs.edit().putInt("scale", scale).putBoolean("land", land).putBoolean("fps", showFps)
                .putBoolean("bil", bilinear).putBoolean("near", nearest).putBoolean("easu", easu).putBoolean("rcas", rcas)
                .putBoolean("fg", fg).putBoolean("lite", lite).putBoolean("mini", mini).putInt("tgt", target).putBoolean("genfirst", genFirst)
                .putBoolean("gffp", gffp).putInt("gffpfps", gffpFps).putInt("gffpdelay", gffpDelay)
                .putInt("gffptrain", gffpTrain).putInt("gffpboost", gffpBoost)
                .putString("comp", a.comp).apply();
        startActivity(new Intent(this, ViewerActivity.class)
                .putExtra("pkg", a.pkg).putExtra("comp", a.comp)
                .putExtra("scale", bilinear || nearest || easu ? scale / 100f : 1f) // sin escalador, 100 %
                .putExtra("nearest", nearest).putExtra("easu", easu).putExtra("rcas", rcas)
                .putExtra("land", land)
                .putExtra("gen", fg || mini || lite).putExtra("lite", lite)
                .putExtra("mini", mini).putExtra("genfirst", genFirst)
                .putExtra("target", target)
                .putExtra("gffp", gffp ? gffpFps : 0)
                .putExtra("gffpdelay", gffpDelay).putExtra("gffptrain", gffpTrain)
                .putExtra("gffpboost", gffpBoost).putExtra("relearn", relearn)
                .putExtra("fps", showFps));
        relearn = false;
    }

    @Override
    protected void onResume() { super.onResume(); ui.invalidate(); }

    @Override
    protected void onDestroy() {
        Shizuku.removeRequestPermissionResultListener(perm);
        Shizuku.removeBinderReceivedListener(received);
        Shizuku.removeBinderDeadListener(dead);
        super.onDestroy();
    }

    private final class Ui extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final List<Hit> hits = new ArrayList<>();
        private final RectF resSlider = new RectF(), fpsSlider = new RectF();
        private final float d = getResources().getDisplayMetrics().density;
        private final int slop;
        private final GestureDetector gestures;
        final OverScroller scroller;
        float scroll;
        private float max, y, left, width, inset, top, bottom, downX, downY;
        private boolean dry;    // pasada de medición: calcula alturas sin dibujar
        private RectF drag;     // deslizador que tiene el dedo
        private boolean sliding;

        Ui(Context c) {
            super(c);
            setBackgroundColor(BG);
            slop = ViewConfiguration.get(c).getScaledTouchSlop();
            scroller = new OverScroller(c);
            gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent e) { scroller.forceFinished(true); return true; }
                @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                    scroll = Math.max(0, Math.min(max, scroll + dy));
                    invalidate();
                    return true;
                }
                @Override public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                    scroller.fling(0, (int) scroll, 0, (int) -vy, 0, 0, 0, (int) max);
                    invalidate();
                    return true;
                }
                @Override public boolean onSingleTapUp(MotionEvent e) {
                    for (Hit h : hits) if (h.r.contains(e.getX(), e.getY())) {
                        performClick();
                        h.run.run();
                        invalidate();
                        break;
                    }
                    return true;
                }
            });
        }

        @Override public WindowInsets onApplyWindowInsets(WindowInsets in) {
            Insets s = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            top = s.top;
            bottom = s.bottom;
            setPadding(s.left, 0, s.right, 0);
            invalidate();
            return in;
        }

        /** Un deslizador solo toma el dedo si se mueve de costado; si no, se desplaza la pantalla. */
        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downX = e.getX();
                downY = e.getY();
                sliding = false;
                drag = picking || downY > getHeight() - bottom - bar() ? null
                        : resSlider.contains(downX, downY) ? resSlider
                        : fpsSlider.contains(downX, downY) ? fpsSlider : null;
                gestures.onTouchEvent(e);
                return true;
            }
            if (drag == null) return gestures.onTouchEvent(e);
            if (action == MotionEvent.ACTION_CANCEL) {
                drag = null;
                return gestures.onTouchEvent(e);
            }
            float dx = Math.abs(e.getX() - downX), dy = Math.abs(e.getY() - downY);
            if (!sliding && dy > slop && dy > dx) {
                drag = null;
                return gestures.onTouchEvent(e);
            }
            if (!sliding && (dx > slop || action == MotionEvent.ACTION_UP)) {
                sliding = true;
                MotionEvent cancel = MotionEvent.obtain(e);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                gestures.onTouchEvent(cancel);
                cancel.recycle();
            }
            if (sliding) slide(drag, e.getX());
            if (action == MotionEvent.ACTION_UP) drag = null;
            return true;
        }

        private void slide(RectF slider, float x) {
            float f = Math.max(0, Math.min(1, (x - slider.left - 12 * d) / (slider.width() - 24 * d)));
            if (slider == resSlider) scale = 30 + Math.round(14 * f) * 5;
            else {
                int i = Math.round(f * (targetSteps() + 1)); // la primera posición es "adaptativo"
                target = i == 0 ? 0 : Math.min(maxHz, MIN_TARGET + (i - 1) * 5);
            }
            invalidate();
        }

        @Override public void computeScroll() {
            if (scroller.computeScrollOffset()) {
                scroll = scroller.getCurrY();
                invalidate();
            }
        }

        // ------------------------------------------------------------ piezas

        private void box(Canvas c, RectF r, int color) {
            if (dry) return;
            p.setColor(color);
            c.drawRoundRect(r, 18 * d, 18 * d, p);
        }

        private void gradient(Canvas c, RectF r, float radius) {
            if (dry) return;
            p.setColor(Color.WHITE);
            p.setShader(new LinearGradient(r.left, r.top, r.right, r.bottom, A, B, Shader.TileMode.CLAMP));
            c.drawRoundRect(r, radius, radius, p);
            p.setShader(null);
        }

        private void font(float size, boolean bold) {
            p.setTextSize(size * d);
            p.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        }

        private void text(Canvas c, String s, float x, float base, float size, int color, boolean bold) {
            if (dry) return;
            font(size, bold);
            p.setColor(color);
            float room = left + width - inset - x - 8 * d;
            int n = p.breakText(s, true, room, null);
            c.drawText(n < s.length() ? s.substring(0, Math.max(0, n - 1)) + "…" : s, x, base, p);
        }

        private void hit(RectF r, Runnable run) {
            if (!dry) hits.add(new Hit(r, run));
        }

        private RectF row(float h) {
            RectF r = new RectF(left + inset, y, left + width - inset, y + h * d);
            y = r.bottom + 10 * d;
            return r;
        }

        /** Tarjeta de un tema. El contenido se recorre dos veces: para medirlo y para dibujarlo. */
        private void card(Canvas c, Runnable content) {
            float start = y;
            inset = 14 * d;
            dry = true;
            y = start + 16 * d;
            content.run();
            float end = y + 4 * d; // la última fila ya deja 10 dp
            dry = false;
            box(c, new RectF(left, start, left + width, end), CARD);
            y = start + 16 * d;
            content.run();
            y = end + 12 * d;
            inset = 0;
        }

        private void heading(Canvas c, String s) {
            text(c, s, left + inset + 2 * d, y + 16 * d, 17, TEXT, true);
            y += 30 * d;
        }

        private void label(Canvas c, String s) {
            text(c, s, left + inset + 2 * d, y + 13 * d, 13, DIM, true);
            y += 22 * d;
        }

        /** Explicación que ocupa las líneas que necesite. */
        private void note(Canvas c, String s) {
            tp.setTextSize(13 * d);
            tp.setColor(DIM);
            int w = Math.max(1, (int) (width - 2 * inset - 4 * d));
            StaticLayout lines = StaticLayout.Builder.obtain(s, 0, s.length(), tp, w).build();
            if (!dry) {
                c.save();
                c.translate(left + inset + 2 * d, y);
                lines.draw(c);
                c.restore();
            }
            y += lines.getHeight() + 10 * d;
        }

        private void segments(Canvas c, String[] names, int selected, java.util.function.IntConsumer set) {
            RectF r = row(48);
            box(c, r, BG);
            float w = r.width() / names.length;
            for (int i = 0; i < names.length; i++) {
                int n = i;
                RectF s = new RectF(r.left + w * i, r.top, r.left + w * (i + 1), r.bottom);
                RectF in = new RectF(s);
                in.inset(4 * d, 4 * d);
                if (i == selected) gradient(c, in, 14 * d);
                float size = 14;
                font(size, true);
                while (size > 9 && p.measureText(names[i]) > w - 12 * d) font(--size, true);
                float tw = p.measureText(names[i]);
                text(c, names[i], s.centerX() - tw / 2 - d, s.centerY() + 5 * d, size,
                        i == selected ? BG : DIM, true);
                hit(s, () -> set.accept(n));
            }
        }

        private int targetSteps() {
            return (maxHz - MIN_TARGET + 4) / 5;
        }

        private void toggle(Canvas c, String name, boolean on, Runnable flip) {
            RectF r = row(48);
            box(c, r, BG);
            float size = 15;
            font(size, true);
            while (size > 9 && p.measureText(name) > r.width() - 90 * d) font(--size, true);
            text(c, name, r.left + 14 * d, r.centerY() + 5 * d, size, on ? TEXT : DIM, true);
            RectF track = new RectF(r.right - 58 * d, r.centerY() - 13 * d, r.right - 12 * d, r.centerY() + 13 * d);
            hit(r, flip);
            if (dry) return;
            if (on) {
                gradient(c, track, 13 * d);
            } else {
                p.setColor(LINE);
                c.drawRoundRect(track, 13 * d, 13 * d, p);
            }
            p.setColor(TEXT);
            c.drawCircle(on ? track.right - 13 * d : track.left + 13 * d, track.centerY(), 10 * d, p);
        }

        private void slider(Canvas c, RectF area, float fraction, boolean active) {
            RectF r = row(36);
            if (active) area.set(r);
            if (dry) return;
            float x0 = r.left + 12 * d, x1 = r.right - 12 * d, cy = r.centerY();
            float x = x0 + (x1 - x0) * fraction;
            p.setColor(LINE);
            c.drawRoundRect(x0, cy - 3 * d, x1, cy + 3 * d, 3 * d, 3 * d, p);
            if (active) gradient(c, new RectF(x0, cy - 3 * d, x, cy + 3 * d), 3 * d);
            p.setColor(active ? TEXT : DIM);
            c.drawCircle(x, cy, 11 * d, p);
        }

        private void appRow(Canvas c, App a, Runnable run, int color) {
            RectF r = row(68);
            box(c, r, color);
            float x = r.left + 14 * d;
            if (a != null) {
                if (!dry) {
                    a.icon.setBounds((int) x, (int) (r.top + 12 * d), (int) (x + 44 * d), (int) (r.top + 56 * d));
                    a.icon.draw(c);
                }
                x += 58 * d;
            }
            text(c, a == null ? Idioma.t("Elegí un juego  ›") : a.name, x, r.top + 30 * d, 16, TEXT, true);
            text(c, a == null ? Idioma.t("Tocá para ver tus apps") : a.pkg, x, r.top + 51 * d, 12, DIM, false);
            hit(r, run);
        }

        // ------------------------------------------------------------ pantallas

        /** Alto de la barra fija de abajo, donde va el botón de iniciar. */
        private float bar() {
            return picking ? 0 : 82 * d;
        }

        @Override protected void onDraw(Canvas c) {
            hits.clear();
            resSlider.setEmpty();
            fpsSlider.setEmpty();
            width = Math.min(getWidth() - getPaddingLeft() - getPaddingRight() - 32 * d, 520 * d);
            left = (getWidth() - width) / 2;
            inset = 0;
            y = top + 12 * d - scroll;
            c.save();
            c.clipRect(0, top, getWidth(), getHeight() - bottom - bar());
            if (picking) drawList(c); else drawHome(c);
            c.restore();
            max = Math.max(0, y + scroll + bottom + bar() + 8 * d - getHeight());
            if (scroll > max) { // el contenido se achicó (cambió de modo)
                scroll = max;
                invalidate();
            }
            if (!picking) drawStart(c);
        }

        private void drawList(Canvas c) {
            RectF head = row(44);
            text(c, Idioma.t("‹  Elegí un juego"), head.left, head.centerY() + 8 * d, 22, TEXT, true);
            hit(head, () -> pick(false));
            for (App a : apps) appRow(c, a, () -> { app = a; pick(false); }, a == app ? LINE : CARD);
        }

        private void drawHome(Canvas c) {
            boolean up = Shizuku.pingBinder();
            boolean ok = up && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;

            // Encabezado: nombre e idioma
            y += 12 * d;
            text(c, NOMBRE, left, y + 33 * d, 30, TEXT, true);
            RectF fire = new RectF(left + width - 38 * d, y + 3 * d, left + width, y + 41 * d);
            drawFire(c, fire);
            hit(fire, () -> startActivity(new Intent(MainActivity.this, BenchActivity.class).putExtra("land", land)));
            RectF flag = new RectF(fire.left - 54 * d, y, fire.left - 10 * d, y + 44 * d);
            p.setColor(LINE);
            c.drawOval(flag, p);
            font(22, false);
            p.setColor(Color.WHITE);
            String f = Idioma.bandera();
            c.drawText(f, flag.centerX() - p.measureText(f) / 2, flag.centerY() + 8 * d, p);
            hit(flag, () -> Idioma.siguiente(getContext()));
            y += 46 * d;
            gradient(c, new RectF(left, y, left + 48 * d, y + 4 * d), 2 * d);
            y += 18 * d;

            RectF status = row(44);
            box(c, status, CARD);
            p.setColor(ok ? B : 0xFFFFB454);
            c.drawCircle(status.left + 20 * d, status.centerY(), 5 * d, p);
            text(c, !up ? Idioma.t("Iniciá Shizuku para continuar") : ok ? Idioma.t("Shizuku listo") : Idioma.t("Tocá para dar permiso"),
                    status.left + 36 * d, status.centerY() + 5 * d, 14, TEXT, false);
            if (up && !ok) hit(status, () -> Shizuku.requestPermission(1));
            y += 2 * d;

            card(c, () -> {
                heading(c, Idioma.t("Juego"));
                appRow(c, app, () -> pick(true), BG);
                segments(c, new String[]{Idioma.t("Vertical"), Idioma.t("Horizontal")}, land ? 1 : 0, n -> land = n == 1);
            });

            card(c, () -> {
                heading(c, Idioma.t("Fotogramas"));
                toggle(c, "SIFG v1.0", fg, () -> { fg = !fg; if (fg) lite = mini = false; });
                toggle(c, "SIFG Mini", mini, () -> { mini = !mini; if (mini) lite = fg = false; });
                toggle(c, Idioma.t("Mezcla simple"), lite, () -> { lite = !lite; if (lite) fg = mini = false; });
                label(c, target == 0 ? Idioma.t("Adaptativo")
                        : String.format(Locale.US, Idioma.t("Objetivo: %d fps"), target));
                float at = target == 0 ? 0 : ((target - MIN_TARGET + 4) / 5 + 1) / (float) (targetSteps() + 1);
                slider(c, fpsSlider, at, fg || mini || lite);
                toggle(c, Idioma.t("Generar antes de reescalar"), genFirst, () -> {
                    genFirst = !genFirst;
                    if (genFirst) Toast.makeText(MainActivity.this,
                            Idioma.t("No se recomienda usar con EASU"), Toast.LENGTH_LONG).show();
                });
                toggle(c, Idioma.t("GFFP (predicción)"), gffp, () -> gffp = !gffp);
                if (gffp) {
                    label(c, String.format(Locale.US, Idioma.t("Predecir hasta %d fps"), gffpFps));
                    String[] names = new String[GFFP_FPS.length];
                    int selected = -1;
                    for (int i = 0; i < GFFP_FPS.length; i++) {
                        names[i] = String.valueOf(GFFP_FPS[i]);
                        if (GFFP_FPS[i] == gffpFps) selected = i;
                    }
                    segments(c, names, selected, n -> gffpFps = GFFP_FPS[n]);
                    label(c, Idioma.t("Empezar a aprender"));
                    segments(c, new String[]{Idioma.t("A mano"), "0 s", "30 s", "1 min", "2 min"},
                            index(DELAYS, gffpDelay), n -> gffpDelay = DELAYS[n]);
                    label(c, Idioma.t("Duración del aprendizaje"));
                    segments(c, new String[]{Idioma.t("Corta"), "1 min", "2 min", Idioma.t("A mano")},
                            index(TRAINS, gffpTrain), n -> gffpTrain = TRAINS[n]);
                    label(c, Idioma.t("Agresividad"));
                    segments(c, new String[]{"100 %", "125 %", "150 %", "175 %"},
                            index(BOOSTS, gffpBoost), n -> gffpBoost = BOOSTS[n]);
                    toggle(c, Idioma.t("Aprender de nuevo"), relearn, () -> relearn = !relearn);
                    segments(c, new String[]{Idioma.t("Exportar perfil"), Idioma.t("Importar perfil")}, -1,
                            n -> { if (n == 0) exportProfile(); else importProfile(); });
                    String m = app == null ? null : getSharedPreferences("gffp", MODE_PRIVATE).getString(app.pkg, null);
                    if (m != null) {
                        String[] h = m.substring(0, Math.min(40, m.length())).split(" ");
                        boolean old = h[0].equals("1");
                        int times = old || h[1].equals("1") ? 1 : h[1].equals("2") ? 4 : 16;
                        note(c, String.format(Locale.US, Idioma.t("Modelo x%d · %s muestras"), times, h[old ? 1 : 2]));
                    }
                    note(c, Idioma.t("Al principio aprende cada juego mostrando mezcla simple: movete y girá la cámara."));
                }
            });

            card(c, () -> {
                heading(c, Idioma.t("Imagen"));
                // Bilineal, Nearest y EASU son escaladores: solo uno a la vez
                toggle(c, Idioma.t("Bilineal"), bilinear, () -> { bilinear = !bilinear; if (bilinear) easu = nearest = false; });
                toggle(c, "Nearest neighbor", nearest, () -> { nearest = !nearest; if (nearest) easu = bilinear = false; });
                toggle(c, "EASU", easu, () -> { easu = !easu; if (easu) bilinear = nearest = false; });
                toggle(c, "RCAS", rcas, () -> rcas = !rcas);
                toggle(c, Idioma.t("Contador de FPS"), showFps, () -> showFps = !showFps);
                boolean scaled = bilinear || nearest || easu;
                label(c, Idioma.t("Resolución de render") + ": "
                        + (scaled ? scale + " % " + Idioma.t("por eje") : "100 %"));
                slider(c, resSlider, scaled ? (scale - 30) / 70f : 1f, scaled);
            });
        }

        private int index(int[] values, int value) {
            for (int i = 0; i < values.length; i++) if (values[i] == value) return i;
            return -1;
        }

        /** Botón del benchmark: un fuego rojo sobre un círculo negro. */
        private void drawFire(Canvas c, RectF r) {
            p.setColor(Color.BLACK);
            c.drawOval(r, p);
            float w = r.width(), x = r.left, t = r.top;
            Path f = new Path();
            f.moveTo(x + 0.53f * w, t + 0.15f * w);
            f.cubicTo(x + 0.55f * w, t + 0.32f * w, x + 0.77f * w, t + 0.40f * w, x + 0.76f * w, t + 0.60f * w);
            f.cubicTo(x + 0.76f * w, t + 0.75f * w, x + 0.65f * w, t + 0.84f * w, x + 0.50f * w, t + 0.84f * w);
            f.cubicTo(x + 0.35f * w, t + 0.84f * w, x + 0.24f * w, t + 0.74f * w, x + 0.24f * w, t + 0.60f * w);
            f.cubicTo(x + 0.24f * w, t + 0.50f * w, x + 0.29f * w, t + 0.43f * w, x + 0.34f * w, t + 0.38f * w);
            f.cubicTo(x + 0.35f * w, t + 0.46f * w, x + 0.38f * w, t + 0.50f * w, x + 0.43f * w, t + 0.51f * w);
            f.cubicTo(x + 0.41f * w, t + 0.37f * w, x + 0.45f * w, t + 0.24f * w, x + 0.53f * w, t + 0.15f * w);
            f.close();
            p.setColor(0xFFFF2D20);
            c.drawPath(f, p);
        }

        /** Botón fijo abajo: se puede iniciar sin recorrer toda la pantalla. */
        private void drawStart(Canvas c) {
            boolean ready = app != null && Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
            float floor = getHeight() - bottom;
            RectF area = new RectF(0, floor - bar(), getWidth(), getHeight());
            p.setColor(BG);
            c.drawRect(area, p);
            RectF go = new RectF(left, floor - 70 * d, left + width, floor - 12 * d);
            if (ready) gradient(c, go, 29 * d); else box(c, go, CARD);
            font(17, true);
            float tw = p.measureText(Idioma.t("Iniciar"));
            text(c, Idioma.t("Iniciar"), go.centerX() - tw / 2, go.centerY() + 6 * d, 17, ready ? BG : DIM, true);
            hits.add(0, new Hit(area, () -> { })); // lo que quede detrás de la barra no se toca
            if (ready) hits.add(0, new Hit(go, MainActivity.this::launch));
        }
    }
}
