# M.I.R.A.G.E

**Mobile Image Refinement And Game Enhancement.**

M.I.R.A.G.E es una aplicación de reescalado y generación de fotogramas
para juegos en Android.

## Qué hace

Se coloca entre el juego y la pantalla. El juego dibuja su imagen y
M.I.R.A.G.E la recibe, la procesa y muestra el resultado. No hace falta
modificar el juego ni tener su código.

- **Reescalado:** el juego puede renderizar a menor resolución y aun así
  verse a pantalla completa, con menos trabajo para la GPU.
- **Generación de fotogramas:** crea imágenes intermedias entre las que
  entrega el juego, para que el movimiento se vea más fluido.
- **Predicción (GFFP, opcional):** cuando el juego no llega al objetivo elegido (20, 30, 45 o 60 fps),
  adelanta los fotogramas que faltan. Pensado para juegos frenados por CPU, RAM o swap, con la GPU
  libre; si la GPU ya está al límite no tiene margen para ayudar.

## Para qué sirve

- Ganar fluidez en juegos limitados a pocos cuadros por segundo.
- Aliviar juegos demasiado pesados para el dispositivo.
- Elegir el equilibrio entre calidad de imagen y rendimiento.

## Qué esperar

El resultado depende del juego y del dispositivo. Procesar la imagen
también consume recursos y puede añadir algo de latencia o defectos
visuales. Conviene probar las opciones y quedarse con las que mejor se vean.

## Tecnologías

- **SIFG** (Smooth Interpolation and Frame Generation): algoritmo propio de generación de fotogramas.
  Se puede elegir 1.0 o Mini (la 1.0 analizando en chico). Aparte hay una mezcla simple de dos frames, que no es SIFG.
  El banco de pruebas está en [bench](bench/README.md).
- **GFFP:** algoritmo propio de predicción de fotogramas futuros. Saca el movimiento de las imágenes
  (el dedo es solo una pista) y aprende cada juego comparando lo que predijo con el fotograma que llega.
  Mientras aprende por primera vez muestra mezcla simple; después guarda un perfil por juego. Predice
  hasta medio segundo sin fotogramas reales. Si hay SIFG, interpola por encima.
- **AMD FidelityFX Super Resolution (FSR):** reescalado de imagen, portado a media precisión para GPU Mali.

## Cómo se usa

1. Instala la aplicación y ábrela.
2. Concede lo que te pida, siguiendo sus indicaciones.
3. Elige un juego.
4. Ajusta las opciones a tu gusto e inícialo.

## Licencia

Software libre bajo la [GNU GPL versión 3](LICENSE).
Los componentes de terceros conservan sus propias licencias: ver
[THIRD_PARTY_NOTICE.md](THIRD_PARTY_NOTICE.md).
