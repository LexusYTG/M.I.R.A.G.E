package com.lexus.m.i.r.a.g.e;

/**
 * EASU y RCAS de AMD FidelityFX Super Resolution 1.0, portados a mano a GLSL ES para Mali.
 * Copyright (c) 2021 Advanced Micro Devices, Inc. Licencia MIT (ver THIRD_PARTY_NOTICE.md).
 *
 * La matemática es la de FSR 1. Cambia cómo se ejecuta:
 * - colores y pesos en mediump (fp16): en Mali rinde hasta el doble y usa menos registros;
 *   solo las coordenadas van en highp;
 * - recíprocos nativos en lugar de las aproximaciones por bits de ffx_a.h, que exigen 32 bits;
 * - EASU sale antes en zonas lisas (6 gather en vez de 12 y sin filtro). Ahí el resultado está
 *   acotado entre los mismos cuatro texels, así que difiere como mucho en 1/255.
 */
final class Fsr {
    private Fsr() {
    }

    static final String EASU = """
            #version 310 es
            precision mediump float;
            precision highp int;
            precision mediump sampler2D;

            uniform sampler2D uTex;
            uniform highp vec4 uMap;    // salida -> entrada: escala (xy) y desplazamiento (zw)
            uniform highp vec2 uTexel;  // 1 / tamano de entrada
            out vec4 fragColor;

            const float QUIET = 1.5 / 255.0;

            // Direccion y largo del borde en una cruz a / b c d / e, con su peso bilineal
            void edge(inout vec2 dir, inout float len, float w,
                      float a, float b, float c, float d, float e) {
                vec2 g = vec2(d - b, e - a);
                vec2 m = max(vec2(abs(d - c), abs(e - c)), vec2(abs(c - b), abs(c - a)));
                vec2 l = clamp(abs(g) / max(m, vec2(1.0 / 1024.0)), 0.0, 1.0);
                dir += g * w;
                len += dot(l * l, vec2(w));
            }

            void tap(inout vec3 sum, inout float total, vec2 off, vec2 dir, vec2 len,
                     float lob, float clp, vec3 c) {
                vec2 v = vec2(dot(off, dir), dot(off, vec2(-dir.y, dir.x))) * len;
                float d2 = min(dot(v, v), clp);
                vec2 w = vec2(0.4, lob) * d2 - 1.0;
                w *= w;
                float weight = (1.5625 * w.x - 0.5625) * w.y;
                sum += c * weight;
                total += weight;
            }

            void main() {
                highp vec2 pos = floor(gl_FragCoord.xy) * uMap.xy + uMap.zw;
                highp vec2 base = floor(pos);
                vec2 pp = vec2(pos - base);

                // Primero los dos puntos que traen el cuadro central f g j k
                highp vec2 p1 = (base + vec2(0.0, 1.0)) * uTexel;
                highp vec2 p2 = (base + vec2(2.0, 1.0)) * uTexel;
                vec4 ijfeR = textureGather(uTex, p1, 0);
                vec4 ijfeG = textureGather(uTex, p1, 1);
                vec4 ijfeB = textureGather(uTex, p1, 2);
                vec4 klhgR = textureGather(uTex, p2, 0);
                vec4 klhgG = textureGather(uTex, p2, 1);
                vec4 klhgB = textureGather(uTex, p2, 2);
                vec3 f = vec3(ijfeR.z, ijfeG.z, ijfeB.z);
                vec3 g = vec3(klhgR.w, klhgG.w, klhgB.w);
                vec3 j = vec3(ijfeR.y, ijfeG.y, ijfeB.y);
                vec3 k = vec3(klhgR.x, klhgG.x, klhgB.x);
                vec3 lo = min(min(f, g), min(j, k));
                vec3 hi = max(max(f, g), max(j, k));
                vec3 range = hi - lo;
                if (max(range.r, max(range.g, range.b)) < QUIET) {
                    fragColor = vec4(mix(mix(f, g, pp.x), mix(j, k, pp.x), pp.y), 1.0);
                    return;
                }

                highp vec2 p0 = (base + vec2(1.0, -1.0)) * uTexel;
                highp vec2 p3 = (base + vec2(1.0, 3.0)) * uTexel;
                vec4 bczzR = textureGather(uTex, p0, 0);
                vec4 bczzG = textureGather(uTex, p0, 1);
                vec4 bczzB = textureGather(uTex, p0, 2);
                vec4 zzonR = textureGather(uTex, p3, 0);
                vec4 zzonG = textureGather(uTex, p3, 1);
                vec4 zzonB = textureGather(uTex, p3, 2);

                vec4 bczzL = bczzB * 0.5 + (bczzR * 0.5 + bczzG);
                vec4 ijfeL = ijfeB * 0.5 + (ijfeR * 0.5 + ijfeG);
                vec4 klhgL = klhgB * 0.5 + (klhgR * 0.5 + klhgG);
                vec4 zzonL = zzonB * 0.5 + (zzonR * 0.5 + zzonG);
                float bL = bczzL.x, cL = bczzL.y;
                float iL = ijfeL.x, jL = ijfeL.y, fL = ijfeL.z, eL = ijfeL.w;
                float kL = klhgL.x, lL = klhgL.y, hL = klhgL.z, gL = klhgL.w;
                float oL = zzonL.z, nL = zzonL.w;

                vec2 dir = vec2(0.0);
                float len = 0.0;
                edge(dir, len, (1.0 - pp.x) * (1.0 - pp.y), bL, eL, fL, gL, jL);
                edge(dir, len, pp.x * (1.0 - pp.y), cL, fL, gL, hL, kL);
                edge(dir, len, (1.0 - pp.x) * pp.y, fL, iL, jL, kL, nL);
                edge(dir, len, pp.x * pp.y, gL, jL, kL, lL, oL);

                float dirR = dot(dir, dir);
                bool zro = dirR < 1.0 / 32768.0;
                dir.x = zro ? 1.0 : dir.x;
                dir *= zro ? 1.0 : inversesqrt(dirR);
                len *= 0.5;
                len *= len;
                float stretch = dot(dir, dir) / max(abs(dir.x), abs(dir.y));
                vec2 len2 = vec2(1.0 + (stretch - 1.0) * len, 1.0 - 0.5 * len);
                float lob = 0.5 - 0.29 * len;
                float clp = 1.0 / lob;

                vec3 sum = vec3(0.0);
                float total = 0.0;
                tap(sum, total, vec2(0.0, -1.0) - pp, dir, len2, lob, clp, vec3(bczzR.x, bczzG.x, bczzB.x)); // b
                tap(sum, total, vec2(1.0, -1.0) - pp, dir, len2, lob, clp, vec3(bczzR.y, bczzG.y, bczzB.y)); // c
                tap(sum, total, vec2(-1.0, 1.0) - pp, dir, len2, lob, clp, vec3(ijfeR.x, ijfeG.x, ijfeB.x)); // i
                tap(sum, total, vec2(0.0, 1.0) - pp, dir, len2, lob, clp, j);
                tap(sum, total, -pp, dir, len2, lob, clp, f);
                tap(sum, total, vec2(-1.0, 0.0) - pp, dir, len2, lob, clp, vec3(ijfeR.w, ijfeG.w, ijfeB.w)); // e
                tap(sum, total, vec2(1.0, 1.0) - pp, dir, len2, lob, clp, k);
                tap(sum, total, vec2(2.0, 1.0) - pp, dir, len2, lob, clp, vec3(klhgR.y, klhgG.y, klhgB.y)); // l
                tap(sum, total, vec2(2.0, 0.0) - pp, dir, len2, lob, clp, vec3(klhgR.z, klhgG.z, klhgB.z)); // h
                tap(sum, total, vec2(1.0, 0.0) - pp, dir, len2, lob, clp, g);
                tap(sum, total, vec2(1.0, 2.0) - pp, dir, len2, lob, clp, vec3(zzonR.z, zzonG.z, zzonB.z)); // o
                tap(sum, total, vec2(0.0, 2.0) - pp, dir, len2, lob, clp, vec3(zzonR.w, zzonG.w, zzonB.w)); // n
                fragColor = vec4(clamp(sum / total, lo, hi), 1.0);
            }
            """;

