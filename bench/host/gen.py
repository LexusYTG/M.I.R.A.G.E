"""Genera el puente android.opengl.GLES30 -> libGLESv2 a partir de los usos del código."""
import re, os, pathlib
here = pathlib.Path(__file__).parent
app = here / '../../app/src/main/java/com/lexus/m/i/r/a/g/e'
src = ''.join((app / f).read_text() for f in ['Gl.java', 'SIFG.java', 'SIFG11.java', 'BenchPipeline.java'])
consts = sorted(set(re.findall(r'GLES30\.(GL_\w+)', src)))
header = open('/usr/include/GLES3/gl31.h').read() + open('/usr/include/GLES2/gl2ext.h').read()
val = dict(re.findall(r'#define (GL_\w+)\s+(0x[0-9A-Fa-f]+|\d+)', header))
# nombre: (retorno, parámetros Java, cuerpo C)
I = lambda n: ','.join(f'int a{i}' for i in range(n))
F = {}
def plain(name, types, ret='void'):
    F[name] = (ret, [(t, f'a{i}') for i, t in enumerate(types.split())], None)
for n, t in dict(glActiveTexture='int', glAttachShader='int int', glBindBuffer='int int', glBindFramebuffer='int int',
        glBindRenderbuffer='int int', glBindTexture='int int', glBlitFramebuffer='int '*10, glClear='int',
        glClearColor='float float float float', glClearDepthf='float', glCompileShader='int', glDepthFunc='int',
        glDisable='int', glEnable='int', glDrawArrays='int int int', glEndQuery='int', glBeginQuery='int int', glFlush='', glFinish='',
        glFramebufferRenderbuffer='int int int int', glFramebufferTexture2D='int int int int int', glGenerateMipmap='int',
        glLinkProgram='int', glRenderbufferStorage='int int int int', glTexParameteri='int int int',
        glTexStorage2D='int int int int int', glUniform1f='int float', glUniform1i='int int', glUniform2f='int float float', glUniform4f='int float float float float',
        glUseProgram='int', glViewport='int int int int').items():
    plain(n, t)
plain('glCheckFramebufferStatus', 'int', 'int'); plain('glCreateProgram', '', 'int'); plain('glCreateShader', 'int', 'int')
java, c = [], []
ctype = {'int': 'jint', 'float': 'jfloat', 'long': 'jlong', 'void': 'void'}
def fn(name, ret, params, body):
    java.append(f'    public static native {ret} {name}({", ".join(f"{t} {n}" for t, n in params)});')
    cj = {'String': 'jstring', 'int[]': 'jintArray', 'Buffer': 'jobject', 'java.nio.Buffer': 'jobject'}
    args = ''.join(f', {cj.get(t, ctype.get(t, t))} {n}' for t, n in params)
    rt = cj.get(ret, ctype.get(ret, ret))
    c.append(f'JNIEXPORT {rt} JNICALL Java_android_opengl_GLES30_{name}(JNIEnv *e, jclass k{args}) {{ {body} }}')
for n, (ret, params, _) in F.items():
    call = f'{n}({", ".join(p for _, p in params)});'
    fn(n, ret, params, ('return ' if ret != 'void' else '') + call)
P = lambda s: [tuple(x.split(':')) for x in s.split()]
for kind in ['Textures', 'Buffers', 'Framebuffers', 'Renderbuffers', 'Queries']:
    fn(f'glGen{kind}', 'void', P('int:n int[]:a int:o'), f'jint v[64]; glGen{kind}(n,(GLuint*)v); (*e)->SetIntArrayRegion(e,a,o,n,v);')
for kind in ['Textures', 'Framebuffers']:
    fn(f'glDelete{kind}', 'void', P('int:n int[]:a int:o'), f'jint v[64]; (*e)->GetIntArrayRegion(e,a,o,n,v); glDelete{kind}(n,(GLuint*)v);')
for n in ['glGetShaderiv', 'glGetProgramiv', 'glGetQueryObjectuiv']:
    fn(n, 'void', P('int:o int:p int[]:a int:i'), f'jint v=0; {n}(o,p,(void*)&v); (*e)->SetIntArrayRegion(e,a,i,1,&v);')
fn('glGetIntegerv', 'void', P('int:p int[]:a int:i'), 'jint v[4]={0}; glGetIntegerv(p,v); (*e)->SetIntArrayRegion(e,a,i,1,v);')
for n in ['Shader', 'Program']:
    fn(f'glGet{n}InfoLog', 'String', P('int:o'), f'char b[4096]={{0}}; glGet{n}InfoLog(o,4095,0,b); return (*e)->NewStringUTF(e,b);')
fn('glGetString', 'String', P('int:p'), 'return (*e)->NewStringUTF(e,(const char*)glGetString(p));')
fn('glGetUniformLocation', 'int', P('int:p String:s'), 'const char*n=(*e)->GetStringUTFChars(e,s,0); int r=glGetUniformLocation(p,n); (*e)->ReleaseStringUTFChars(e,s,n); return r;')
fn('glShaderSource', 'void', P('int:sh String:s'), 'const char*n=(*e)->GetStringUTFChars(e,s,0); glShaderSource(sh,1,&n,0); (*e)->ReleaseStringUTFChars(e,s,n);')
fn('glInvalidateFramebuffer', 'void', P('int:t int:n int[]:a int:o'), 'jint v[8]; (*e)->GetIntArrayRegion(e,a,o,n,v); glInvalidateFramebuffer(t,n,(GLenum*)v);')
fn('glBufferData', 'void', P('int:t int:s Buffer:d int:u'), 'glBufferData(t,s,d?(*e)->GetDirectBufferAddress(e,d):0,u);')
fn('glReadPixels', 'void', P('int:x int:y int:w int:h int:f int:t int:off'), 'glReadPixels(x,y,w,h,f,t,(void*)(intptr_t)off);')
fn('glFenceSync', 'long', P('int:c int:f'), 'return (jlong)(intptr_t)glFenceSync(c,f);')
fn('glDeleteSync', 'void', P('long:s'), 'glDeleteSync((GLsync)(intptr_t)s);')
fn('glClientWaitSync', 'int', P('long:s int:f long:t'), 'return glClientWaitSync((GLsync)(intptr_t)s,f,t);')
fn('glMapBufferRange', 'java.nio.Buffer', P('int:t int:o int:l int:a'), 'void*p=glMapBufferRange(t,o,l,a); return p?(*e)->NewDirectByteBuffer(e,p,l):0;')
fn('glUnmapBuffer', 'boolean', P('int:t'), 'return glUnmapBuffer(t);') if False else None
java.append('    public static native boolean glUnmapBuffer(int t);')
c.append('JNIEXPORT jboolean JNICALL Java_android_opengl_GLES30_glUnmapBuffer(JNIEnv *e, jclass k, jint t) { return glUnmapBuffer(t); }')
(here / 'android/opengl/GLES30.java').write_text('package android.opengl;\nimport java.nio.Buffer;\n/** Generado por gen.py: solo para el banco de pruebas. */\npublic final class GLES30 {\n'
    + ''.join(f'    public static final int {n} = {val[n]};\n' for n in consts) + '\n'.join(java) + '\n}\n')
(here / 'gles.c').write_text(open(here / 'egl.c.in').read() + '\n'.join(c) + '\n')
