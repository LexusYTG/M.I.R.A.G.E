package com.lexus.m.i.r.a.g.e;

import android.opengl.GLES30;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * SIFG v1.1: mejora de SIFG 1.0 que separa cámara, objetos e interfaz, y sabe cuándo no sabe.
 *
 * Por cada par de frames:
 *   1. rasgos (luma, census, luma sin su media local): comparar no depende del brillo;
 *   2. capa de cámara: un desplazamiento global sacado de las sumas por filas y columnas;
 *   3. búsqueda por bloques en los dos sentidos y una segunda, amplia, solo donde quedó mal;
 *   4. proyección de los vectores al instante medio (objetos chicos y rápidos);
 *   5. capa de interfaz persistente, a resolución de origen;
 *   6. vector por píxel, confianza y oclusiones.
 * Por cada intermedio: escalera de salida limpia (objeto, cámara, mezcla, frame real) y dibujo que
 * sigue los bordes y no arrastra la interfaz. Los shaders están al final. Todo corre en el hilo GL.
 */
final class SIFG11 implements Generator {

    private static final int SLOTS = SIFG.SLOTS;
    private static final int COARSEST = 5, FINEST = 2, CAM = 3;
    private static final int TIME_ELAPSED = 0x88BF, GPU_DISJOINT = 0x8FBB;

    private final int srcW, srcH;
    private final int[] lw = new int[COARSEST + 2], lh = new int[COARSEST + 2];
    private final int[] gw = new int[COARSEST + 2], gh = new int[COARSEST + 2];

    private final Gl.Target[][] feat = new Gl.Target[SLOTS][COARSEST + 1];
    private final Gl.Target[] lum = new Gl.Target[COARSEST + 1];
    private final Gl.Target[][] search = new Gl.Target[COARSEST + 1][2];
    private final Gl.Target[] wide = new Gl.Target[2];
    private final Gl.Target[][] field = new Gl.Target[2][2];   // [juego][sentido]
    private final Gl.Target[] selected = new Gl.Target[2], conf = new Gl.Target[2], camera = new Gl.Target[2];
    private final Gl.Target[] hudMask = new Gl.Target[2], hudCoarse = new Gl.Target[2];
    private final Gl.Target[] hudState = new Gl.Target[2];
    private final Gl.Target profile, shift, projected, selectedRaw, motion, diff, dummy;
    private final int depth;
    private final int shiftRange;

    private final int[] pbo = new int[SLOTS];
    private final long[] fence = new long[SLOTS];

    private final int pLuma, pFeature, pDiff, pProfile, pShift, pPick, pSearch, pWide, pMedian, pSplat,
            pHud, pHudMask, pHudCoarse, pSelect, pConf, pResolve, pWarp, pExtra;

    private int set, hudSet;
    private boolean history;
    private int level = 2;
    private long pairs;

    // Pista del dedo
    private final Hint hint = new Hint();
    private boolean hintUsed;
    private int camPbo;
    private long camFence, camPair;

    // Tiempo de GPU (GL_EXT_disjoint_timer_query)
    private final boolean timers;
    private final int[] query = new int[8];
    private int queryHead, queryTail;
    private boolean timing;
    private long gpuNs;

