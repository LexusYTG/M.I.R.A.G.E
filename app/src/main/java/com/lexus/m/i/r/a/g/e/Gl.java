package com.lexus.m.i.r.a.g.e;

import android.opengl.GLES30;

/** Utilidades mínimas de OpenGL ES compartidas por el escalador y la generación de fotogramas. */
final class Gl {
    private Gl() {
    }

    /** Textura con su framebuffer. */
    static final class Target {
        final int tex, fbo, w, h;

        private Target(int tex, int fbo, int w, int h) {
            this.tex = tex;
            this.fbo = fbo;
            this.w = w;
            this.h = h;
        }

        void delete() {
            GLES30.glDeleteFramebuffers(1, new int[]{fbo}, 0);
            GLES30.glDeleteTextures(1, new int[]{tex}, 0);
        }
    }

    /** Triángulo que cubre toda la pantalla. */
    private static final String VS = """
            #version 300 es
            out vec2 vUv;
            void main() {
                vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
                vUv = p;
                gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
            """;

    private static int compile(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("Shader: " + GLES30.glGetShaderInfoLog(s));
        return s;
    }

    /** Lee el texel exacto: no depende del filtro de la textura, que la generación necesita lineal. */
    static final String FS_NEAREST = """
            #version 300 es
            precision mediump float;
            uniform mediump sampler2D uTex;
            in highp vec2 vUv;
            out vec4 fragColor;
            void main() {
                highp ivec2 size = textureSize(uTex, 0);
                highp ivec2 p = min(ivec2(vUv * vec2(size)), size - 1);
                fragColor = vec4(texelFetch(uTex, p, 0).rgb, 1.0);
            }
            """;

    static int program(String fs) {
        return program(fs.startsWith("#version 310") ? VS.replace("300 es", "310 es") : VS, fs);
    }

    static int program(String vs, String fs) {
        int p = GLES30.glCreateProgram();
        GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs));
        GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs));
        GLES30.glLinkProgram(p);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("Link: " + GLES30.glGetProgramInfoLog(p));
        return p;
    }

    /** Asigna a cada sampler la unidad de textura de su posición en la lista. */
    static void samplers(int program, String... names) {
        GLES30.glUseProgram(program);
        for (int i = 0; i < names.length; i++) i1(program, names[i], i);
    }

    static void i1(int program, String name, int v) {
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, name), v);
    }

    static void f1(int program, String name, float v) {
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, name), v);
    }

    static void f2(int program, String name, float x, float y) {
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, name), x, y);
    }

    static Target target(int w, int h, int format, int filter, int levels) {
        int[] id = new int[1];
        GLES30.glGenTextures(1, id, 0);
        int tex = id[0];
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, levels, format, w, h);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER,
                levels > 1 ? GLES30.GL_LINEAR_MIPMAP_NEAREST : filter);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glGenFramebuffers(1, id, 0);
        int fbo = id[0];
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, tex, 0);
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw new RuntimeException("La GPU no admite dibujar en el formato 0x" + Integer.toHexString(format));
        }
        return new Target(tex, fbo, w, h);
    }

    static void pass(Target t) {
        pass(t.fbo, t.w, t.h);
    }

    private static final int[] SCREEN = {GLES30.GL_COLOR}, TEXTURE = {GLES30.GL_COLOR_ATTACHMENT0};

    /** Destino de una pasada a pantalla completa. Invalidar evita que la GPU recargue lo anterior. */
    static void pass(int fbo, int w, int h) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
        GLES30.glViewport(0, 0, w, h);
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, fbo == 0 ? SCREEN : TEXTURE, 0);
    }

    static void texture(int unit, int tex) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
    }

    static void draw() {
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
    }
}