    static final String RCAS = """
            #version 310 es
            precision mediump float;
            precision highp int;
            precision mediump sampler2D;

            uniform sampler2D uTex;
            uniform float uSharp;   // 2^-pasos
            out vec4 fragColor;

            void main() {
                ivec2 p = ivec2(gl_FragCoord.xy);
                ivec2 last = textureSize(uTex, 0) - 1;
                vec3 b = texelFetch(uTex, ivec2(p.x, max(p.y - 1, 0)), 0).rgb;
                vec3 d = texelFetch(uTex, ivec2(max(p.x - 1, 0), p.y), 0).rgb;
                vec3 e = texelFetch(uTex, p, 0).rgb;
                vec3 f = texelFetch(uTex, ivec2(min(p.x + 1, last.x), p.y), 0).rgb;
                vec3 h = texelFetch(uTex, ivec2(p.x, min(p.y + 1, last.y)), 0).rgb;
                vec3 mn = min(min(b, d), min(f, h));
                vec3 mx = max(max(b, d), max(f, h));
                // Los topes evitan 0/0 en negro y blanco puros
                vec3 hitMin = min(mn, e) / max(4.0 * mx, vec3(1.0 / 255.0));
                vec3 hitMax = (1.0 - max(mx, e)) / min(4.0 * mn - 4.0, vec3(-1.0 / 255.0));
                vec3 lobes = max(-hitMin, hitMax);
                float lobe = clamp(max(lobes.r, max(lobes.g, lobes.b)), -0.1875, 0.0) * uSharp;
                fragColor = vec4((lobe * (b + d + f + h) + e) / (4.0 * lobe + 1.0), 1.0);
            }
            """;
}
