#!/bin/sh
# Compila el banco (solo si hace falta un JDK, gcc y Mesa con EGL/GLES). Uso: run.sh  ->  luego bench.py
set -e
cd "$(dirname "$0")"
python3 gen.py
J=$(dirname "$(dirname "$(readlink -f "$(which javac)")")")
APP=../../app/src/main/java/com/lexus/m/i/r/a/g/e
mkdir -p ../out
javac -d ../out android/opengl/GLES30.java com/lexus/m/i/r/a/g/e/Bench.java com/lexus/m/i/r/a/g/e/Tests.java \
    $APP/Gl.java $APP/SIFG.java $APP/SIFG11.java $APP/Generator.java $APP/Hint.java $APP/Budget.java $APP/Pacer.java $APP/Fsr.java $APP/BenchPipeline.java
gcc -shared -fPIC -O1 -I"$J/include" -I"$J/include/linux" gles.c -o ../out/libsifgbench.so -lEGL -lGLESv2
