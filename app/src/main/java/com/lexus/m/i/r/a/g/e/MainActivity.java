package com.lexus.m.i.r.a.g.e;

import android.app.Activity;
import android.content.*;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.os.*;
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

    private static final class App { String name, pkg, comp; Drawable icon; }
    private static final class Hit { final RectF r; final Runnable run;
        Hit(RectF r, Runnable run) { this.r = r; this.run = run; } }

    private final List<App> apps = new ArrayList<>();
    private SharedPreferences prefs;
    private App app;
    private int mode, scale, fgMode; // fgMode: 0 apagada, 1 x2, 2 hasta llenar la pantalla
    private boolean land, picking, fgHq, showFps, fgFixed, rescale;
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
        fgMode = prefs.getInt("fgm", 0);
        fgHq = prefs.getBoolean("fgq", false);
        showFps = prefs.getBoolean("fps", true);
        fgFixed = prefs.getBoolean("fix", true);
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
                .putInt("fgm", fgMode).putBoolean("fgq", fgHq).putBoolean("fps", showFps)
                .putBoolean("fix", fgFixed).putBoolean("res", rescale)
                .putString("comp", a.comp).apply();
        startActivity(new Intent(this, ViewerActivity.class)
                .putExtra("pkg", a.pkg).putExtra("comp", a.comp)
                .putExtra("scale", rescale ? scale / 100f : 1f)
                .putExtra("mode", rescale ? mode : ScalerRenderer.MODE_BILINEAR) // al 100 % es copia 1:1
                .putExtra("land", land)
                .putExtra("fgm", new int[]{1, 2, 4}[fgMode]) // multiplicador máximo
                .putExtra("fix", fgMode == 1 && fgFixed).putExtra("fgq", fgHq).putExtra("fps", showFps));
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
        private final List<Hit> hits = new ArrayList<>();
        private final RectF slider = new RectF();
        private final RectF flag = new RectF();
        private final float d = getResources().getDisplayMetrics().density;
        private final GestureDetector gestures;
        final OverScroller scroller;
        float scroll;
        private float max, y, left, width, top, bottom;
        private boolean sliding;

        Ui(Context c) {
            super(c);
            setBackgroundColor(BG);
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

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getAction() == MotionEvent.ACTION_DOWN) sliding = !picking && slider.contains(e.getX(), e.getY())
                    && !flag.contains(e.getX(), e.getY());
            if (sliding) {
                float f = (e.getX() - slider.left - 20 * d) / (slider.width() - 40 * d);
                scale = 30 + Math.round(14 * Math.max(0, Math.min(1, f))) * 5;
                invalidate();
                return true;
            }
            return gestures.onTouchEvent(e);
        }

        @Override public void computeScroll() {
            if (scroller.computeScrollOffset()) {
                scroll = scroller.getCurrY();
                invalidate();
            }
        }

        private void box(Canvas c, RectF r, int color) {
            p.setColor(color);
            c.drawRoundRect(r, 18 * d, 18 * d, p);
        }

        private void gradient(Canvas c, RectF r, float radius) {
            p.setColor(Color.WHITE);
            p.setShader(new LinearGradient(r.left, r.top, r.right, r.bottom, A, B, Shader.TileMode.CLAMP));
            c.drawRoundRect(r, radius, radius, p);
            p.setShader(null);
        }

        private void text(Canvas c, String s, float x, float base, float size, int color, boolean bold) {
            p.setColor(color);
            p.setTextSize(size * d);
            p.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
            float room = left + width - x - 8 * d;
            int n = p.breakText(s, true, room, null);
            c.drawText(n < s.length() ? s.substring(0, Math.max(0, n - 1)) + "…" : s, x, base, p);
        }

        private RectF row(float h) {
            RectF r = new RectF(left, y, left + width, y + h * d);
            y = r.bottom + 10 * d;
            return r;
        }

        private void title(Canvas c, String s) {
            y += 14 * d;
            text(c, s, left + 4 * d, y, 13, DIM, true);
            y += 12 * d;
        }

        private void appRow(Canvas c, App a, Runnable run, boolean selected) {
            RectF r = row(72);
            box(c, r, selected ? LINE : CARD);
            float x = r.left + 16 * d;
            if (a != null) {
                a.icon.setBounds((int) x, (int) (r.top + 14 * d), (int) (x + 44 * d), (int) (r.top + 58 * d));
                a.icon.draw(c);
                x += 58 * d;
            }
            text(c, a == null ? Idioma.t("Elegí un juego  ›") : a.name, x, r.top + 33 * d, 16, TEXT, true);
            text(c, a == null ? Idioma.t("Tocá para ver tus apps") : a.pkg, x, r.top + 54 * d, 12, DIM, false);
            hits.add(new Hit(r, run));
        }

        private void segments(Canvas c, String[] names, int selected, java.util.function.IntConsumer set) {
            RectF r = row(52);
            box(c, r, CARD);
            float w = r.width() / names.length;
            for (int i = 0; i < names.length; i++) {
                int n = i;
                RectF s = new RectF(r.left + w * i, r.top, r.left + w * (i + 1), r.bottom);
                RectF in = new RectF(s);
                in.inset(4 * d, 4 * d);
                if (i == selected) gradient(c, in, 15 * d);
                p.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
                float size = 14;
                p.setTextSize(size * d);
                while (size > 9 && p.measureText(names[i]) > w - 12 * d) p.setTextSize(--size * d);
                float tw = p.measureText(names[i]);
                text(c, names[i], s.centerX() - tw / 2 - d, s.centerY() + 5 * d, size,
                        i == selected ? BG : DIM, true);
                hits.add(new Hit(s, () -> set.accept(n)));
            }
        }

        @Override protected void onDraw(Canvas c) {
            hits.clear();
            slider.setEmpty();
            flag.setEmpty();
            width = Math.min(getWidth() - getPaddingLeft() - getPaddingRight() - 40 * d, 520 * d);
            left = (getWidth() - width) / 2;
            y = top + 24 * d - scroll;
            c.save();
            c.clipRect(0, top, getWidth(), getHeight() - bottom);
            if (picking) drawList(c); else drawHome(c);
            c.restore();
            if (!picking) drawFlag(c);
            // El margen extra evita que la bandera tape el botón de iniciar.
            max = Math.max(0, y + scroll + bottom + 72 * d - getHeight());
        }

        private void drawFlag(Canvas c) {
            float right = getWidth() - getPaddingRight() - 16 * d;
            float base = getHeight() - bottom - 16 * d;
            flag.set(right - 52 * d, base - 52 * d, right, base);
            p.setColor(LINE);
            c.drawOval(flag, p);
            p.setColor(Color.WHITE);
            p.setTextSize(26 * d);
            String f = Idioma.bandera();
            c.drawText(f, flag.centerX() - p.measureText(f) / 2, flag.centerY() + 9 * d, p);
            // Primero en la lista: tiene prioridad sobre lo que quede debajo.
            hits.add(0, new Hit(flag, () -> Idioma.siguiente(getContext())));
        }

        private void drawList(Canvas c) {
            RectF head = row(44);
            text(c, Idioma.t("‹  Elegí un juego"), head.left, head.centerY() + 8 * d, 22, TEXT, true);
            hits.add(new Hit(head, () -> pick(false)));
            for (App a : apps) appRow(c, a, () -> { app = a; pick(false); }, a == app);
        }

        private void drawHome(Canvas c) {
            boolean up = Shizuku.pingBinder();
            boolean ok = up && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
            y += 30 * d;
            text(c, NOMBRE, left, y, 34, TEXT, true);
            y += 14 * d;
            gradient(c, new RectF(left, y, left + 48 * d, y + 4 * d), 2 * d);
            y += 24 * d;

            RectF status = row(48);
            box(c, status, CARD);
            p.setColor(ok ? B : 0xFFFFB454);
            c.drawCircle(status.left + 22 * d, status.centerY(), 5 * d, p);
            text(c, !up ? Idioma.t("Iniciá Shizuku para continuar") : ok ? Idioma.t("Shizuku listo") : Idioma.t("Tocá para dar permiso"),
                    status.left + 40 * d, status.centerY() + 5 * d, 14, TEXT, false);
            if (up && !ok) hits.add(new Hit(status, () -> Shizuku.requestPermission(1)));

            title(c, Idioma.t("JUEGO"));
            appRow(c, app, () -> pick(true), false);
            title(c, Idioma.t("REESCALADO"));
            segments(c, new String[]{Idioma.t("Apagado"), Idioma.t("Activado")}, rescale ? 1 : 0, n -> rescale = n == 1);
            if (rescale) {
                title(c, Idioma.t("FILTRO"));
                segments(c, new String[]{Idioma.t("Bilineal"), "EASU", "EASU+RCAS"}, mode, n -> mode = n);
            }
            title(c, Idioma.t("ORIENTACIÓN"));
            segments(c, new String[]{Idioma.t("Vertical"), Idioma.t("Horizontal")}, land ? 1 : 0, n -> land = n == 1);

            title(c, "SIFG v1 · " + Idioma.t("GENERACIÓN DE FOTOGRAMAS"));
            segments(c, new String[]{Idioma.t("Apagada"), "x2", Idioma.t("Máxima")}, fgMode, n -> fgMode = n);
            if (fgMode == 1) {
                title(c, Idioma.t("RITMO DEL x2"));
                segments(c, new String[]{Idioma.t("Adaptativo"), Idioma.t("Fijo")}, fgFixed ? 1 : 0, n -> fgFixed = n == 1);
            }
            if (fgMode > 0) {
                title(c, Idioma.t("CALIDAD DEL MOVIMIENTO"));
                segments(c, new String[]{Idioma.t("Rápida"), Idioma.t("Alta")}, fgHq ? 1 : 0, n -> fgHq = n == 1);
            }

            title(c, Idioma.t("CONTADOR DE FPS"));
            segments(c, new String[]{Idioma.t("Oculto"), Idioma.t("Visible")}, showFps ? 1 : 0, n -> showFps = n == 1);

            if (rescale) {
                title(c, Idioma.t("RESOLUCIÓN DE RENDER"));
                RectF card = row(96);
                box(c, card, CARD);
                text(c, scale + " %", card.left + 20 * d, card.top + 38 * d, 26, TEXT, true);
                text(c, Idioma.t("por eje"), card.left + 100 * d, card.top + 37 * d, 13, DIM, false);
                float x0 = card.left + 20 * d, x1 = card.right - 20 * d, cy = card.top + 68 * d;
                float x = x0 + (x1 - x0) * (scale - 30) / 70f;
                p.setColor(LINE);
                c.drawRoundRect(x0, cy - 3 * d, x1, cy + 3 * d, 3 * d, 3 * d, p);
                gradient(c, new RectF(x0, cy - 3 * d, x, cy + 3 * d), 3 * d);
                p.setColor(TEXT);
                c.drawCircle(x, cy, 11 * d, p);
                slider.set(card.left, cy - 22 * d, card.right, cy + 22 * d);
            }

            y += 18 * d;
            RectF go = row(58);
            boolean ready = ok && app != null;
            if (ready) gradient(c, go, 29 * d); else box(c, go, CARD);
            p.setTextSize(17 * d);
            float tw = p.measureText(Idioma.t("INICIAR"));
            text(c, Idioma.t("INICIAR"), go.centerX() - tw / 2 - 4 * d, go.centerY() + 6 * d, 17, ready ? BG : DIM, true);
            if (ready) hits.add(new Hit(go, MainActivity.this::launch));
        }
    }
}
