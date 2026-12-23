package com.lexus.m.i.r.a.g.e;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.IBinder;
import android.os.Process;
import android.view.Surface;
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/** Corre como usuario shell (uid 2000) dentro de Shizuku. Sin root, sin tocar particiones. */
public class UserService extends IUserService.Stub {

    private Object inputManager;
    private Method injectMethod;
    private int injectArgs;
    private Method setMotionDisplay;
    private Method setKeyDisplay;

    private Context context;
    private VirtualDisplay display;

    /** Shizuku usa este constructor y entrega un Context. */
    public UserService(Context base) {
        // El sistema exige que el paquete coincida con el uid shell
        context = new ContextWrapper(base) {
            @Override public String getPackageName() { return "com.android.shell"; }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public Context getApplicationContext() { return this; }
            @Override public AttributionSource getAttributionSource() {
                return new AttributionSource.Builder(Process.myUid())
                        .setPackageName("com.android.shell").build();
            }
        };
    }

    /** Pantalla "de confianza": las activities siguientes del juego se quedan en ella. */
    @Override
    public int createDisplay(int w, int h, int dpi, Surface s) {
        try {
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | 1 << 6   // admite toques
                    | 1 << 8;  // cierra el contenido al soltarla
            if (Build.VERSION.SDK_INT >= 33) flags |= 1 << 10 | 1 << 11; // confianza y grupo propio
            if (Build.VERSION.SDK_INT >= 34) flags |= 1 << 14;           // foco propio
            DisplayManager dm = DisplayManager.class.getDeclaredConstructor(Context.class)
                    .newInstance(context);
            display = dm.createVirtualDisplay("M.I.R.A.G.E", w, h, dpi, s, flags);
            return display.getDisplay().getDisplayId();
        } catch (Exception e) {
            android.util.Log.e("MIRAGE", "No se pudo crear la pantalla", e);
            throw new IllegalStateException(e.toString());
        }
    }

    @Override
    public void setSurface(Surface s) { if (display != null) display.setSurface(s); }

    @Override
    public void releaseDisplay() {
        if (display != null) display.release();
        display = null;
    }

    private synchronized void init() throws Exception {
        if (inputManager != null) return;
        IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "input");
        Object im = Class.forName("android.hardware.input.IInputManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, b);
        Method best = null;
        int bestArgs = 0;
        for (Method m : Class.forName("android.hardware.input.IInputManager").getMethods()) {
            if (m.getName().equals("injectInputEvent")) {
                int n = m.getParameterTypes().length;
                if (best == null || n == 2) { best = m; bestArgs = n; }
            }
        }
        if (best == null) throw new IllegalStateException("injectInputEvent no encontrado");
        setMotionDisplay = MotionEvent.class.getMethod("setDisplayId", int.class);
        setKeyDisplay = KeyEvent.class.getMethod("setDisplayId", int.class);
        injectMethod = best;
        injectArgs = bestArgs;
        inputManager = im;
    }

    private void send(InputEvent ev) throws Exception {
        if (injectArgs == 2) injectMethod.invoke(inputManager, ev, 0);
        else injectMethod.invoke(inputManager, ev, 0, -1);
    }

    @Override
    public void destroy() { System.exit(0); }

    @Override
    public void exit() { System.exit(0); }

    @Override
    public String shell(String cmd) {
        try {
            java.lang.Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            }
            p.waitFor();
            return sb.toString();
        } catch (Exception e) {
            return "Exception: " + e;
        }
    }

    @Override
    public void inject(MotionEvent ev, int displayId) {
        try {
            init();
            setMotionDisplay.invoke(ev, displayId);
            send(ev);
        } catch (Exception ignored) {
        } finally {
            ev.recycle();
        }
    }

    @Override
    public void key(int keyCode, int displayId) {
        try {
            init();
            long now = SystemClock.uptimeMillis();
            for (int action : new int[]{KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
                KeyEvent k = new KeyEvent(now, now, action, keyCode, 0);
                setKeyDisplay.invoke(k, displayId);
                send(k);
            }
        } catch (Exception ignored) {
        }
    }
}