    SIFG11(int srcW, int srcH) {
        this.srcW = srcW;
        this.srcH = srcH;

        pLuma = load(LUMA, "uTex");
        pFeature = load(FEATURE, "uTex");
        pDiff = load(DIFF, "uA", "uB", "uHud");
        pProfile = load(PROFILE, "uPrev", "uCur", "uHud");
        pShift = load(SHIFT, "uProfile");
        pPick = load(PICK, "uShift");
        pSearch = load(SEARCH, "uRef", "uOther", "uParent", "uHistory", "uCam");
        pWide = load(WIDE, "uRef", "uOther", "uSearch", "uCam", "uHud");
        pMedian = load(MEDIAN, "uTex");
        pSplat = Gl.program(SPLAT_VS, SPLAT_FS);
        Gl.samplers(pSplat, "uField", "uCam");
        pHud = load(HUD, "uPrev", "uCur", "uState", "uCam", "uConf");
        pHudMask = load(HUD_MASK, "uState");
        pHudCoarse = load(HUD_COARSE, "uMask");
        pSelect = load(SELECT, "uPrevF", "uCurF", "uB", "uFw", "uCam", "uProj", "uHud");
        pConf = load(CONF, "uPrevF", "uCurF", "uSel", "uB", "uFw", "uCam", "uHud",
                "uObj0", "uObj1");
        pResolve = load(RESOLVE, "uSel", "uConf", "uCam");
        pWarp = load(WARP, "uPrev", "uCur", "uMotion", "uHud");
        pExtra = load(EXTRAPOLATE, "uCur", "uCam", "uHud");

        for (int k = 1; k <= COARSEST + 1; k++) {
            lw[k] = Math.max(8, (srcW + (1 << k) - 1) >> k);
            lh[k] = Math.max(8, (srcH + (1 << k) - 1) >> k);
            gw[k] = (lw[k] + 3) / 4;
            gh[k] = (lh[k] + 3) / 4;
        }
        for (int k = 1; k <= COARSEST; k++) {
            lum[k] = target(lw[k], lh[k], GLES30.GL_R8, GLES30.GL_LINEAR);
            for (int s = 0; s < SLOTS; s++) feat[s][k] = target(lw[k], lh[k], GLES30.GL_RGBA8, GLES30.GL_LINEAR);
        }
        for (int k = FINEST; k <= COARSEST; k++) {
            for (int dir = 0; dir < 2; dir++) search[k][dir] = data(gw[k], gh[k]);
        }
        int fw = lw[FINEST], fh = lh[FINEST];
        int mips = 32 - Integer.numberOfLeadingZeros(Math.max(fw, fh));
        for (int i = 0; i < 2; i++) {
            wide[i] = data(gw[FINEST], gh[FINEST]);
            for (int dir = 0; dir < 2; dir++) {
                field[i][dir] = target(gw[FINEST], gh[FINEST], GLES30.GL_RGBA16F, GLES30.GL_LINEAR);
            }
            selected[i] = data(fw, fh);
            conf[i] = Gl.target(fw, fh, GLES30.GL_RGBA8, GLES30.GL_NEAREST, mips);
            camera[i] = data(1, 1);
            hudMask[i] = target(srcW, srcH, GLES30.GL_R8, GLES30.GL_LINEAR);
            hudCoarse[i] = target(fw, fh, GLES30.GL_R8, GLES30.GL_NEAREST);
            hudState[i] = target(srcW, srcH, GLES30.GL_RGBA8, GLES30.GL_NEAREST);
        }
        shiftRange = Math.max(8, Math.round(lw[CAM] * 0.45f));
        profile = data(Math.max(lw[CAM], lh[CAM]), 2);
        shift = data(2 * shiftRange + 1, 2);
        projected = data(fw, fh);
        selectedRaw = data(fw, fh);
        motion = data(fw, fh);
        diff = target((lw[1] + 7) / 8, (lh[1] + 7) / 8, GLES30.GL_RGBA8, GLES30.GL_NEAREST);
        dummy = data(1, 1);

        int[] id = new int[1];
        GLES30.glGenRenderbuffers(1, id, 0);
        depth = id[0];
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, depth);
        GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT16, fw, fh);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, projected.fbo);
        GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                GLES30.GL_RENDERBUFFER, depth);

        clear(dummy);
        for (int i = 0; i < 2; i++) {
            clear(camera[i]);
            clear(conf[i]);
        }
        clearHud();

        GLES30.glGenBuffers(SLOTS, pbo, 0);
        for (int b : pbo) packBuffer(b, diff.w * diff.h * 4);
        GLES30.glGenBuffers(1, id, 0);
        camPbo = id[0];
        packBuffer(camPbo, 16);

        String ext = GLES30.glGetString(GLES30.GL_EXTENSIONS);
        timers = ext != null && ext.contains("GL_EXT_disjoint_timer_query");
        if (timers) GLES30.glGenQueries(query.length, query, 0);
    }

    private static void packBuffer(int id, int bytes) {
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, id);
        GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, bytes, null, GLES30.GL_STREAM_READ);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
    }

    private static Gl.Target target(int w, int h, int format, int filter) {
        return Gl.target(w, h, format, filter, 1);
    }

    private static Gl.Target data(int w, int h) {
        return Gl.target(w, h, GLES30.GL_RGBA16F, GLES30.GL_NEAREST, 1);
    }

    private static int load(String source, String... samplers) {
        int p = Gl.program(source);
        Gl.samplers(p, samplers);
        return p;
    }

    private static void clear(Gl.Target t) {
        Gl.pass(t);
        GLES30.glClearColor(0, 0, 0, 0);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
    }

    private void clearHud() {
        for (int i = 0; i < 2; i++) {
            clear(hudState[i]);
            clear(hudMask[i]);
            clear(hudCoarse[i]);
        }
    }

    // ---------------------------------------------------------------- por frame

    @Override
    public void pyramid(int slot, int color) {
        boolean t = begin();
        for (int k = 1; k <= COARSEST; k++) {
            GLES30.glUseProgram(pLuma);
            Gl.pass(lum[k]);
            Gl.texture(0, k == 1 ? color : lum[k - 1].tex);
            Gl.f2(pLuma, "uSize", lw[k], lh[k]);
            Gl.i1(pLuma, "uColor", k == 1 ? 1 : 0);
            Gl.draw();
            GLES30.glUseProgram(pFeature);
            Gl.pass(feat[slot][k]);
            Gl.texture(0, lum[k].tex);
            Gl.draw();
        }
        end(t);
    }

    /** Frames repetidos, sin contar la interfaz: si solo cambió el HUD, para el movimiento es el mismo. */
    @Override
    public void beginDiff(int slot, int reference) {
        GLES30.glUseProgram(pDiff);
        Gl.pass(diff);
        Gl.texture(0, feat[slot][1].tex);
        Gl.texture(1, feat[reference][1].tex);
        Gl.texture(2, hudCoarse[hudSet].tex);
        Gl.f2(pDiff, "uSize", lw[1], lh[1]);
        Gl.draw();

        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[slot]);
        GLES30.glReadPixels(0, 0, diff.w, diff.h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        if (fence[slot] != 0) GLES30.glDeleteSync(fence[slot]);
        fence[slot] = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        GLES30.glFlush();
    }

    @Override
    public int pollDiff(int slot) {
        int state = GLES30.glClientWaitSync(fence[slot], GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 0);
        if (state == GLES30.GL_TIMEOUT_EXPIRED) return -1;
        if (state == GLES30.GL_WAIT_FAILED) return 0;
        int bytes = diff.w * diff.h * 4;
        boolean same = false;
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[slot]);
        ByteBuffer d = (ByteBuffer) GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER, 0, bytes, GLES30.GL_MAP_READ_BIT);
        if (d != null) {
            same = true;
            for (int i = 0; i < bytes && same; i += 4) same = (d.get(i) & 0xFF) <= 1;
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER);
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        return same ? 1 : 0;
    }

    // ---------------------------------------------------------------- por par

    @Override
    public void estimate(int prev, int cur, int prevColor, int curColor) {
        pollCamera();
        boolean t = begin();
        int next = 1 - set;
        pairs++;

        camera(prev, cur, next);
        search(prev, cur, next);
        splat(next);
        // Al regulador en lo más bajo, la interfaz se actualiza un par de cada dos
        if (level > 0 || (pairs & 1) == 0 || !history) hud(prevColor, curColor, next);
        else copyHud();
        select(prev, cur, next);

        set = next;
        history = true;
        if (hintUsed) requestCamera();
        end(t);
    }

    private void camera(int prev, int cur, int next) {
        GLES30.glUseProgram(pProfile);
        Gl.pass(profile);
        Gl.texture(0, feat[prev][CAM].tex);
        Gl.texture(1, feat[cur][CAM].tex);
        Gl.texture(2, hudCoarse[hudSet].tex);
        Gl.f2(pProfile, "uSize", lw[CAM], lh[CAM]);
        Gl.draw();

        GLES30.glUseProgram(pShift);
        Gl.pass(shift);
        Gl.texture(0, profile.tex);
        Gl.i1(pShift, "uW", lw[CAM]);
        Gl.i1(pShift, "uH", lh[CAM]);
        Gl.i1(pShift, "uRange", shiftRange);
        Gl.draw();

        GLES30.glUseProgram(pPick);
        Gl.pass(camera[next]);
        Gl.texture(0, shift.tex);
        Gl.f2(pPick, "uScale", (float) srcW / lw[CAM], (float) srcH / lh[CAM]);
        Gl.i1(pPick, "uW", lw[CAM]);
        Gl.i1(pPick, "uH", lh[CAM]);
        Gl.i1(pPick, "uRange", shiftRange);
        Gl.draw();
    }

    private void search(int prev, int cur, int next) {
        float mapX = lw[FINEST] / (gw[FINEST] * 4f), mapY = lh[FINEST] / (gh[FINEST] * 4f);
        float hx = hintUsed ? hint.predict(0) : 0, hy = hintUsed ? hint.predict(1) : 0;
        for (int dir = 0; dir < 2; dir++) {
            int ref = dir == 0 ? cur : prev, other = dir == 0 ? prev : cur;
            float sign = dir == 0 ? -1 : 1; // la cámara va de anterior a actual
            GLES30.glUseProgram(pSearch);
            for (int k = COARSEST; k >= FINEST; k--) {
                Gl.pass(search[k][dir]);
                Gl.texture(0, feat[ref][k].tex);
                Gl.texture(1, feat[other][k].tex);
                Gl.texture(2, k == COARSEST ? dummy.tex : search[k + 1][dir].tex);
                Gl.texture(3, history ? field[set][dir].tex : dummy.tex);
                Gl.texture(4, camera[next].tex);
                Gl.f2(pSearch, "uSize", lw[k], lh[k]);
                Gl.f2(pSearch, "uScale", (float) srcW / lw[k], (float) srcH / lh[k]);
                Gl.f2(pSearch, "uParentSize", lw[k + 1], lh[k + 1]);
                Gl.f2(pSearch, "uHistoryMap", mapX, mapY);
                Gl.f2(pSearch, "uHint", sign * hx, sign * hy);
                Gl.f1(pSearch, "uSign", sign);
                Gl.i1(pSearch, "uCoarsest", k == COARSEST ? 1 : 0);
                Gl.i1(pSearch, "uFinest", k == FINEST ? 1 : 0);
                Gl.i1(pSearch, "uUseHistory", history ? 1 : 0);
                Gl.draw();
            }

            // Segunda búsqueda: solo los bloques que quedaron mal salen de acá cambiados
            GLES30.glUseProgram(pWide);
            Gl.pass(wide[dir]);
            Gl.texture(0, feat[ref][FINEST].tex);
            Gl.texture(1, feat[other][FINEST].tex);
            Gl.texture(2, search[FINEST][dir].tex);
            Gl.texture(3, camera[next].tex);
            Gl.texture(4, hudCoarse[hudSet].tex);
            Gl.f2(pWide, "uSize", lw[FINEST], lh[FINEST]);
            Gl.f2(pWide, "uScale", (float) srcW / lw[FINEST], (float) srcH / lh[FINEST]);
            Gl.f1(pWide, "uSign", sign);
            Gl.i1(pWide, "uRadius", level == 2 ? 12 : level == 1 ? 8 : 0); // en pasos de 2 píxeles
            Gl.draw();

            GLES30.glUseProgram(pMedian);
            Gl.pass(field[next][dir]);
            Gl.texture(0, wide[dir].tex);
            Gl.draw();
        }
    }

    /** Pone cada vector que se aparta de la cámara donde su objeto estará en el instante medio. */
    private void splat(int next) {
        Gl.pass(projected);
        GLES30.glClearColor(0, 0, 0, 0);
        GLES30.glClearDepthf(1);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT | GLES30.GL_DEPTH_BUFFER_BIT);
        GLES30.glEnable(GLES30.GL_DEPTH_TEST);
        GLES30.glDepthFunc(GLES30.GL_LESS);
        GLES30.glUseProgram(pSplat);
        Gl.f2(pSplat, "uSize", lw[FINEST], lh[FINEST]);
        Gl.f2(pSplat, "uScale", (float) srcW / lw[FINEST], (float) srcH / lh[FINEST]);
        for (int dir = 0; dir < 2; dir++) {
            Gl.texture(0, wide[dir].tex);
            Gl.texture(1, camera[next].tex);
            Gl.f1(pSplat, "uSign", dir == 0 ? -1 : 1);
            GLES30.glDrawArrays(GLES30.GL_POINTS, 0, gw[FINEST] * gh[FINEST]);
        }
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
    }

    private void hud(int prevColor, int curColor, int next) {
        int h = 1 - hudSet;
        GLES30.glUseProgram(pHud);
        Gl.pass(hudState[h]);
        Gl.texture(0, prevColor);
        Gl.texture(1, curColor);
        Gl.texture(2, hudState[hudSet].tex);
        Gl.texture(3, camera[next].tex);
        Gl.texture(4, history ? conf[set].tex : dummy.tex);
        Gl.draw();

        GLES30.glUseProgram(pHudMask);
        Gl.pass(hudMask[h]);
        Gl.texture(0, hudState[h].tex);
        Gl.draw();

        GLES30.glUseProgram(pHudCoarse);
        Gl.pass(hudCoarse[h]);
        Gl.texture(0, hudMask[h].tex);
        Gl.f2(pHudCoarse, "uSize", lw[FINEST], lh[FINEST]);
        Gl.draw();
        hudSet = h;
    }

    /** Sin actualizar: las dos copias quedan iguales para el par anterior y el nuevo. */
    private void copyHud() {
        int h = 1 - hudSet;
        copy(hudState[hudSet], hudState[h]);
        copy(hudMask[hudSet], hudMask[h]);
        copy(hudCoarse[hudSet], hudCoarse[h]);
        hudSet = h;
    }

    private static void copy(Gl.Target from, Gl.Target to) {
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, from.fbo);
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, to.fbo);
        GLES30.glBlitFramebuffer(0, 0, from.w, from.h, 0, 0, to.w, to.h,
                GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_NEAREST);
    }

    private void select(int prev, int cur, int next) {
        float mapX = lw[FINEST] / (gw[FINEST] * 4f), mapY = lh[FINEST] / (gh[FINEST] * 4f);
        GLES30.glUseProgram(pSelect);
        Gl.pass(selectedRaw);
        Gl.texture(0, feat[prev][FINEST].tex);
        Gl.texture(1, feat[cur][FINEST].tex);
        Gl.texture(2, field[next][0].tex);
        Gl.texture(3, field[next][1].tex);
        Gl.texture(4, camera[next].tex);
        Gl.texture(5, projected.tex);
        Gl.texture(6, hudCoarse[hudSet].tex);
        Gl.f2(pSelect, "uSize", lw[FINEST], lh[FINEST]);
        Gl.f2(pSelect, "uSrc", srcW, srcH);
        Gl.f2(pSelect, "uFieldMap", mapX, mapY);
        Gl.draw();

        GLES30.glUseProgram(pMedian);
        Gl.pass(selected[next]);
        Gl.texture(0, selectedRaw.tex);
        Gl.draw();

        GLES30.glUseProgram(pConf);
        Gl.pass(conf[next]);
        Gl.texture(0, feat[prev][FINEST].tex);
        Gl.texture(1, feat[cur][FINEST].tex);
        Gl.texture(2, selected[next].tex);
        Gl.texture(3, field[next][0].tex);
        Gl.texture(4, field[next][1].tex);
        Gl.texture(5, camera[next].tex);
        Gl.texture(6, hudCoarse[hudSet].tex);
        Gl.texture(7, wide[1].tex); // sentido 1: bloques del anterior
        Gl.texture(8, wide[0].tex); // sentido 0: bloques del actual
        Gl.f2(pConf, "uSize", lw[FINEST], lh[FINEST]);
        Gl.f2(pConf, "uSrc", srcW, srcH);
        Gl.f2(pConf, "uFieldMap", mapX, mapY);
        Gl.draw();
        Gl.texture(0, conf[next].tex);
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D); // proporción sin explicar: cambios de escena
    }

    @Override
    public void reset() {
        history = false;
    }

    /** Olvida también la interfaz aprendida (otro juego u otra superficie). */
    void forgetHud() {
        history = false;
        clearHud();
    }

    // ---------------------------------------------------------------- dibujo

    @Override
    public void interpolate(float t, int prevImage, int curImage, int fbo, int w, int h, boolean older) {
        boolean tm = begin();
        int s = older ? 1 - set : set;
        int m = older ? 1 - hudSet : hudSet;
        GLES30.glUseProgram(pResolve);
        Gl.pass(motion);
        Gl.texture(0, selected[s].tex);
        Gl.texture(1, conf[s].tex);
        Gl.texture(2, camera[s].tex);
        Gl.f2(pResolve, "uSize", lw[FINEST], lh[FINEST]);
        Gl.f2(pResolve, "uSrc", srcW, srcH);
        Gl.f1(pResolve, "uT", t);
        Gl.draw();

        GLES30.glUseProgram(pWarp);
        Gl.pass(fbo, w, h);
        Gl.texture(0, prevImage);
        Gl.texture(1, curImage);
        Gl.texture(2, motion.tex);
        Gl.texture(3, hudMask[m].tex);
        Gl.f2(pWarp, "uOut", w, h);
        Gl.f2(pWarp, "uSrc", srcW, srcH);
        Gl.f1(pWarp, "uT", t);
        Gl.draw();
        end(tm);
    }

    @Override
    public boolean extrapolates() {
        return true;
    }

    @Override
    public void extrapolate(float alpha, int curImage, int fbo, int w, int h, boolean older) {
        GLES30.glUseProgram(pExtra);
        Gl.pass(fbo, w, h);
        Gl.texture(0, curImage);
        Gl.texture(1, camera[older ? 1 - set : set].tex);
        Gl.texture(2, hudMask[older ? 1 - hudSet : hudSet].tex);
        Gl.f2(pExtra, "uOut", w, h);
        Gl.f2(pExtra, "uSrc", srcW, srcH);
        Gl.f1(pExtra, "uAlpha", alpha);
        Gl.draw();
    }

    // ---------------------------------------------------------------- pista del dedo y tiempos

    @Override
    public void finger(float dx, float dy) {
        hintUsed = true;
        hint.push(dx, dy);
    }

    /** La cámara se lee sin frenar a la GPU, como las comparaciones de repetidos. */
    private void requestCamera() {
        if (camFence != 0) return;
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, camera[set].fbo);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, camPbo);
        GLES30.glReadPixels(0, 0, 1, 1, GLES30.GL_RGBA, GLES30.GL_FLOAT, 0);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        camFence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        camPair = pairs;
    }

    private void pollCamera() {
        if (camFence == 0 || GLES30.glClientWaitSync(camFence, 0, 0) == GLES30.GL_TIMEOUT_EXPIRED) return;
        GLES30.glDeleteSync(camFence);
        camFence = 0;
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, camPbo);
        ByteBuffer d = (ByteBuffer) GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER, 0, 16, GLES30.GL_MAP_READ_BIT);
        if (d != null) {
            d.order(ByteOrder.nativeOrder());
            // finger() del par que se va a estimar ya entró: la medición es de uno antes, o más
            if (d.getFloat(12) > 0.5f) hint.learn(d.getFloat(0), d.getFloat(4), (int) (pairs - camPair) + 1);
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER);
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
    }

    @Override
    public void quality(int level) {
        this.level = level;
    }

    private boolean begin() {
        if (!timers || timing || queryHead - queryTail >= query.length) return false;
        GLES30.glBeginQuery(TIME_ELAPSED, query[queryHead % query.length]);
        return timing = true;
    }

    private void end(boolean started) {
        if (!started) return;
        GLES30.glEndQuery(TIME_ELAPSED);
        timing = false;
        queryHead++;
    }

    /** ns de GPU gastados desde la llamada anterior, o -1 si el driver no sabe medirlo. */
    long takeGpuNs() {
        if (!timers) return -1;
        int[] v = new int[1];
        while (queryTail < queryHead) {
            GLES30.glGetQueryObjectuiv(query[queryTail % query.length], GLES30.GL_QUERY_RESULT_AVAILABLE, v, 0);
            if (v[0] == 0) break;
            GLES30.glGetQueryObjectuiv(query[queryTail % query.length], GLES30.GL_QUERY_RESULT, v, 0);
            gpuNs += v[0] & 0xFFFFFFFFL;
            queryTail++;
        }
        GLES30.glGetIntegerv(GPU_DISJOINT, v, 0); // si la GPU cambió de reloj, la medida no sirve
        long total = v[0] != 0 ? -1 : gpuNs;
        gpuNs = 0;
        return total;
    }

    // ================================================================ shaders

    private static final String HEAD = """
#version 310 es
precision highp float;
precision highp int;
precision highp sampler2D;
""";

    private static final String LUMA = HEAD + """
uniform sampler2D uTex;
uniform vec2 uSize;
uniform int uColor;
out vec4 fragColor;
void main() {
    vec3 c = texture(uTex, gl_FragCoord.xy / uSize).rgb;
    fragColor = vec4(uColor == 1 ? dot(c, vec3(0.299, 0.587, 0.114)) : c.r);
}
""";

    // r = luma, g = census (que vecinos son mas claros), b = luma menos su media local
    private static final String FEATURE = HEAD + """
uniform sampler2D uTex;
out vec4 fragColor;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 last = textureSize(uTex, 0) - 1;
    float c = texelFetch(uTex, p, 0).r;
    float sum = c;
    uint bits = 0u;
    int n = 0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            if (x == 0 && y == 0) continue;
            float near = texelFetch(uTex, clamp(p + ivec2(x, y), ivec2(0), last), 0).r;
            float far = texelFetch(uTex, clamp(p + 2 * ivec2(x, y), ivec2(0), last), 0).r;
            if (near > c + 0.003) bits |= 1u << uint(n);
            sum += near + far;
            n++;
        }
    }
    fragColor = vec4(c, float(bits) / 255.0, clamp(c - sum / 17.0 + 0.5, 0.0, 1.0), 1.0);
}
""";

    private static final String DIFF = HEAD + """
uniform sampler2D uA;
uniform sampler2D uB;
uniform sampler2D uHud;
uniform vec2 uSize;
out vec4 fragColor;
void main() {
    vec2 origin = floor(gl_FragCoord.xy) * 8.0;
    float m = 0.0;
    for (int j = 0; j < 4; j++) {
        for (int i = 0; i < 4; i++) {
            vec2 p = (origin + vec2(i, j) * 2.0 + 1.0) / uSize;
            vec4 d = abs(textureGather(uA, p) - textureGather(uB, p));
            // Texel por texel: un bloque puede pisar dos celdas de la mascara
            vec2 q = 0.5 / uSize;
            d *= 1.0 - step(0.5, vec4(textureLod(uHud, p + vec2(-q.x, q.y), 0.0).r, textureLod(uHud, p + q, 0.0).r,
                                      textureLod(uHud, p + vec2(q.x, -q.y), 0.0).r, textureLod(uHud, p - q, 0.0).r));
            m = max(m, max(max(d.x, d.y), max(d.z, d.w)));
        }
    }
    fragColor = vec4(m);
}
""";

    // Fila 0: perfil por columnas; fila 1: por filas. r = anterior, g = actual (derivadas, sin HUD)
    private static final String PROFILE = HEAD + """
uniform sampler2D uPrev;
uniform sampler2D uCur;
uniform sampler2D uHud;
uniform vec2 uSize;
out vec4 fragColor;
void main() {
    ivec2 o = ivec2(gl_FragCoord.xy);
    bool cols = o.y == 0;
    ivec2 size = ivec2(uSize);
    int len = cols ? size.x : size.y;
    int other = cols ? size.y : size.x;
    if (o.x >= len) { fragColor = vec4(0.0); return; }
    vec2 sum = vec2(0.0);
    float n = 0.0;
    int samples = min(other, 64);
    for (int i = 0; i < samples; i++) {
        int j = (i * other + other / 2) / samples;
        ivec2 p = cols ? ivec2(o.x, j) : ivec2(j, o.x);
        ivec2 step_ = cols ? ivec2(1, 0) : ivec2(0, 1);
        ivec2 a = clamp(p - step_, ivec2(0), size - 1);
        ivec2 b = clamp(p + step_, ivec2(0), size - 1);
        if (textureLod(uHud, (vec2(p) + 0.5) / uSize, 0.0).r > 0.5) continue;
        sum.x += texelFetch(uPrev, b, 0).r - texelFetch(uPrev, a, 0).r;
        sum.y += texelFetch(uCur, b, 0).r - texelFetch(uCur, a, 0).r;
        n += 1.0;
    }
    fragColor = vec4(sum * 8.0 / max(n, 1.0), 0.0, 0.0);
}
""";

    // Para cada desplazamiento: cuanto difieren los perfiles, sin que importe la ganancia de brillo
    private static final String SHIFT = HEAD + """
uniform sampler2D uProfile;
uniform int uW;
uniform int uH;
uniform int uRange;
out vec4 fragColor;
void main() {
    ivec2 o = ivec2(gl_FragCoord.xy);
    int len = o.y == 0 ? uW : uH;
    int s = o.x - uRange;
    int lo = max(0, s);
    int hi = min(len, len + s);
    if (float(hi - lo) < 0.55 * float(len)) { fragColor = vec4(9.0); return; }
    float ea = 0.0, eb = 0.0;
    for (int i = lo; i < hi; i++) {
        ea += abs(texelFetch(uProfile, ivec2(i - s, o.y), 0).r);
        eb += abs(texelFetch(uProfile, ivec2(i, o.y), 0).g);
    }
    float gain = eb / max(ea, 1e-4);
    float d = 0.0;
    for (int i = lo; i < hi; i++) {
        float a = texelFetch(uProfile, ivec2(i - s, o.y), 0).r;
        float b = texelFetch(uProfile, ivec2(i, o.y), 0).g;
        d += abs(b - gain * a);
    }
    float n = float(hi - lo);
    fragColor = vec4(d / max(2.0 * eb, 0.004 * n));
}
""";

    // 1x1: xy = movimiento de camara (pixeles de origen), z = residuo, w = 1 si es creible
    private static final String PICK = HEAD + """
uniform sampler2D uShift;
uniform vec2 uScale;
uniform int uW;
uniform int uH;
uniform int uRange;
out vec4 fragColor;
void main() {
    vec2 best = vec2(0.0);
    vec2 cost = vec2(9.0);
    vec2 mean = vec2(0.0);
    for (int a = 0; a < 2; a++) {
        int len = a == 0 ? uW : uH;
        int count = 0;
        int at = uRange;
        for (int i = 0; i <= 2 * uRange; i++) {
            float c = texelFetch(uShift, ivec2(i, a), 0).r;
            if (c > 8.0) continue;
            mean[a] += c;
            count++;
            // a igualdad, el desplazamiento menor
            float k = c + 0.02 * abs(float(i - uRange)) / float(len);
            if (k < cost[a]) { cost[a] = k; at = i; }
        }
        mean[a] /= float(max(count, 1));
        float c = texelFetch(uShift, ivec2(at, a), 0).r;
        float l = texelFetch(uShift, ivec2(max(at - 1, 0), a), 0).r;
        float r = texelFetch(uShift, ivec2(min(at + 1, 2 * uRange), a), 0).r;
        float sub = 0.0;
        float k = l - 2.0 * c + r;
        if (k > 1e-4 && l < 8.0 && r < 8.0) sub = clamp(0.5 * (l - r) / k, -0.5, 0.5);
        cost[a] = c;
        best[a] = float(at - uRange) + sub;
    }
    bvec2 good = bvec2(cost.x < 0.8 * mean.x && cost.x < 0.45, cost.y < 0.8 * mean.y && cost.y < 0.45);
    vec2 v = vec2(good.x ? best.x : 0.0, good.y ? best.y : 0.0) * uScale;
    fragColor = vec4(v, min(cost.x, cost.y), (good.x || good.y) ? 1.0 : 0.0);
}
""";

    private static final String COST = """
uniform sampler2D uRef;
uniform sampler2D uOther;
uniform vec2 uSize;
uvec4 refC[16];
vec4 refB[8];
vec2 origin;
float contrast;

void loadBlock(vec2 corner) {
    origin = corner - 2.0;
    contrast = 0.0;
    int n = 0;
    for (int j = 0; j < 4; j++) {
        for (int i = 0; i < 4; i++) {
            vec2 p = (origin + vec2(i, j) * 2.0 + 1.0) / uSize;
            refC[j * 4 + i] = uvec4(textureGather(uRef, p, 1) * 255.0 + 0.5);
            if (((i + j) & 1) == 0) {
                vec4 b = textureGather(uRef, p, 2);
                refB[n++] = b;
                contrast += dot(abs(b - 0.502), vec4(1.0));
            }
        }
    }
    contrast /= 32.0;
}

// Distancia de census mas un poco de intensidad sin su media: un cambio de brillo no la altera
float sad(vec2 d) {
    uvec4 h = uvec4(0u);
    vec4 b = vec4(0.0);
    int n = 0;
    for (int j = 0; j < 4; j++) {
        for (int i = 0; i < 4; i++) {
            vec2 p = (origin + d + vec2(i, j) * 2.0 + 1.0) / uSize;
            h += uvec4(bitCount(refC[j * 4 + i] ^ uvec4(textureGather(uOther, p, 1) * 255.0 + 0.5)));
            if (((i + j) & 1) == 0) b += abs(refB[n++] - textureGather(uOther, p, 2));
        }
    }
    return 0.2 * float(h.x + h.y + h.z + h.w) / 512.0 + (b.x + b.y + b.z + b.w) / 32.0;
}
""";

    // Salida: xy = vector (pixeles de origen), z = costo, w = contraste del bloque
    private static final String SEARCH = HEAD + COST + """
uniform sampler2D uParent;
uniform sampler2D uHistory;
uniform sampler2D uCam;
uniform vec2 uScale;
uniform vec2 uParentSize;
uniform vec2 uHistoryMap;
uniform vec2 uHint;
uniform float uSign;
uniform int uCoarsest;
uniform int uFinest;
uniform int uUseHistory;
out vec4 fragColor;

vec2 pred, best;
float bestCost, bestSad;

void consider(vec2 d) {
    float s = sad(d);
    float c = s + 0.0015 * min(length(d - pred), 6.0);
    if (c < bestCost) { bestCost = c; bestSad = s; best = d; }
}

vec2 toLevel(vec2 v) { return floor(v / uScale + 0.5); }

void main() {
    ivec2 cell = ivec2(gl_FragCoord.xy);
    vec2 corner = vec2(cell * 4);
    loadBlock(corner);
    vec2 uv = (corner + 2.0) / uSize;
    vec2 camSrc = uSign * texelFetch(uCam, ivec2(0), 0).xy;
    vec2 cam = toLevel(camSrc);
    // Sin textura no hay nada que buscar: se mueve con la camara
    if (contrast < 0.004) {
        fragColor = vec4(camSrc, sad(cam), contrast);
        return;
    }
    pred = cam;
    best = cam;
    bestCost = 1e9;
    bestSad = 1e9;

    if (uCoarsest == 1) {
        consider(cam);
        consider(vec2(0.0));
        for (int y = -4; y <= 4; y++) {
            for (int x = -4; x <= 4; x++) {
                consider(vec2(x, y));
                if (cam != vec2(0.0)) consider(cam + vec2(x, y));
            }
        }
    } else {
        ivec2 last = textureSize(uParent, 0) - 1;
        ivec2 pc = clamp(ivec2(uv * uParentSize / 4.0), ivec2(0), last);
        pred = toLevel(texelFetch(uParent, pc, 0).xy);
        consider(vec2(0.0));
        if (bestSad < 0.004 && pred == vec2(0.0) && cam == vec2(0.0)) {
            fragColor = vec4(0.0, 0.0, bestSad, contrast);
            return;
        }
        consider(pred);
        consider(cam);
        consider(toLevel(texelFetch(uParent, clamp(pc + ivec2(1, 0), ivec2(0), last), 0).xy));
        consider(toLevel(texelFetch(uParent, clamp(pc - ivec2(1, 0), ivec2(0), last), 0).xy));
        consider(toLevel(texelFetch(uParent, clamp(pc + ivec2(0, 1), ivec2(0), last), 0).xy));
        consider(toLevel(texelFetch(uParent, clamp(pc - ivec2(0, 1), ivec2(0), last), 0).xy));
    }
    if (uUseHistory == 1) consider(toLevel(textureLod(uHistory, uv * uHistoryMap, 0.0).xy));
    if (uHint != vec2(0.0)) consider(toLevel(uHint));

    vec2 center = best;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            if (x != 0 || y != 0) consider(center + vec2(x, y));
        }
    }

    vec2 sub = vec2(0.0);
    if (uFinest == 1) {
        float l = sad(best - vec2(1.0, 0.0));
        float r = sad(best + vec2(1.0, 0.0));
        float d = sad(best - vec2(0.0, 1.0));
        float u = sad(best + vec2(0.0, 1.0));
        float kx = l - 2.0 * bestSad + r;
        float ky = d - 2.0 * bestSad + u;
        if (kx > 1e-4) sub.x = clamp(0.5 * (l - r) / kx, -0.5, 0.5);
        if (ky > 1e-4) sub.y = clamp(0.5 * (d - u) / ky, -0.5, 0.5);
    }
    fragColor = vec4((best + sub) * uScale, bestSad, contrast);
}
""";

    // Segunda busqueda: solo para bloques con error alto donde algo no se mueve con la camara, y
    // comparando solo esos pixeles (un objeto chico no queda tapado por el fondo que lo rodea).
    private static final String WIDE = HEAD + """
uniform sampler2D uRef;
uniform sampler2D uOther;
uniform sampler2D uSearch;
uniform sampler2D uCam;
uniform sampler2D uHud;
uniform vec2 uSize;
uniform vec2 uScale;
uniform float uSign;
uniform int uRadius;
out vec4 fragColor;

vec2 origin;
vec4 refB[16];
uvec4 refC[16];
vec4 mask_[16];
float total;

vec2 at(int k, vec2 d) { return (origin + d + vec2(k & 3, k >> 2) * 2.0 + 1.0) / uSize; }

float rough(vec2 d) {
    float e = 0.0;
    for (int k = 0; k < 16; k++) {
        if (mask_[k] == vec4(0.0)) continue;
        e += dot(abs(refB[k] - textureGather(uOther, at(k, d), 2)), mask_[k]);
    }
    return e / total;
}

float fine_(vec2 d) {
    float h = 0.0;
    for (int k = 0; k < 16; k++) {
        if (mask_[k] == vec4(0.0)) continue;
        uvec4 c = uvec4(textureGather(uOther, at(k, d), 1) * 255.0 + 0.5);
        h += dot(vec4(bitCount(refC[k] ^ c)), mask_[k]);
    }
    return rough(d) + 0.025 * h / total;
}

void main() {
    ivec2 cell = ivec2(gl_FragCoord.xy);
    vec4 old = texelFetch(uSearch, cell, 0);
    fragColor = old;
    if (uRadius == 0 || old.z < 0.03) return;
    origin = vec2(cell * 4) - 2.0;
    vec4 camera_ = texelFetch(uCam, ivec2(0), 0);
    if (camera_.w < 0.5) return;               // sin camara creible no se sabe que es "objeto"
    vec2 cam = floor(uSign * camera_.xy / uScale + 0.5);
    total = 0.0;
    for (int k = 0; k < 16; k++) {
        refB[k] = textureGather(uRef, at(k, vec2(0.0)), 2);
        refC[k] = uvec4(textureGather(uRef, at(k, vec2(0.0)), 1) * 255.0 + 0.5);
        mask_[k] = step(vec4(0.06), abs(refB[k] - textureGather(uOther, at(k, cam), 2)));
        // Ni la interfaz ni lo que sale de la pantalla son un objeto que se mueve
        vec2 q = at(k, cam);
        mask_[k] *= 1.0 - step(0.5, textureGather(uHud, at(k, vec2(0.0))));
        if (any(lessThan(q, vec2(0.0))) || any(greaterThan(q, vec2(1.0)))) mask_[k] = vec4(0.0);
        total += dot(mask_[k], vec4(1.0));
    }
    // Muy pocos: ruido. Casi todo el bloque: no es algo chico (cambio de escena, zona nueva)
    if (total < 4.0 || total > 40.0) return;
    float start = fine_(cam);
    float bestE = 1e9;
    vec2 best = cam;
    for (int y = -uRadius; y <= uRadius; y++) {
        for (int x = -uRadius; x <= uRadius; x++) {
            vec2 d = cam + 2.0 * vec2(x, y);
            float e = rough(d);
            if (e < bestE) { bestE = e; best = d; }
        }
    }
    vec2 center = best;
    bestE = 1e9;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            float e = fine_(center + vec2(x, y));
            if (e < bestE) { bestE = e; best = center + vec2(x, y); }
        }
    }
    // Solo si de verdad explica esos pixeles: un parecido a medias es un retazo
    if (bestE < 0.4 * start && bestE < 0.04) fragColor = vec4(best * uScale, 0.4 * bestE, 2.0 + old.w); // w > 2: hallado aca
}
""";

    // Mediana 3x3 que respeta a un grupo chico que coincide bien (no borra objetos)
    private static final String MEDIAN = HEAD + """
uniform sampler2D uTex;
out vec4 fragColor;
vec2 med3(vec2 a, vec2 b, vec2 c) { return max(min(a, b), min(max(a, b), c)); }
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 last = textureSize(uTex, 0) - 1;
    vec4 own = texelFetch(uTex, p, 0);
    vec4 all_[9];
    vec2 lo[3], md[3], hi[3];
    int friends = -1;
    for (int x = 0; x < 3; x++) {
        for (int y = 0; y < 3; y++) {
            vec4 n = texelFetch(uTex, clamp(p + ivec2(x - 1, y - 1), ivec2(0), last), 0);
            all_[x * 3 + y] = n;
            if (distance(n.xy, own.xy) < 3.0) friends++;
        }
        vec2 a = all_[x * 3].xy, b = all_[x * 3 + 1].xy, c = all_[x * 3 + 2].xy;
        lo[x] = min(min(a, b), c);
        md[x] = med3(a, b, c);
        hi[x] = max(max(a, b), c);
    }
    vec2 v = med3(max(max(lo[0], lo[1]), lo[2]), med3(md[0], md[1], md[2]), min(min(hi[0], hi[1]), hi[2]));
    if (friends >= 1 && own.z < 0.035) { fragColor = own; return; }
    // El error guardado es el del vector que sale
    vec4 out_ = own;
    float near = distance(own.xy, v);
    for (int i = 0; i < 9; i++) {
        float d = distance(all_[i].xy, v);
        if (d < near - 0.01) { near = d; out_ = all_[i]; }
    }
    fragColor = vec4(v, out_.zw);
}
""";

    private static final String SPLAT_VS = """
#version 310 es
precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D uField;
uniform sampler2D uCam;
uniform vec2 uSize;
uniform vec2 uScale;
uniform float uSign;
flat out vec3 vData;
void main() {
    int w = textureSize(uField, 0).x;
    ivec2 cell = ivec2(gl_VertexID % w, gl_VertexID / w);
    vec4 f = texelFetch(uField, cell, 0);
    vec2 u = uSign * f.xy;                       // movimiento anterior -> actual
    vec2 cam = texelFetch(uCam, ivec2(0), 0).xy;
    vec2 mid = vec2(cell * 4) + 2.0 + 0.5 * f.xy / uScale;
    vData = vec3(u, f.z);
    bool use_ = f.w > 1.5 && distance(u, cam) > 6.0;
    gl_Position = use_ ? vec4(mid / uSize * 2.0 - 1.0, clamp(f.z * 4.0, 0.0, 0.9), 1.0)
                       : vec4(3.0, 3.0, 0.0, 1.0);
    gl_PointSize = 6.0;
}
""";

    private static final String SPLAT_FS = HEAD + """
flat in vec3 vData;
out vec4 fragColor;
void main() { fragColor = vec4(vData, 1.0); }
""";

    // Capa de interfaz. r = cuanto hace que el pixel es identico con la camara en movimiento,
    // gb = gradiente medio en el mismo lugar, a = cuanto se sostiene ese gradiente
    private static final String HUD = HEAD + """
uniform sampler2D uPrev;
uniform sampler2D uCur;
uniform sampler2D uState;
uniform sampler2D uCam;
uniform sampler2D uConf;
out vec4 fragColor;

float luma(sampler2D s, ivec2 p, ivec2 last) {
    return dot(texelFetch(s, clamp(p, ivec2(0), last), 0).rgb, vec3(0.299, 0.587, 0.114));
}

// Los cuatro lados: la diferencia mas marcada de cada eje
vec2 gradient(sampler2D s, ivec2 p, ivec2 last) {
    float c = luma(s, p, last);
    float r = luma(s, p + ivec2(1, 0), last) - c, l = c - luma(s, p - ivec2(1, 0), last);
    float u = luma(s, p + ivec2(0, 1), last) - c, d = c - luma(s, p - ivec2(0, 1), last);
    return vec2(abs(r) > abs(l) ? r : l, abs(u) > abs(d) ? u : d);
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 last = textureSize(uCur, 0) - 1;
    vec4 st = texelFetch(uState, p, 0);
    // Cambio de escena en el par anterior: empezar de cero
    if (textureLod(uConf, vec2(0.5), 16.0).a > 0.5) { fragColor = vec4(0.0); return; }
    vec4 cam = texelFetch(uCam, ivec2(0), 0);
    float speed = length(cam.xy);
    // Con la camara quieta todo parece interfaz: no se junta evidencia
    if (cam.w < 0.5 || speed < 3.0) { fragColor = st; return; }

    vec3 diff_ = abs(texelFetch(uCur, p, 0).rgb - texelFetch(uPrev, p, 0).rgb);
    float same = max(diff_.r, max(diff_.g, diff_.b)) < 0.012 ? 1.0 : 0.0;
    float id = mix(st.r, same, same > 0.5 ? 0.3 : 0.5);

    vec2 g = gradient(uCur, p, last);
    vec2 mean = st.gb == vec2(0.0) ? vec2(0.0) : (st.gb - 128.0 / 255.0) * 2.0;
    float agree = st.a;
    // Un borde paralelo al movimiento parece quieto aunque sea fondo: no informa
    vec2 dir = length(mean) > 0.04 ? mean : g;
    bool informs = length(dir) > 0.03 && abs(dot(normalize(dir), cam.xy)) > 2.0;
    if (informs) {
        vec2 gp = gradient(uPrev, p, last);
        // Identico en los dos frames, o que al menos no cambie de sentido (boton translucido)
        float along = dot(g, gp) / max(dot(g, g), dot(gp, gp) + 1e-5);
        float holds = smoothstep(0.15, 0.6, along) * step(0.04, length(g));
        agree = mix(agree, holds, 0.3);
        mean = mix(mean, 0.5 * (g + gp), 0.3);
    } else if (length(dir) <= 0.03) {
        agree *= 0.97;
        mean *= 0.97;
    }
    fragColor = vec4(id, clamp(mean * 0.5 + 128.0 / 255.0, 0.0, 1.0), agree);
}
""";

    private static final String HUD_MASK = HEAD + """
uniform sampler2D uState;
out vec4 fragColor;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 last = textureSize(uState, 0) - 1;
    float m = 0.0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            vec4 s = texelFetch(uState, clamp(p + ivec2(x, y), ivec2(0), last), 0);
            if (s.gb != vec2(0.0) && s.a > 0.72 && length((s.gb - 128.0 / 255.0) * 2.0) > 0.045) m = 1.0;
        }
    }
    // Opaco: identico por varios pares aunque sea liso (copiar lo identico no hace dano)
    if (texelFetch(uState, p, 0).r > 0.75) m = max(m, 0.4);
    fragColor = vec4(m);
}
""";

    private static final String HUD_COARSE = HEAD + """
uniform sampler2D uMask;
uniform vec2 uSize;
out vec4 fragColor;
void main() {
    vec2 size = vec2(textureSize(uMask, 0));
    vec2 scale = size / uSize;
    vec2 first = (gl_FragCoord.xy - 0.5) * scale;
    float m = 0.0;
    for (int y = 0; y < 2; y++) {
        for (int x = 0; x < 2; x++) {
            vec4 g = textureGather(uMask, (first + (vec2(x, y) + 0.5) * scale * 0.5) / size);
            m = max(m, max(max(g.x, g.y), max(g.z, g.w)));
        }
    }
    fragColor = vec4(m > 0.7 ? 1.0 : 0.0);
}
""";

    private static final String TAPS = """
uniform sampler2D uPrevF;
uniform sampler2D uCurF;
uniform sampler2D uB;
uniform sampler2D uFw;
uniform sampler2D uCam;
uniform vec2 uSize;
uniform vec2 uSrc;
uniform vec2 uFieldMap;

vec2 fromB(vec2 at) { return -textureLod(uB, at * uFieldMap, 0.0).xy; }
vec2 fromF(vec2 at) { return textureLod(uFw, at * uFieldMap, 0.0).xy; }

float tap(vec2 a, vec2 b) {
    vec4 p = textureLod(uPrevF, a, 0.0);
    vec4 c = textureLod(uCurF, b, 0.0);
    uint x = uint(textureLod(uPrevF, (floor(a * uSize) + 0.5) / uSize, 0.0).g * 255.0 + 0.5);
    uint y = uint(textureLod(uCurF, (floor(b * uSize) + 0.5) / uSize, 0.0).g * 255.0 + 0.5);
    return abs(p.b - c.b) + 0.008 * float(bitCount(x ^ y));
}

uniform sampler2D uHud;

// Error de un movimiento en el instante medio. Las muestras que caen en la interfaz no cuentan
float error(vec2 uv, vec2 u) {
    vec2 h = 0.5 * u / uSrc;
    vec2 px = 1.0 / uSize;
    float e = 0.0;
    vec2 o[5] = vec2[](vec2(0.0), vec2(-1.0, -0.5), vec2(0.5, -1.0), vec2(1.0, 0.5), vec2(-0.5, 1.0));
    float n = 0.0;
    bool here = textureLod(uHud, uv, 0.0).r > 0.5;
    for (int i = 0; i < 5; i++) {
        vec2 a = uv - h + o[i] * px, b = uv + h + o[i] * px;
        if (!here && (textureLod(uHud, a, 0.0).r > 0.5 || textureLod(uHud, b, 0.0).r > 0.5)) continue;
        // Fuera de la pantalla no hay nada que comparar
        if (texelFetch(uCam, ivec2(0), 0).w > 0.5
                && (any(lessThan(min(a, b), vec2(0.0))) || any(greaterThan(max(a, b), vec2(1.0))))) continue;
        e += tap(a, b);
        n += 1.0;
    }
    if (n > 0.0) return e / n;
    // Sin muestras: solo la camara es creible; otro vector no puede ganar por falta de pruebas
    return distance(u, texelFetch(uCam, ivec2(0), 0).xy) < 3.0 ? 0.022 : 0.08;
}
""";

    // Vector por pixel. Salida: xy = movimiento anterior -> actual, z = error, w = error de la camara
    private static final String SELECT = HEAD + TAPS + """
uniform sampler2D uProj;
out vec4 fragColor;
vec2 uv, guide, best;
float bestCost, bestErr;

void consider(vec2 u, float bonus) {
    if (bestCost < 1e8 && length(u - best) < 0.75) return;
    float e = error(uv, u);
    float c = e + 0.0004 * min(length(u - guide), 24.0) - bonus;
    // La trayectoria tiene que pasar por aca: que al menos un lado lo confirme
    if (e > 0.02) {
        vec2 h = 0.5 * u / uSrc;
        float d = min(length(fromF(uv - h) - u), length(fromB(uv + h) - u));
        c += 0.03 * min(d / 8.0, 1.0);
    }
    if (c < bestCost) { bestCost = c; bestErr = e; best = u; }
}

void main() {
    uv = gl_FragCoord.xy / uSize;
    vec2 cam = texelFetch(uCam, ivec2(0), 0).xy;
    float camErr = error(uv, cam);
    guide = fromB(uv);
    best = vec2(0.0);
    bestCost = 1e9;
    bestErr = 1e9;

    float nearHud = 0.0;
    for (int i = 0; i < 4; i++) {
        vec2 o = vec2((i & 1) * 2 - 1, (i >> 1) * 2 - 1) * 4.0 / uSize;
        nearHud = max(nearHud, textureLod(uHud, uv + o, 0.0).r);
    }
    consider(cam, nearHud > 0.5 ? 0.012 : 0.002);
    consider(vec2(0.0), 0.0);
    consider(guide, 0.0);
    // Un objeto que va a pasar por aca tapa al fondo
    vec4 pr = texelFetch(uProj, ivec2(gl_FragCoord.xy), 0);
    if (pr.w > 0.5 && error(uv, pr.xy) < 0.04) consider(pr.xy, 0.03);
    if (bestErr > 0.012) {
        vec2 f = fromF(uv);
        consider(f, 0.0);
        consider(fromB(uv + 0.5 * guide / uSrc), 0.0);
        consider(fromF(uv - 0.5 * f / uSrc), 0.0);
        ivec2 last = textureSize(uB, 0) - 1;
        ivec2 g = ivec2(floor(uv * uFieldMap * vec2(last + 1) - 0.5));
        for (int j = 0; j < 2; j++) {
            for (int i = 0; i < 2; i++) {
                consider(-texelFetch(uB, clamp(g + ivec2(i, j), ivec2(0), last), 0).xy, 0.0);
            }
        }
    }
    fragColor = vec4(best, bestErr, camErr);
}
""";

    // Una vez por par. r = confianza, g = la camara sirve, b = oclusion (0 nada, .5 solo el actual,
    // 1 solo el anterior), a = sin explicar
    private static final String CONF = HEAD + TAPS + """
uniform sampler2D uSel;
uniform sampler2D uObj0;     // bloques del anterior con un objeto hallado
uniform sampler2D uObj1;     // idem del actual
out vec4 fragColor;
bool objectAt(sampler2D f, vec2 uv) {
    ivec2 cell = ivec2(floor(uv * uSize / 4.0));
    return texelFetch(f, clamp(cell, ivec2(0), textureSize(f, 0) - 1), 0).w > 1.5;
}
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 last = textureSize(uSel, 0) - 1;
    vec2 uv = gl_FragCoord.xy / uSize;
    vec4 s = texelFetch(uSel, p, 0);
    float lo = 1.0, hi = 0.0;
    float agree = 0.0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            float b = textureLod(uCurF, uv + vec2(x, y) / uSize, 0.0).b;
            lo = min(lo, b);
            hi = max(hi, b);
            vec2 n = texelFetch(uSel, clamp(p + 2 * ivec2(x, y), ivec2(0), last), 0).xy;
            if (distance(n, s.xy) < 4.0 + 0.05 * length(s.xy)) agree += 1.0;
        }
    }
    float contrast = hi - lo;
    vec2 h = 0.5 * s.xy / uSrc;
    float tol = uSrc.x / uSize.x + 2.0 + 0.1 * length(s.xy);
    bool f0 = length(fromF(uv - h) - s.xy) < tol;
    bool f1 = length(fromB(uv + h) - s.xy) < tol;
    // Error en relacion con el contraste, y acuerdo con los dos sentidos y los vecinos
    float err = s.z, camErr = s.w;
    for (int i = 0; i < 4; i++) {
        vec4 n = texelFetch(uSel, clamp(p + ivec2((i & 1) * 4 - 2, (i >> 1) * 4 - 2), ivec2(0), last), 0);
        err += n.z;
        camErr += n.w;
    }
    err /= 5.0;
    camErr /= 5.0;
    float limit = 0.022 + 0.1 * contrast;
    float good = 1.0 - smoothstep(1.2, 1.9, min(err, s.z) / limit);
    if (!f0 && !f1) good *= s.z < 0.025 ? 0.8 : 0.25;
    good *= smoothstep(1.0, 4.0, agree) * 0.5 + 0.5;
    float camOk = 1.0 - smoothstep(1.1, 1.7, s.w / limit);
    // Zonas que se destapan o se tapan: salen del unico frame donde existen
    float occ = 0.0;
    if (f0 != f1 && s.z > 0.035) occ = f1 ? 0.5 : 1.0;
    // Donde el vector propio no convence, la pregunta es desde que frame se ve el fondo de la camara
    vec4 cam = texelFetch(uCam, ivec2(0), 0);
    if (good < 0.4 && cam.w > 0.5) {
        vec2 c = 0.5 * cam.xy / uSrc;
        bool g0 = length(fromF(uv - c) - cam.xy) < tol;
        bool g1 = length(fromB(uv + c) - cam.xy) < tol;
        occ = g0 == g1 ? 0.0 : g1 ? 0.5 : 1.0;
    }
    // Estela de un objeto hallado por la segunda busqueda: un frame lo tiene aca y el otro no
    vec2 h_ = 0.5 * cam.xy / uSrc;
    bool o0 = objectAt(uObj0, uv - h_), o1 = objectAt(uObj1, uv + h_);
    if (cam.w > 0.5 && o0 != o1 && (s.z > 0.03 || distance(s.xy, cam.xy) < 6.0)
            && abs(textureLod(uPrevF, uv - h_, 0.0).r - textureLod(uCurF, uv + h_, 0.0).r) > 0.04) {
        good = 0.0;
        camOk = 1.0;
        occ = o0 ? 0.5 : 1.0;
    }
    // Si la camara explica bien el cuadro entero no es un cambio de escena, aunque la textura
    // fina no calce bloque a bloque
    bool pan = cam.w > 0.5 && cam.z < 0.3;
    float unexplained = (!pan && good < 0.5 && camOk < 0.5 && err > 0.031 && camErr > 0.042) ? 1.0 : 0.0;
    fragColor = vec4(good, camOk, occ, unexplained);
}
""";

    // Para el instante uT: la escalera de salida limpia. Salida: xy = vector, z y w = pesos
    private static final String RESOLVE = HEAD + """
uniform sampler2D uSel;
uniform sampler2D uConf;
uniform sampler2D uCam;
uniform vec2 uSize;
uniform vec2 uSrc;
uniform float uT;
out vec4 fragColor;
void main() {
    vec2 uv = gl_FragCoord.xy / uSize;
    vec2 nearest = uT < 0.5 ? vec2(1.0, 0.0) : vec2(0.0, 1.0);
    // Cambio de escena: por la proporcion de bloques sin explicar, no por el error promedio
    if (textureLod(uConf, vec2(0.5), 16.0).a > 0.5) {
        fragColor = vec4(0.0, 0.0, nearest);
        return;
    }
    vec2 u = textureLod(uSel, uv, 0.0).xy;
    vec2 at = uv + (0.5 - uT) * u / uSrc;
    u = textureLod(uSel, at, 0.0).xy;
    vec4 c = textureLod(uConf, at, 0.0);
    vec4 cam = texelFetch(uCam, ivec2(0), 0);
    vec2 w = vec2(1.0);
    // La escalera se baja por zonas: un pixel dudoso suelto entre seguros sigue a su vector
    if (c.r >= 0.4 || (c.b < 0.25 && textureLod(uConf, at, 3.0).r >= 0.65)) {
        if (c.b > 0.75) w = vec2(1.0, 0.0);
        else if (c.b > 0.25) w = vec2(0.0, 1.0);
    } else if (cam.w > 0.5 && (c.g >= 0.5 || c.b > 0.25 || cam.z < 0.2)) {
        u = cam.xy;                              // solo la camara
        if (c.b > 0.75) w = vec2(1.0, 0.0);      // y del unico frame donde el fondo se ve
        else if (c.b > 0.25) w = vec2(0.0, 1.0);
    } else if (c.g >= 0.2 || textureLod(uSel, uv, 0.0).z < 0.09) {
        u = vec2(0.0);                           // mezcla
    } else {
        u = vec2(0.0);                           // el frame real mas cercano
        w = nearest;
    }
    // Lo que cae fuera de la pantalla no existe en ese frame
    vec2 q0 = uv - uT * u / uSrc;
    vec2 q1 = uv + (1.0 - uT) * u / uSrc;
    if (any(lessThan(q0, vec2(0.0))) || any(greaterThan(q0, vec2(1.0)))) w.x = 0.0;
    if (any(lessThan(q1, vec2(0.0))) || any(greaterThan(q1, vec2(1.0)))) w.y = 0.0;
    if (w.x + w.y < 0.01) w = nearest;
    fragColor = vec4(u, w);
}
""";

    private static final String WARP = HEAD + """
uniform sampler2D uPrev;
uniform sampler2D uCur;
uniform sampler2D uMotion;
uniform sampler2D uHud;
uniform vec2 uOut;
uniform vec2 uSrc;
uniform float uT;
out vec4 fragColor;

float mismatch(vec2 uv, vec2 u) {
    if (textureLod(uHud, uv - uT * u / uSrc, 0.0).r > 0.7
            || textureLod(uHud, uv + (1.0 - uT) * u / uSrc, 0.0).r > 0.7) return 9.0;
    vec3 d = textureLod(uPrev, uv - uT * u / uSrc, 0.0).rgb - textureLod(uCur, uv + (1.0 - uT) * u / uSrc, 0.0).rgb;
    return dot(abs(d), vec3(1.0));
}

void main() {
    vec2 uv = gl_FragCoord.xy / uOut;
    vec4 m = textureLod(uMotion, uv, 0.0);
    // El campo sigue los bordes: si los vecinos discrepan, cada pixel elige el que le calza
    ivec2 size = textureSize(uMotion, 0);
    ivec2 base = ivec2(floor(uv * vec2(size) - 0.5));
    vec4 n[4];
    float spread = 0.0;
    for (int i = 0; i < 4; i++) {
        n[i] = texelFetch(uMotion, clamp(base + ivec2(i & 1, i >> 1), ivec2(0), size - 1), 0);
        spread = max(spread, distance(n[i].xy, m.xy));
    }
    if (spread > 1.5 && m.z + m.w > 1.5) {
        float best = mismatch(uv, m.xy);
        for (int i = 0; i < 4; i++) {
            if (n[i].z + n[i].w < 1.5) continue;
            float e = mismatch(uv, n[i].xy);
            if (e < best - 0.02) { best = e; m = n[i]; }
        }
    }
    vec2 u = m.xy / uSrc;
    vec2 q0 = uv - uT * u;
    vec2 q1 = uv + (1.0 - uT) * u;
    float hud = textureLod(uHud, uv, 0.0).r;
    float a = (1.0 - uT) * m.z;
    float b = uT * m.w;
    // El fondo nunca toma muestras de la interfaz
    if (hud < 0.7) {
        bool h0 = textureLod(uHud, q0, 0.0).r > 0.7;
        bool h1 = textureLod(uHud, q1, 0.0).r > 0.7;
        if (h0 && !h1) { a = 0.0; b = 1.0; }
        else if (h1 && !h0) { b = 0.0; a = 1.0; }
        else if (h0 && h1) { q0 = uv; q1 = uv; a = 1.0 - uT; b = uT; }
    }
    vec3 c = (textureLod(uPrev, q0, 0.0).rgb * a + textureLod(uCur, q1, 0.0).rgb * b) / max(a + b, 1e-4);
    if (hud > 0.2) {
        vec3 p = textureLod(uPrev, uv, 0.0).rgb;
        vec3 q = textureLod(uCur, uv, 0.0).rgb;
        vec3 d = abs(p - q);
        float change = max(d.r, max(d.g, d.b));
        if (change < 0.012) c = q;                       // opaco: se copia
        else if (hud > 0.7) c = mix(p, q, uT);           // translucido: se mezcla en el lugar
    }
    fragColor = vec4(c, 1.0);
}
""";

    // El frame siguiente se atrasa: la camara sigue un poco, la interfaz no se mueve
    private static final String EXTRAPOLATE = HEAD + """
uniform sampler2D uCur;
uniform sampler2D uCam;
uniform sampler2D uHud;
uniform vec2 uOut;
uniform vec2 uSrc;
uniform float uAlpha;
out vec4 fragColor;
void main() {
    vec2 uv = gl_FragCoord.xy / uOut;
    vec4 cam = texelFetch(uCam, ivec2(0), 0);
    vec2 q = clamp(uv - uAlpha * cam.xy * cam.w / uSrc, vec2(0.0), vec2(1.0));
    if (textureLod(uHud, uv, 0.0).r > 0.7 || textureLod(uHud, q, 0.0).r > 0.7) q = uv;
    fragColor = vec4(textureLod(uCur, q, 0.0).rgb, 1.0);
}
""";
}
