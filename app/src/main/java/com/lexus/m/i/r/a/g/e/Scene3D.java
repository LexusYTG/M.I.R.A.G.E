package com.lexus.m.i.r.a.g.e;

import android.opengl.GLES30;

/** El "juego" del benchmark: una ciudad 3D con profundidad, objetos en movimiento y HUD fijo. */
final class Scene3D {
    private static final int CUBES = 1 + 400 + 120 + 60; // suelo, edificios, postes, autos
    final Gl.Target color;
    private final int program, uTime, uAspect;

    Scene3D(int w, int h) {
        color = Gl.target(w, h, GLES30.GL_RGBA8, GLES30.GL_LINEAR, 1); // queda enlazado su fbo
        int[] rb = new int[1];
        GLES30.glGenRenderbuffers(1, rb, 0);
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, rb[0]);
        GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT24, w, h);
        GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                GLES30.GL_RENDERBUFFER, rb[0]);
        program = Gl.program(VS, FS);
        uTime = GLES30.glGetUniformLocation(program, "uTime");
        uAspect = GLES30.glGetUniformLocation(program, "uAspect");
    }

    void render(float time) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, color.fbo);
        GLES30.glViewport(0, 0, color.w, color.h);
        GLES30.glClearColor(0.55f, 0.68f, 0.85f, 1);
        GLES30.glEnable(GLES30.GL_DEPTH_TEST);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT | GLES30.GL_DEPTH_BUFFER_BIT);
        GLES30.glUseProgram(program);
        GLES30.glUniform1f(uTime, time);
        GLES30.glUniform1f(uAspect, (float) color.w / color.h);
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLES, 0, 36, CUBES);
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        // HUD: mira y barra de vida, quietas como en un juego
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
out vec3 vPos, vNormal, vColor;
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
    vColor = 0.35 + 0.4 * vec3(r, r2, hash(float(i) + 3.0));
    if (i == 0) {
        at = vec3(0.0, -1.0, 0.0); half_ = vec3(90.0, 1.0, 90.0); vColor = vec3(0.25);
    } else if (i <= 400) {
        int j = i - 1;
        at = vec3(float(j % 20) - 9.5, 0.0, float(j / 20) - 9.5) * 6.0;
        half_ = vec3(1.6, 1.0 + 6.0 * r * r, 1.6); at.y = half_.y;
    } else if (i <= 520) {
        int j = i - 401;
        at = vec3(float(j % 12) * 6.0 - 33.0 + 2.3, 1.6, float(j / 12) * 6.0 - 27.0);
        half_ = vec3(0.07, 1.6, 0.07); vColor = vec3(0.08);
    } else {
        int j = i - 521;
        float run = mod(r * 120.0 + uTime * (5.0 + 9.0 * r2), 120.0) - 60.0;
        float lane = float(j % 10) * 6.0 - 24.0;
        at = j < 30 ? vec3(run, 0.4, lane) : vec3(lane, 0.4, run);
        half_ = j < 30 ? vec3(0.9, 0.4, 0.45) : vec3(0.45, 0.4, 0.9);
        vColor = vec3(r, 0.2, 1.0 - r);
    }
    vPos = at + v * half_;
    vNormal = n;
    // cámara: da vueltas por la ciudad mirando hacia adelante y un poco al costado
    float t = uTime * 0.16;
    vec3 eye = vec3(cos(t) * 27.0, 5.0, sin(t) * 27.0);
    vec3 fw = normalize(vec3(-sin(t) - 0.35 * cos(t), -0.12, cos(t) - 0.35 * sin(t)));
    vec3 right = normalize(cross(fw, vec3(0, 1, 0))), up = cross(right, fw);
    vec3 d = vPos - eye;
    vec3 c = vec3(dot(d, right), dot(d, up), dot(d, fw));
    gl_Position = vec4(c.x * 1.3 / uAspect, c.y * 1.3, c.z * 1.002 - 0.6006, c.z);
}
""";

    private static final String FS = """
#version 300 es
precision highp float;
in vec3 vPos, vNormal, vColor;
out vec4 fragColor;
void main() {
    vec3 c = vColor * (0.45 + 0.55 * max(dot(vNormal, normalize(vec3(0.5, 0.8, 0.3))), 0.0));
    vec2 p = abs(vNormal.y) > 0.5 ? vPos.xz : vec2(vPos.x + vPos.z, vPos.y);
    if (abs(vNormal.y) < 0.5) {
        vec2 w = fract(p * vec2(1.3, 1.1));
        if (w.x > 0.25 && w.x < 0.8 && w.y > 0.3 && w.y < 0.8) c *= 0.35;
    } else if (vPos.y < 0.1) {
        c *= mod(floor(p.x) + floor(p.y), 2.0) < 1.0 ? 1.0 : 0.7;
    }
    c *= 0.92 + 0.16 * fract(sin(dot(floor(p * 9.0), vec2(12.9, 78.2))) * 437.5);
    fragColor = vec4(mix(c, vec3(0.55, 0.68, 0.85), smoothstep(25.0, 90.0, 1.0 / gl_FragCoord.w)), 1.0);
}
""";
}
