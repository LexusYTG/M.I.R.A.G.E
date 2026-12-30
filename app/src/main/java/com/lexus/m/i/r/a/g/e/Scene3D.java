package com.lexus.m.i.r.a.g.e;

import android.opengl.GLES30;

/**
 * El "juego" del benchmark: una ciudad al atardecer con un recorrido de cámara fijo, bloom,
 * tone mapping, viñeta y HUD. Todo depende solo del tiempo: cada pasada ve lo mismo.
 */
final class Scene3D {
    static final int ROUTE_SECONDS = 15;
    private static final int CUBES = 1 + 400 + 120 + 60 + 120; // suelo, edificios, postes, autos, faroles
    /** Esquinas {x, z} del recorrido, todas sobre calles. */
    private static final float[][] ROUTE = {
            {-24, -36}, {-24, 0}, {0, 0}, {0, 24}, {24, 24}, {24, -12}, {-6, -12}};

    final Gl.Target color;
    private final Gl.Target hdr, glowA, glowB;
    private final int city, sky, bright, blur, compose;

    Scene3D(int w, int h) {
        color = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        int gw = Math.max(2, w / 4), gh = Math.max(2, h / 4);
        glowA = Gl.target(gw, gh, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        glowB = Gl.target(gw, gh, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1);
        hdr = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1); // queda enlazado su fbo
        int[] rb = new int[1];
        GLES30.glGenRenderbuffers(1, rb, 0);
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, rb[0]);
        GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT24, w, h);
        GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                GLES30.GL_RENDERBUFFER, rb[0]);
        city = Gl.program(VS, FS);
        sky = Gl.program(SKY);
        bright = Gl.program(BRIGHT);
        blur = Gl.program(BLUR);
        compose = Gl.program(COMPOSE);
        Gl.samplers(compose, "uTex", "uGlow");
    }

    /** Punto del recorrido a {@code s} unidades del principio. */
    private static float[] along(float s) {
        for (int i = 0; ; i++) {
            float[] a = ROUTE[i], b = ROUTE[i + 1];
            float len = Math.abs(b[0] - a[0]) + Math.abs(b[1] - a[1]); // tramos rectos en un eje
            if (s <= len || i == ROUTE.length - 2) {
                float f = s / len;
                return new float[]{a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f};
            }
            s -= len;
        }
    }

    /** Promedio de tres puntos: redondea las esquinas sin meterse en los edificios. */
    private static float[] smooth(float s, float r) {
        float[] a = along(s - r), b = along(s), c = along(s + r);
        return new float[]{(a[0] + b[0] + c[0]) / 3, (a[1] + b[1] + c[1]) / 3};
    }

    void render(float time) {
        float length = 0;
        for (int i = 0; i < ROUTE.length - 1; i++) {
            length += Math.abs(ROUTE[i + 1][0] - ROUTE[i][0]) + Math.abs(ROUTE[i + 1][1] - ROUTE[i][1]);
        }
        float p = Math.max(0, Math.min(1, time / ROUTE_SECONDS));
        float[] eye = smooth(p * length, 1.4f), look = smooth(p * length + 7, 3f);
        float rise = Math.max(0, (p - 0.75f) * 4);
        float height = 2.4f + 10 * rise * rise * (3 - 2 * rise); // al final sube y mira la ciudad
        float fx = look[0] - eye[0], fz = look[1] - eye[1], fy = -0.05f * height;
        float n = (float) Math.sqrt(fx * fx + fy * fy + fz * fz);
        fx /= n;
        fy /= n;
        fz /= n;
        float m = (float) Math.sqrt(fx * fx + fz * fz), rx = -fz / m, rz = fx / m;
        float[] basis = {rx, 0, rz, -rz * fy, rz * fx - rx * fz, rx * fy, fx, fy, fz}; // derecha, arriba, frente

        Gl.pass(hdr);
        GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT);
        use(sky, basis);
        Gl.draw();
        GLES30.glEnable(GLES30.GL_DEPTH_TEST);
        use(city, basis);
        Gl.f1(city, "uTime", time);
        GLES30.glUniform3f(GLES30.glGetUniformLocation(city, "uEye"), eye[0], height, eye[1]);
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLES, 0, 36, CUBES);
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);

        post(bright, hdr, glowA, 1f / hdr.w, 1f / hdr.h);
        for (int i = 1; i <= 2; i++) {
            post(blur, glowA, glowB, (float) i / glowA.w, 0);
            post(blur, glowB, glowA, 0, (float) i / glowA.h);
        }
        Gl.texture(1, glowA.tex);
        post(compose, hdr, color, 1f / color.w, 1f / color.h);
        hud();
    }

    private void use(int program, float[] basis) {
        GLES30.glUseProgram(program);
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(program, "uBasis"), 1, false, basis, 0);
        Gl.f1(program, "uAspect", (float) color.w / color.h);
    }

    private static void post(int program, Gl.Target from, Gl.Target to, float dx, float dy) {
        Gl.pass(to);
        GLES30.glUseProgram(program);
        Gl.f2(program, "uStep", dx, dy);
        Gl.texture(0, from.tex);
        Gl.draw();
    }

    /** Mira y barra de vida, quietas como en un juego. */
    private void hud() {
        GLES30.glEnable(GLES30.GL_SCISSOR_TEST);
        int cx = color.w / 2, cy = color.h / 2, u = Math.max(2, color.h / 180);
        box(cx - 6 * u, cy - u / 2, 12 * u, u, 0.2f, 1f, 0.3f);
        box(cx - u / 2, cy - 6 * u, u, 12 * u, 0.2f, 1f, 0.3f);
        box(6 * u, 6 * u, 50 * u, 5 * u, 0.9f, 0.15f, 0.15f);
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST);
    }

    private static void box(int x, int y, int w, int h, float r, float g, float b) {
        GLES30.glScissor(x, y, w, h);
        GLES30.glClearColor(r, g, b, 1);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
    }

    private static final String VS = """
#version 300 es
precision highp float;
uniform float uTime, uAspect;
uniform vec3 uEye;
uniform mat3 uBasis;
out vec3 vPos, vNormal, vLocal;
flat out int vKind;
flat out float vSeed;
float hash(float n) { return fract(sin(n * 12.9898) * 43758.5453); }
void main() {
    int f = gl_VertexID / 6, k = gl_VertexID % 6, a = f / 2;
    vec2 q = vec2(k == 1 || k == 2 || k == 4 ? 1.0 : -1.0, k == 2 || k == 4 || k == 5 ? 1.0 : -1.0);
    float side = f % 2 == 0 ? -1.0 : 1.0;
    vec3 v = a == 0 ? vec3(side, q) : a == 1 ? vec3(q.x, side, q.y) : vec3(q, side);
    vec3 n = vec3(0.0); n[a] = side;
    int i = gl_InstanceID;
    float r = hash(float(i)), r2 = hash(float(i) + 7.0);
    vec3 at, half_;
    if (i == 0) {
        vKind = 0; at = vec3(0.0, -1.0, 0.0); half_ = vec3(90.0, 1.0, 90.0);
    } else if (i <= 400) {
        int j = i - 1; vKind = 1;
        half_ = vec3(1.6, 1.0 + 4.5 * r * r + (r2 > 0.92 ? 3.0 : 0.0), 1.6);
        at = vec3(float(j % 20) - 9.5, 0.0, float(j / 20) - 9.5) * 6.0; at.y = half_.y;
    } else if (i <= 520 || i > 580) {
        int j = i <= 520 ? i - 401 : i - 581;
        at = vec3(float(j % 12) * 6.0 - 33.0 + 2.3, 1.6, float(j / 12) * 6.0 - 27.0);
        half_ = vec3(0.06, 1.6, 0.06); vKind = 2;
        if (i > 580) { vKind = 4; at.y = 3.25; half_ = vec3(0.18, 0.09, 0.18); }
    } else {
        int j = i - 521; vKind = 3;
        float dir = j % 2 == 0 ? 1.0 : -1.0;
        float run = (mod(r * 120.0 + uTime * (4.0 + 7.0 * r2), 120.0) - 60.0) * dir;
        float lane = float(j % 10) * 6.0 - 24.0 + 0.55 * dir;
        at = j < 30 ? vec3(run, 0.35, lane) : vec3(lane, 0.35, run);
        half_ = j < 30 ? vec3(0.9, 0.3, 0.42) : vec3(0.42, 0.3, 0.9);
        // z local: hacia dónde avanza el auto
        vLocal = j < 30 ? vec3(v.z, v.y, v.x * dir) : vec3(v.x, v.y, v.z * dir);
    }
    vSeed = r;
    vPos = at + v * half_;
    vNormal = n;
    vec3 c = (vPos - uEye) * uBasis;
    gl_Position = vec4(c.x * 1.3 / uAspect, c.y * 1.3, c.z * 1.002 - 0.6006, c.z);
}
""";

    private static final String FS = """
#version 300 es
precision highp float;
precision highp int;
uniform vec3 uEye;
in vec3 vPos, vNormal, vLocal;
flat in int vKind;
flat in float vSeed;
out vec4 fragColor;
float hash(vec2 p) { return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453); }
void main() {
    vec3 sun = normalize(vec3(-0.6, 0.35, 0.7));
    float lit = max(dot(vNormal, sun), 0.0);
    vec3 light = vec3(0.22, 0.24, 0.38) + vec3(0.85, 0.48, 0.28) * lit;
    vec3 c, glow = vec3(0.0);
    if (vKind == 0) {
        vec2 d = abs(mod(vPos.xz + 3.0, 6.0) - 3.0); // distancia al centro de cada calle
        float street = min(d.x, d.y);
        c = street < 1.1 ? vec3(0.13) : vec3(0.34, 0.31, 0.3);
        c *= 0.9 + 0.2 * hash(floor(vPos.xz * 8.0));
        bool alongX = d.y < d.x;
        float run = alongX ? vPos.x : vPos.z, other = max(d.x, d.y);
        if (street < 0.05 && other > 1.6 && fract(run * 0.8) < 0.55) c = vec3(0.85, 0.7, 0.25);
        if (street < 1.0 && other > 1.15 && other < 1.7 && fract(street * 3.5) < 0.5) c = vec3(0.6);
        vec2 lamp = mod(vPos.xz - vec2(-0.7, -3.0) + 3.0, 6.0) - 3.0; // charcos de luz
        light += vec3(1.0, 0.65, 0.3) * 0.7 * exp(-dot(lamp, lamp) * 0.9);
    } else if (vKind == 1) {
        c = mix(vec3(0.45, 0.26, 0.2), vec3(0.28, 0.34, 0.45), step(0.5, vSeed)) * (0.7 + 0.6 * fract(vSeed * 7.0));
        if (abs(vNormal.y) < 0.5) {
            vec2 p = vec2(abs(vNormal.x) > 0.5 ? vPos.z : vPos.x, vPos.y) * vec2(1.9, 1.6);
            vec2 w = fract(p), cell = floor(p) + vSeed * 91.0;
            if (vPos.y < 0.8) {
                if (w.x > 0.1) { c = vec3(0.05); glow = vec3(0.9, 0.6, 0.3) * 0.45 * step(0.4, hash(vec2(cell.x, 1.0))); }
            } else if (w.x > 0.2 && w.x < 0.82 && w.y > 0.25 && w.y < 0.8) {
                c = mix(vec3(0.08, 0.1, 0.18), vec3(0.5, 0.35, 0.35), w.y * lit);
                if (hash(cell) > 0.68) glow = mix(vec3(1.0, 0.72, 0.35), vec3(0.55, 0.75, 1.0), step(0.85, hash(cell.yx))) * 0.85;
            }
        } else c *= 0.5;
    } else if (vKind == 2) {
        c = vec3(0.07);
    } else if (vKind == 3) {
        c = 0.5 + 0.45 * cos(6.283 * (vSeed + vec3(0.0, 0.33, 0.67)));
        if (vLocal.y > 0.1 && abs(vLocal.z) < 0.55) c = vec3(0.08, 0.1, 0.16);
        if (abs(vLocal.z) > 0.98 && abs(vLocal.x) > 0.4 && abs(vLocal.y + 0.1) < 0.3)
            glow = vLocal.z > 0.0 ? vec3(1.0, 0.95, 0.75) : vec3(1.0, 0.08, 0.05);
    } else {
        c = vec3(0.0); glow = vec3(1.0, 0.75, 0.4);
    }
    c = c * light + glow;
    float fog = smoothstep(18.0, 85.0, distance(vPos, uEye));
    fragColor = vec4(mix(c, vec3(0.62, 0.36, 0.38), fog), 1.0);
}
""";

    private static final String SKY = """
#version 300 es
precision highp float;
uniform mat3 uBasis;
uniform float uAspect;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec2 p = vUv * 2.0 - 1.0;
    vec3 d = normalize(uBasis * vec3(p.x * uAspect / 1.3, p.y / 1.3, 1.0));
    vec3 c = mix(vec3(0.62, 0.36, 0.38), vec3(0.08, 0.11, 0.3), smoothstep(0.0, 0.45, d.y));
    float s = max(dot(d, normalize(vec3(-0.6, 0.18, 0.7))), 0.0);
    c += vec3(1.0, 0.55, 0.2) * (pow(s, 12.0) * 0.45 + smoothstep(0.9985, 0.9992, s));
    float cloud = sin(d.x * 9.0 + sin(d.z * 7.0)) * sin(d.z * 11.0 + d.y * 23.0);
    c += vec3(0.2, 0.08, 0.08) * smoothstep(0.2, 0.9, cloud) * smoothstep(0.02, 0.2, d.y);
    fragColor = vec4(c, 1.0);
}
""";

    private static final String BRIGHT = """
#version 300 es
precision mediump float;
uniform mediump sampler2D uTex;
uniform vec2 uStep;
in highp vec2 vUv;
out vec4 fragColor;
void main() {
    vec3 c = vec3(0.0);
    for (int i = 0; i < 4; i++)
        c += texture(uTex, vUv + uStep * (vec2(float(i % 2), float(i / 2)) * 2.0 - 1.0)).rgb;
    c *= 0.25;
    fragColor = vec4(c * smoothstep(0.6, 0.95, max(c.r, max(c.g, c.b))), 1.0);
}
""";

    private static final String BLUR = """
#version 300 es
precision mediump float;
uniform mediump sampler2D uTex;
uniform vec2 uStep;
in highp vec2 vUv;
out vec4 fragColor;
void main() {
    vec3 c = texture(uTex, vUv).rgb * 0.227;
    c += (texture(uTex, vUv + uStep * 1.385).rgb + texture(uTex, vUv - uStep * 1.385).rgb) * 0.316;
    c += (texture(uTex, vUv + uStep * 3.231).rgb + texture(uTex, vUv - uStep * 3.231).rgb) * 0.070;
    fragColor = vec4(c, 1.0);
}
""";

    // Aberración cromática, bloom, curva ACES, viñeta y grano (fijo en pantalla)
    private static final String COMPOSE = """
#version 300 es
precision highp float;
uniform mediump sampler2D uTex, uGlow;
uniform vec2 uStep;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec2 o = vUv - 0.5;
    float e = dot(o, o);
    vec2 shift = o * e * uStep * 8.0;
    vec3 c = vec3(texture(uTex, vUv + shift).r, texture(uTex, vUv).g, texture(uTex, vUv - shift).b);
    c += texture(uGlow, vUv).rgb * 0.9;
    c = clamp((c * (2.51 * c + 0.03)) / (c * (2.43 * c + 0.59) + 0.14), 0.0, 1.0);
    c *= 1.0 - 0.55 * e;
    c += (fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453) - 0.5) * 0.015;
    fragColor = vec4(c, 1.0);
}
""";
}
