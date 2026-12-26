# Banco de pruebas de SIFG

Corre en la PC el Java y los shaders reales de `app/` sobre Mesa (GPU por software).
Mide calidad, no rendimiento. Necesita JDK 17+, gcc, python3 con numpy y Pillow,
y Mesa con EGL y GLES 3.1.

    host/run.sh                 # compila
    ./bench.py                  # escenas sintéticas: mezcla, 1.0 y 1.1
    ./bench.py --clip carpeta   # grabación a 60 fps: usa uno de cada dos frames
    java -Djava.library.path=out -cp out com.lexus.m.i.r.a.g.e.Tests   # ritmo, regulador, GL
