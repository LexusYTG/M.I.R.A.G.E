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
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.util.*;
import rikka.shizuku.Shizuku;

/** Interfaz dibujada a mano sobre una sola View: sin widgets del sistema. */
public class MainActivity extends Activity {
    private static final String NOMBRE = "M.I.R.A.G.E";
    private static final int BG = 0xFF0B0D14, CARD = 0xFF161A26, LINE = 0xFF262C3D,
            TEXT = 0xFFF2F4FA, DIM = 0xFF8D95AD, A = 0xFF7C5CFF, B = 0xFF2FD6C3;
    /** Generación de fotogramas. */
    private static final int OFF = 0, ADAPTIVE = 1, TARGET = 2;
    private static final int MIN_TARGET = 30;

    private static final class App { String name, pkg, comp; Drawable icon; }
    private static final class Hit { final RectF r; final Runnable run;
        Hit(RectF r, Runnable run) { this.r = r; this.run = run; } }

    private final List<App> apps = new ArrayList<>();
    private SharedPreferences prefs;
    private App app;
    private int mode, scale, gen, mult, target, maxHz;
    private boolean land, picking, fgHq, showFps, rescale;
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
        mode = prefs.getInt("mode", 2);
        scale = prefs.getInt("scale", 70);
        land = prefs.getBoolean("land", true);
        int old = prefs.getInt("fgm", 0); // versión anterior: 0 apagada, 1 x2, 2 máxima
        gen = prefs.getInt("gen", old == 0 ? OFF : ADAPTIVE);
        mult = prefs.getInt("mult", old == 1 ? 2 : 4);
        maxHz = Math.max(MIN_TARGET + 5, maxRefresh());
        target = Math.min(maxHz, prefs.getInt("target", 90));
        fgHq = prefs.getBoolean("fgq", false);
        showFps = prefs.getBoolean("fps", true);
        rescale = prefs.getBoolean("res", true);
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

    /** Hz del modo más rápido de la pantalla: tope del objetivo. */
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

    private void launch() {
        App a = app;
        prefs.edit().putInt("mode", mode).putInt("scale", scale).putBoolean("land", land)
                .putInt("gen", gen).putInt("mult", mult).putInt("target", target)
                .putBoolean("fgq", fgHq).putBoolean("fps", showFps).putBoolean("res", rescale)
                .putString("comp", a.comp).apply();
        startActivity(new Intent(this, ViewerActivity.class)
                .putExtra("pkg", a.pkg).putExtra("comp", a.comp)
                .putExtra("scale", rescale ? scale / 100f : 1f)
                .putExtra("mode", rescale ? mode : ScalerRenderer.MODE_BILINEAR) // al 100 % es copia 1:1
                .putExtra("land", land)
                .putExtra("gen", gen != OFF)
                .putExtra("target", gen == TARGET ? target : 0) // 0 = adaptativo
                .putExtra("mult", mult)
                .putExtra("fgq", fgHq).putExtra("fps", showFps));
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
            else target = Math.min(maxHz, MIN_TARGET + Math.round(f * (maxHz - MIN_TARGET) / 5) * 5);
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

        private void slider(Canvas c, RectF area, float fraction) {
            RectF r = row(36);
            area.set(r);
            if (dry) return;
            float x0 = r.left + 12 * d, x1 = r.right - 12 * d, cy = r.centerY();
            float x = x0 + (x1 - x0) * fraction;
            p.setColor(LINE);
            c.drawRoundRect(x0, cy - 3 * d, x1, cy + 3 * d, 3 * d, 3 * d, p);
            gradient(c, new RectF(x0, cy - 3 * d, x, cy + 3 * d), 3 * d);
            p.setColor(TEXT);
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
            RectF flag = new RectF(left + width - 44 * d, y, left + width, y + 44 * d);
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
                heading(c, Idioma.t("Fotogramas") + " (SIFG v1)");
                segments(c, new String[]{Idioma.t("Apagado"), Idioma.t("Adaptativo"), Idioma.t("Objetivo")}, gen, n -> gen = n);
                if (gen == OFF) {
                    note(c, Idioma.t("Se muestran solo los fotogramas del juego."));
                    return;
                }
                if (gen == ADAPTIVE) {
                    note(c, Idioma.t("Multiplica los FPS del juego según lo que admita la pantalla."));
                    label(c, Idioma.t("Multiplicador máximo"));
                    segments(c, new String[]{"x2", "x4"}, mult == 2 ? 0 : 1, n -> mult = n == 0 ? 2 : 4);
                } else {
                    label(c, String.format(Locale.US, Idioma.t("Objetivo: %d fps"), target));
                    slider(c, fpsSlider, (target - MIN_TARGET) / (float) (maxHz - MIN_TARGET));
                    note(c, Idioma.t("Genera los fotogramas que falten para llegar, vaya a lo que vaya el juego."));
                }
                label(c, Idioma.t("Calidad del movimiento"));
                segments(c, new String[]{Idioma.t("Rápida"), Idioma.t("Alta")}, fgHq ? 1 : 0, n -> fgHq = n == 1);
            });

            card(c, () -> {
                heading(c, Idioma.t("Imagen"));
                label(c, Idioma.t("Reescalado"));
                segments(c, new String[]{Idioma.t("Apagado"), Idioma.t("Activado")}, rescale ? 1 : 0, n -> rescale = n == 1);
                if (!rescale) return;
                label(c, Idioma.t("Filtro"));
                segments(c, new String[]{Idioma.t("Bilineal"), "EASU", "EASU+RCAS"}, mode, n -> mode = n);
                label(c, Idioma.t("Resolución de render") + ": " + scale + " % " + Idioma.t("por eje"));
                slider(c, resSlider, (scale - 30) / 70f);
            });

            card(c, () -> {
                heading(c, Idioma.t("Contador de FPS"));
                segments(c, new String[]{Idioma.t("Oculto"), Idioma.t("Visible")}, showFps ? 1 : 0, n -> showFps = n == 1);
            });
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
