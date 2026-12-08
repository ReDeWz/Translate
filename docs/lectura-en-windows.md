# Probar y diagnosticar la cortina de lectura en Windows

Cierra la instancia anterior y usa `Abrir-Translator-PC.cmd`: cada lanzamiento usa una copia del runtime. Activa el escaneo automático, elige **Español → English** y sube y baja la cortina sobre un bocadillo. El trazo de la viñeta y el texto del lado original deben seguir visibles. En una página con cabecera fija, haz scroll sin mover la cortina: el cuerpo debe acompañar al contenido, no arrastrar la cabecera.

## Capturar lo que ves con Recortes de Windows

1. Con la traducción visible y la página quieta, pulsa **Alt + Mayús + P**. También puedes pulsar **Preparar recorte de Windows** en el panel.
2. Pulsa **Win + Mayús + S** y selecciona la zona. La traducción, la línea y la barra son visibles para la captura. El OCR queda en pausa para no releer la propia cortina. Durante esta ventana, otros grabadores también pueden verla.
3. Pulsa **Alt + Mayús + P** otra vez para volver a leer, o espera **30 segundos**. La aplicación vuelve a excluir la cortina antes de reanudar el OCR. Fuera de este modo, las capturas normales siguen mostrando el original.

**Color:** ya no se impone una sola tinta a toda una línea. El color de un enlace se conserva cuando su texto sigue apareciendo tal cual en la traducción; las palabras que cambian usan la tinta dominante del bloque. El color se elige entre los píxeles de tinta observados, no entre los del suavizado ni a partir del color de fondo. En la captura aportada se verificaron el enlace `#2C67C5` y el texto adyacente `#FFFFFF`. Un texto sobre ilustraciones o degradados sigue sujeto a la protección de imagen; no se promete recuperar un color que los píxeles no contienen.

## Grabar lo que ves

1. Con la cortina activa, pulsa **Alt + Mayús + G** o **Grabar lo que veo** en el panel. Puedes hacer scroll: los fotogramas muestran el monitor activo con la traducción, la línea y la barra tal como las ves. El OCR y el seguimiento siguen funcionando; la cortina sigue excluida de las capturas externas.
2. Pulsa el mismo atajo o **Detener grabación** para parar. La grabación toma hasta **5 fotogramas por segundo** y termina a los **90 segundos**, o antes si desactivas la cortina, cambias de monitor o cierras la aplicación. Necesitas al menos **1 GB libre** para empezar. Si la escritura se retrasa, se descartan los fotogramas nuevos en vez de bloquear la captura.
3. Pulsa **Abrir carpeta de grabación**. En `%LOCALAPPDATA%\CurtainTranslator\recordings\<yyyyMMdd-HHmmss>` encontrarás los JPEG numerados, `frames.csv` con los tiempos y descartes y `session.json` con los ajustes iniciales, los totales y el motivo de finalización.

Si el seguimiento ya comprobó que la página cambió y la cortina aún no se ha actualizado, se omite el fotograma para no guardar traducciones obsoletas; un sondeo que todavía no se ha procesado no basta. `skippedStale` cuenta estas omisiones por separado; una fila final sin índice puede indicar que hubo más después del último JPEG.

Los fotogramas contienen toda la pantalla del monitor seleccionado y **solo se guardan en tu equipo: no se suben**. Para hacer visible la cortina en **Recortes de Windows**, sigue usando **Alt + Mayús + P**; ese modo termina cualquier grabación en curso y pausa el OCR.

## Qué se puede esperar

- La aplicación trabaja con píxeles, también sobre imágenes y lectores sin HTML. No tiene acceso al CSS ni a la fuente original. Compara la forma de una palabra con familias locales en estilo normal, condensado, negrita o cursiva; no deduce el peso por el tamaño del texto.
- Traduce el bloque que agrupa el OCR y ajusta la frase al ancho de cada renglón. Si no cabe entera a un tamaño legible, se conserva el original. No se pinta el rectángulo completo del párrafo ni el hueco entre renglones.
- Si el fondo no es suficientemente uniforme o sus colores no parecen papel y tinta, deja el bloque original visible. No es un detector semántico de imágenes: una portada con un rótulo sobre papel uniforme se puede traducir. Un texto que el OCR ni siquiera detectó no entra en los contadores.
- Un sondeo breve compara la página con el fotograma del OCR. Cada bloque debe coincidir en su posición fija o desplazada antes de pintarse. Si no hay coincidencia, se oculta hasta el siguiente resultado, también cuando hay una respuesta tardía. Con el escaneo automático desactivado hay que volver a escanear manualmente.
- Una traducción ya conocida se puede mostrar antes de que termine el resto del lote. La caché de dibujo está limitada a 2 millones de píxeles y 180 entradas. Solo reutiliza una máscara si coincide el texto traducido, la geometría relativa y la huella del papel y las letras. Un nombre que el motor devuelve idéntico no se considera un fallo. Una respuesta ausente sí: se reintenta con espera creciente (1–15 s si la página no cambia).

## Cambios del 07-12-2026 (realtime v4, fases 0 y 1)

- **Registro de sesión.** Cada ejecución escribe su propio fichero, con hora en milisegundos, hilo, sesión y escaneo; los detalles están en «Leer los registros».
- **Ayudante de OCR sin fallos mudos.** Si el ayudante no arranca, falta el paquete de idioma, la memoria compartida no está disponible o un fotograma llega mal formado, el registro anota un código fijo en lugar de un mensaje. Un encabezado de fotograma mal formado ya no cierra el ayudante: responde con un error y sigue leyendo. Su salida de errores y su código de salida quedan anotados cuando termina. El ayudante reutiliza el mapa de bits y los búferes entre fotogramas: en la referencia de 136 fotogramas la conversión baja de 12,9 a 9,3 ms (p50) y de 42,1 a 20,4 ms (p95), con el mismo reconocimiento en todos los tamaños de letra.
- **Cámara de franjas más rápida.** Mientras la cortina funciona, se pide al sistema un temporizador de 1 ms (Windows usa 15,6 ms por defecto) y el gancho de la rueda del ratón despierta la cámara en lugar de esperar al siguiente sondeo. En la prueba en vivo, una pasada de franjas bajó de ~46 ms a ~17 ms.
- **Traducción que no se atasca.** Cada fallo del motor tiene un tipo: clave no válida (`AUTH`), cuota agotada (`QUOTA`) o modelo de Ollama no instalado (`MISSING_MODEL`) son definitivos y no se reintentan sin fin; demasiadas peticiones (`THROTTLED`), error del servidor, respuesta ilegible o fallo de red se reintentan. Cuando la vista cambia, las peticiones de la vista anterior dejan libre su hueco (sus respuestas tardías se siguen guardando en la caché) y, al sustituir una vista por otra, el primer lote lleva solo las 8 frases más cercanas a la cortina. Fast Web corta una petición a los 2,5 s y, si la principal tarda más de 800 ms, lanza una de respaldo y se queda con la primera que responda. La caché de traducciones del disco empieza a cargarse antes y una frase espera como mucho 300 ms a que termine.
- **Tipografía preparada de antemano.** Al abrir la cortina se dibujan en segundo plano las formas de letras, cifras, acentos y signos de las familias candidatas, y la familia de cada página nueva se vota en cuanto llega el OCR, mientras se espera la traducción. En las 34 páginas de referencia, el voto de una página nueva pasaba de 40 ms de mediana (hasta 316 ms) a 21 ms (como mucho 55 ms), y ya solo puede retrasar el primer pintado cuando la traducción sale de la caché antes de que termine el voto. La familia elegida es la misma que antes en todas las páginas.
- **La traducción no parpadea por un sondeo pendiente.** Antes, un sondeo recién capturado que difería de la imagen traducida (un cursor que parpadea, una animación, un scroll aún sin analizar) borraba la cortina hasta el siguiente OCR, aunque el seguimiento todavía no lo hubiera mirado. Ahora la pintura se compara con el último sondeo que el seguimiento ya procesó, es decir, cuando ya decidió qué mostrar para él; mientras analiza el movimiento, la pintura sigue comparándose con el anterior. Una vez procesado, el seguimiento del scroll y los conflictos sobre las líneas visibles deciden igual que antes. `tracking` anota cuánto esperó cada sondeo a que el seguimiento lo tomara (`processLagMsAvg`, `processLagMsMax`). Con hilos reales y capturas de 2560 × 1440 cada 45 ms, esa espera es de ~0,1–0,2 ms (p50; máximo por debajo de 2 ms) y el análisis termina ~4–6 ms después de ofrecer el sondeo (p50; p95 hasta 17 ms con la CPU ocupada por el OCR). Comprobando la pintura cada 16 ms durante un scroll o un vídeo, las comprobaciones que habrían borrado la cortina bajaron de 18–33 a 0–4 de cada ~530.
- **El OCR ya no espera sin motivo.** Antes, cualquier cambio que no fuera un scroll verificado esperaba hasta 350 ms después del inicio del OCR anterior, aunque ese OCR ya hubiera terminado. Ahora un cambio que llega con la página quieta (al menos 135 ms sin cambios: una tecla, un clic) se lee en cuanto el OCR está libre. Mientras la página no para de cambiar (vídeo, carrusel, animación) se sigue leyendo como mucho una vez cada 350 ms y, además, nunca dos veces seguidas: tras un OCR de *d* ms se esperan al menos *d*/4 ms, así que el OCR ocupa como mucho el 80 % del tiempo. En cuanto la página lleva 135 ms quieta, su último cambio se lee sin esperar a los 350 ms. `recognition` anota `paceWaitMs`: lo que esperó un OCR libre por este ritmo. En una reproducción determinista (sondeos cada 45 ms, OCR de 40–425 ms), una tecla cada 180 ms dejó de esperar (antes, 8 esperas de hasta 170 ms en 10 lecturas); el final de una transición de 225 ms espera como mucho 135 ms (antes, hasta 200 ms); un vídeo con OCR de 425 ms deja de leerse sin pausa (ocupación del 100 % al 83 %).
- **Una sola comparación por par de capturas.** Comparar dos capturas completas de 2560 × 1440 cuesta ~2,1 ms (p50; ~0,9 ms si difieren a media pantalla). El seguimiento, un resultado de OCR que llega tarde y la comprobación de la pintura en el hilo de Swing comparten ahora el veredicto de cada par: en una reproducción con tres comprobaciones de pintura por sondeo, se pasó de 2 comparaciones por sondeo a 1, y la pintura ya no compara nada en el hilo de Swing. El seguimiento y el número de OCR no cambian.
- **Un número por escaneo en el registro.** Cada sondeo que procesa el seguimiento es un escaneo con su propio número. Su seguimiento, el OCR que lanza (`recognition`, `ocr_filter`, `ocr_stages`, `ocr_scale`), la maqueta de sus líneas, la consulta a la caché (`cache_lookup`), lo que se muestra (`scan`) y los primeros píxeles dibujados (`first_paint`, `motion_paint`) llevan `scan=<número>`. Si el sondeo lanza un OCR, ese número es también el `id=` de su `recognition`, `scan` y `first_paint`; un resultado que se muestra más tarde, con un sondeo posterior, lleva el `scan=` de ese sondeo. Para seguir un escaneo: `Select-String ' scan=42 '`. No llevan `scan=`: `provider_batch` y los errores del motor (un lote sirve a varios escaneos), los movimientos que solo vio la cámara de franjas (`motion_onset`, `motion_paint` sin sondeo) y los registros de la cámara de franjas.
- **Errores de Windows con su código.** Las llamadas a Windows de la ventana superpuesta, los atajos y el gancho del ratón anotan el código de `GetLastError`. Un atajo que otra aplicación ya usa queda anotado y la app sabe cuál falta.
- **Estado en el panel y arranques en caliente.** La tarjeta «Estado» muestra el OCR de Windows (listo con su idioma, o el fallo y desde qué hora), el motor de traducción elegido (sin errores, reintentando o detenido, con el motivo: clave, cuota, modelo de Ollama, red…) y los atajos que Windows no aceptó, sin textos, traducciones, claves ni rutas; un motor detenido vuelve a intentarlo al abrir la cortina, con «Escanear ya» o Alt+Mayús+R y al cambiar la clave o el modelo. Con el panel ya visible, la caché de traducciones, las formas de letras y el OCR se preparan en segundo plano, y al abrir la cortina se abre la conexión del motor.
- **Panel de depuración y vigilante de bloqueos.** `Alt+Shift+D` abre y cierra una ventana pequeña, siempre encima y fuera de la captura de pantalla, que se actualiza 4 veces por segundo mientras está visible: p50, p95 y máximo de cada etapa (OCR, reconocimiento, primer pintado, lotes del motor), la cola y los descartes del registro, la cola de traducción y los carriles ocupados de cada motor, el estado del ayudante de OCR y de cada motor, los atajos que faltan y los últimos errores (solo sus campos, nunca textos). Desde ella se cambia el nivel del registro sin reiniciar. Un vigilante, que mira cada 20 ms, anota cuándo la interfaz deja de responder 100 ms o más (`edt_stall`, con las funciones propias donde estaba parada; seguro a partir de unos 120 ms, o 130 ms si Windows estira la espera a su tic de 15,6 ms) y cuándo el OCR o el coordinador pasan más de 3 s con un mismo trabajo (`stall`, una sola línea por componente aunque haya pasos anidados): una línea al detectarlo y otra al terminar, con la duración total. Si el equipo se suspende o se detiene en el depurador, lo que estaba en marcha se vuelve a cronometrar desde que despierta, sin falsos bloqueos. Si Windows no deja excluir el panel de la captura, se anota `debug_panel captureExcluded=false` (el OCR podría leerlo). Si muere el hilo que escribe el registro, el vigilante lo dice por la salida de errores.

Datos nuevos en el registro:

| Evento | Qué mide |
|---|---|
| `ocr_failure` | `code`: `HELPER_MISSING`, `NO_LANGUAGE_PACK`, `PROTOCOL_MISMATCH`, `STARTUP_FAILED`, `STARTUP_TIMEOUT`, `REQUEST_TIMEOUT`, `HELPER_EXITED`, `BAD_HEADER`, `BAD_HEADER_FATAL`, `RECOGNITION_ERROR`, `MAP_UNAVAILABLE`, `LANGUAGE_FAILED`, `INPUT_UNREADABLE` o `HELPER_FATAL`; `stage`: `startup`, `request` o `frame`. Sustituye a `ocr_helper_error` y a los errores `ocr_worker_timeout` y `ocr_worker_io` |
| `ocr_helper_exit` | `code` (código de salida, `alive` o `unknown`), `reason`, `stderrLines` y `stderrTypes` (solo tipos, nunca el texto) |
| `ocr_map_unavailable` | `side` (`client` o `helper`) y `winError`; el fotograma sigue por la tubería |
| `ocr_lock_timeout` | `waitedMs`: espera hasta que otro fotograma soltó el ayudante |
| `ocr_warmup` | `ms` y `ok`: arranque del ayudante sin fotograma |
| `ocr_scale` | nuevo campo `regionsComplete`: `false` si alguna relectura a 2× falló |
| `provider_error` | `engine`, `kind` (`AUTH`, `QUOTA`, `THROTTLED`, `SERVER`, `PARSE`, `NETWORK`, `MISSING_MODEL`), `status` (código HTTP o `none`), `endpoint` (`primary` o `backup`), `attempt`, `ms`. Sustituye a `provider_http` |
| `provider_hedge` | `engine`, `winner` (`primary`, `backup` o `none`) y `ms` de una petición con respaldo |
| `provider_warmup` | `engine`, `ms` y `ok`: conexión preparada al abrir la cortina |
| `provider_health` | `engine`, `state` (`ok`, `degraded` o `failed`) y `kind`; `provider_health_reset` al cambiar de clave o modelo |
| `provider_models` | `ok` y `count` (o `kind` y `status`) al pedir la lista de modelos de Ollama |
| `translation_lane_released` | una petición de una vista anterior dejó libre su hueco; `provider_batch` lleva `released=1` |
| `translation_disk_cache_load` | `entries`, `bytes`, `ms` y `ok` de la carga de la caché del disco |
| `translation_disk_cache_reset` | `reason` (`size`, `format`, `count`, `row`, `checksum`, `truncated`, `read_error`): la caché del disco se descartó |
| `translation_disk_cache_write_failed` | `type`: no se pudo guardar la caché |
| `tracking` | `processLagMsAvg` y `processLagMsMax`: espera media y máxima de un sondeo entre que se ofrece y que el seguimiento lo toma |
| `recognition` | `paceWaitMs`: lo que esperó un OCR libre por el ritmo de lectura |
| `scan=` | número del escaneo (sondeo procesado) al que pertenece el registro |
| `timer_resolution` | `periodMs` y `applied`: temporizador de 1 ms pedido y concedido |
| `win32_error` | `call` (nombre de la llamada) y `code` (`GetLastError`) |
| `hotkey_unavailable` | `key` y `code`: atajo que no se pudo registrar |
| `hotkey_loop_ended` | `code`: el bucle de atajos terminó |
| `scroll_hook` | `available=false` si no se pudo instalar el gancho; `alive=false silentMs=<n>` si deja de recibir eventos |
| `log_writer_error` | `type`: fallo inesperado del hilo que escribe el registro; se pierde como mucho la tanda que tenía entre manos y el hilo sigue |
| `log_writer_died` | `type`: error grave que terminó el hilo del registro; se escribe una sola vez en la salida de errores |
| `log_writer_dead` | el vigilante vio muerto el hilo del registro; se escribe una sola vez en la salida de errores |
| `stall_watchdog` | `state`: `started` o `stopped` |
| `edt_stall` | `ms` (bloqueo de la interfaz hasta detectarlo, desde 100 ms) y `at` (hasta 5 funciones propias del hilo de la interfaz en ese momento, nunca mensajes; `none` si el bloqueo ya había terminado al detectarlo, y entonces le sigue a la vez su `edt_stall_end`) |
| `edt_stall_end` | `ms`: duración total de ese bloqueo de la interfaz |
| `stall` | `component` (`ocr` o `coordinator`) y `ms`: un trabajo lleva abierto más de su límite (3 s); una línea por componente, la de su trabajo más antiguo |
| `stall_end` | `component` y `ms`: duración total de ese trabajo |
| `debug_panel` | `captureExcluded`: si Windows excluyó el panel de depuración de la captura; con `false` el OCR podría leerlo |

## Cambios del 03-12-2026 (realtime v3, fase 0 y 1)

- **OCR por memoria compartida (protocolo 4).** Los fotogramas llegan al ayudante de OCR por memoria compartida; si no está disponible, se usa la tubería de antes. La ampliación ya no es fija: la decide el texto de lectura del fotograma anterior (líneas de 12 caracteres o más; el cuartil inferior de sus alturas, ponderado por caracteres): ≥ 20 px: 1×; 14–20 px: 1,5×; menos: 2×. Unas pocas etiquetas pequeñas (horas, contadores, botones) ya no amplían toda la página: las líneas por debajo de la altura cómoda de esa escala (20 px a 1×, 14 px a 1,5×) se vuelven a leer a 2× en una segunda pasada, recortadas con al menos una altura de línea de margen y apiladas en una sola imagen; sus palabras sustituyen a las de la primera pasada con las cajas exactas. `ocr_scale` anota la escala, `readingPx`, `regions` y `regionMs`. Una página solo con texto grande se lee a 1×: en la referencia sintética de 2560 × 1440 el OCR completo tarda ~155 ms (p50) frente a ~299 ms antes, con las mismas 837 palabras.
- **Letra pequeña sin pérdidas.** En `benchReading` (semilla 20261203), ningún fotograma de las páginas con tamaños de 11 a 60 px se lee ya entero a 2× (45 a 1× y 75 a 1,5×, con una mediana de 3 regiones ampliadas); antes eran 24, 78 y 18. Se reconocen tantas palabras como antes (96,8 %; 92,6 % del texto de 11–16 px). En la familia nueva de lectura con etiquetas, 14 de 16 fotogramas siguen a 2× porque su texto de 13 px lo necesita, y las etiquetas de 9–10 px se reconocen igual o algo mejor (64,2 % frente a 63,9 %). Con el equipo cargado, el tiempo absoluto no es comparable con los ~306 ms medidos antes de esta corrección; medido fotograma a fotograma frente a la política anterior (1,5× fija) en la misma sesión, el OCR tarda 489 ms p50 frente a 616 ms en el conjunto, 467 frente a 496 ms en las páginas y 1149 frente a 886 ms en la familia de lectura (2× por su texto de 13 px).
- **Arranque del OCR.** El arranque del ayudante (proceso, saludo, motor e idioma) tiene su propio margen de 20 s desde que se lanza; el plazo de 5 s de cada fotograma empieza cuando el ayudante está listo. Antes compartían un único plazo de 5 s: si el arranque era lento al abrir la cortina, el plazo vencía, se mataba el ayudante a medio arrancar y el siguiente intento volvía a empezar de cero (en la prueba en vivo, dos `ocr_worker_timeout` y unos 10 s sin OCR). `ocr_helper_start` anota `spawnMs` y `greetingMs`, y `ocr_language` su duración (`ms`).
- **Ritmo del OCR.** La primera lectura y un scroll verificado lanzan el OCR al momento. Los demás cambios (un vídeo, un indicador que parpadea) se leen como mucho una vez cada 350 ms, siempre con el fotograma más reciente. Con la página quieta, la comprobación completa sigue siendo cada ~0,9 s; un scroll o un cambio sobre el texto la adelanta. Las filas que descubre el scroll solo se leen por separado si coinciden con una lectura completa anterior de esa página (cajas a ±2 px); si no, se repite el OCR completo.
- **Franjas de scroll.** Reutilizan sus superficies de captura, y la rueda del ratón o las teclas de desplazamiento aceleran el sondeo. En este equipo una tanda sigue costando ~11–13 ms (p50); CAPTUREBLT sigue activado.
- **Caché de traducciones en disco**, en `%LOCALAPPDATA%\CurtainTranslator\cache`: se consulta antes de pedir una frase al motor.
- **Traducción por adelantado del resto de la pantalla.** Usa como mucho una petición a la vez por motor (FastWeb y DeepL), de 10 textos como máximo, y solo cuando no espera ningún texto visible. Las peticiones del texto visible llevan solo texto visible y mantienen la ventana de 25 ms; si todos los carriles están ocupados, se cancela la petición por adelantado más reciente, sus textos vuelven a la cola y no se guarda nada de su respuesta. En la prueba en vivo, lotes de 25 textos por adelantado ocupaban los 3 carriles de FastWeb y el texto visible esperaba hasta 1,8 s. `provider_batch` anota `tail` y `preempted`.
- **Registro:** `paint_cost` resume cada 5 s el coste de pintar la cortina (`paintMsP50`, `paintMsMax`, `areaPx`, `count`).

**Banco de lectura.** Desde la raíz del proyecto:

```powershell
.\gradlew.bat --offline :desktopApp:benchReading
.\gradlew.bat --offline :desktopApp:benchReading --args="D:\ruta\absoluta\salida 20261203"
```

Sin argumentos escribe en `desktopApp\build\bench\<fecha>` con la semilla 20261203; con la misma semilla el corpus es el mismo. Usa solo el OCR de Windows, sin red: 30 páginas con 14 familias, 5 fondos y desplazamientos de 0, 40, 120 y 300 px, más 4 páginas de lectura con etiquetas (publicaciones con texto de 13–16 px y etiquetas de 9–10 px, fondo claro y oscuro, en español e inglés): 136 fotogramas, unos tres minutos aquí. `frames.csv` guarda cada fotograma (con la escala y las regiones ampliadas) y `summary.json` los tiempos por etapa (p50/p95), las palabras reconocidas (también de 9–<11 px), el error de las cajas, la fidelidad tipográfica (familia, estilo e IoU al volver a dibujar la palabra) y, en `byLayout`, el reparto de escalas y de regiones por tipo de página. Un tercer argumento fija la escala (por ejemplo `1.5`, la política anterior) para tener una referencia en la misma sesión; `ScalePolicyTiming` (clase de pruebas `qa`) compara la escala adaptable con una fija fotograma a fotograma.

Las sondas `tools\spikes\UiaProbe` y `tools\spikes\WgcProbe` se compilan con su `build.cmd` (instrucciones en su README). En este equipo, WgcProbe copió un fotograma completo de 2560 × 1440 en ~3,4 ms (p50); su prueba de exclusión de captura quedó sin veredicto.

## Cambios del 01-12-2026

- **Listas y párrafos con estilos mezclados se traducen.** Un bloque con viñeta, etiqueta en negrita, enlace o código sobre fondo liso ya no se queda en el original. El estilo base es el que ocupa más texto; una etiqueta inicial como «Primer intento:» conserva su negrita en la etiqueta traducida.
- **Misma letra en toda la página.** Se elige una sola familia por página (con preferencia por Segoe UI si encaja casi igual) y todas las líneas de un bloque tienen el mismo tamaño. Una línea extra solo se usa, al mismo tamaño, si debajo hay fondo libre; si no, el bloque entero se reduce por igual.
- **Iconos y puntos de estado se respetan.** Un punto de color dentro de una línea no se borra como si fuera texto.
- **Scroll más ligero.** Las franjas que detectan el scroll se capturan con GDI, sin esperar a las capturas completas. Con la página quieta, la captura completa baja a una comprobación cada ~0,9 s; un scroll o un cambio sobre el texto traducido la despierta al momento. El OCR corre con prioridad «por encima de lo normal».
- **Registro:** `patch_rejected` añade `reason`, `lines`, `chars`, `inks`, `paperShare` y `rimFlat` (sin texto). `tracking` añade `stripCaptureMs` y la cadencia real de las franjas.

## Cambios del 30-11-2026 (realtime v2)

- **Scroll sin esperar al traductor.** Un bloque ya traducido sigue al texto en cuanto se verifica el desplazamiento, sin repetir el OCR ni la traducción. El texto que aparece al hacer scroll se reconoce enseguida, aunque el traductor siga respondiendo a un lote anterior. Una respuesta tardía de otra página, otro par de idiomas, otro motor o modelo, u otro monitor nunca se pinta.
- **Prioridad junto a la cortina.** Primero se traduce lo que está en el lado traducido, de más cerca a más lejos de la línea. Después, una franja del lado original pegada a la cortina, para que al moverla o al hacer scroll el texto ya esté listo. Un mismo texto pedido dos veces genera una sola petición.
- **Nada se queda sin traducir para siempre.** Si una línea pierde su parche (un foco, un tooltip o un cursor sobre una etiqueta), se vuelve a preparar. Si el motor no devuelve una frase, solo esa frase espera y se reintenta; el resto sigue. Una frase sin respuesta nunca se guarda en la caché como si fuera traducción.
- **Traducción por bloques.** Un enlace, una palabra en negrita o un fragmento de código ya no parten la frase en varias peticiones. El traductor recibe el texto completo del bloque OCR. Las etiquetas cortas de un formulario reconocido se siguen resolviendo localmente.
- **Texto continuo.** Las palabras traducidas saltan de línea en los espacios, según el ancho de cada renglón original. Todo el bloque usa el mismo tamaño: primero se estrecha la letra hasta el 80 % de su ancho y, solo si hace falta, se reduce el tamaño de todo el texto. No se añaden puntos suspensivos. Los números, nombres o enlaces que se conservan literalmente pueden mantener su estilo; no se asigna la negrita a una palabra distinta solo porque ocupa el mismo lugar.
- **Todo el bloque o nada.** Sobre un fondo uniforme (oscuro o claro), se cubre el texto original dentro de cada renglón, incluido el fondo de los fragmentos de código. Si el fondo no es uniforme, solo se usa la máscara de tinta cuando todos los renglones son seguros. Si alguno falla o la traducción no cabe, se deja el bloque entero en el idioma original. El espacio entre renglones y el dibujo que queda fuera no se tocan.
- **OCR más directo.** Los fotogramas viajan al OCR como píxeles BGRA (protocolo 3), sin construir un BMP. Si el ayudante se cuelga, se sustituye a los 5 segundos sin bloquear el cierre.
- Los cambios que el scroll no explica (vídeo, GIF, cursor que parpadea) lanzan como mucho un OCR completo cada 350 ms.

Datos nuevos en el registro:

| Evento | Qué mide |
|---|---|
| `ocr_stages` | `packMs`, `receiveMs`, `convertMs`, `scaleMs`, `recognizeMs`: cada etapa del OCR por separado |
| `first_paint` | `firstPaintMs`: desde el inicio del escaneo hasta el primer píxel traducido dibujado |
| `motion_paint` | `motionToPaintMs`: desde el scroll detectado hasta que el texto movido se dibuja |
| `provider_batch` | `requested`, `missing`, `providerMs` de cada lote del motor |
| `error stage=...` | etapa y tipo de excepción; el bucle sigue funcionando |

Referencia sintética (página de 2560 × 1440 llena de texto, OCR `en-GB`): empaquetado ~7 ms, envío ~14 ms, conversión ~26 ms, **ampliación ~107 ms** y **reconocimiento ~390 ms**. La ampliación 1,5× es hoy la parte cara que no es el propio OCR. Las mediciones de las secciones siguientes son anteriores a estos cambios.

## Leer los registros

Cada ejecución de la app escribe **un fichero propio** en `%LOCALAPPDATA%\CurtainTranslator\logs` (si esa variable no existe, en la carpeta temporal de Java). El nombre lleva la hora de inicio y el número de proceso: `reading-<aaaaMMdd-HHmmss>-<pid>.log`. Si el fichero llega a unos 20 MB, la sesión sigue en `reading-<…>-<pid>.2.log`, `.3.log`, etc. Solo se conservan las sesiones más recientes, como mucho 20 ficheros y 100 MB en total: los más antiguos se borran al abrir uno nuevo. Los `reading-0.log`, `reading-1.log` y `reading-2.log` de versiones anteriores no se tocan; se pueden borrar a mano.

Para seguir la sesión actual en PowerShell, también si el lanzador abrió la app sin consola:

```powershell
$log = Get-ChildItem "$env:LOCALAPPDATA\CurtainTranslator\logs\reading-*.log" | Sort-Object LastWriteTime | Select-Object -Last 1
Get-Content $log.FullName -Tail 30 -Wait
```

Para ver solo errores y avisos: `Get-Content $log.FullName -Wait | Select-String ' (ERROR|WARN) '`.

Cada registro ocupa **una sola línea**:

```text
2026-12-07T20:15:03.123+01:00 INFO thread=DefaultDispatcher-worker-3 session=k3f9 scan=42 event=ocr_stages recognizeMs=301.2 ...
```

- Hora local ISO-8601 con milisegundos y diferencia con UTC.
- Nivel: `ERROR`, `WARN`, `INFO`, `DEBUG` o `TRACE`.
- `thread=`: hilo que emitió el registro; los espacios del nombre se cambian por `_`.
- `session=`: identificador corto de esta ejecución.
- `scan=`: solo si el registro pertenece a un escaneo identificado: el número del sondeo que procesa el seguimiento, que también llevan el OCR, la maqueta y la pintura que ese sondeo lanza.
- Después, los campos `clave=valor` del evento, empezando por `event=`. Un salto de línea dentro de un campo se escribe como espacio.

La primera línea de cada sesión es `event=session_start`, con `pid`, versión de Java, sistema operativo, arquitectura y nivel de registro, sin rutas.

**Niveles.** Por defecto se escribe `INFO` y lo más grave (`WARN`, `ERROR`). Para arrancar con más detalle, define la propiedad `curtain.log.level` (`debug` o `trace`) antes de abrir la app desde la misma ventana de PowerShell:

```powershell
$env:JAVA_TOOL_OPTIONS = '-Dcurtain.log.level=debug'
.\Abrir-Translator-PC.cmd
```

La variable solo afecta a esa ventana; para volver a `INFO`, ejecuta `Remove-Item Env:JAVA_TOOL_OPTIONS` y reinicia la app. Un valor desconocido deja `INFO`. Cada cambio de nivel con la app en marcha queda escrito como `event=log_level level=<nivel>`. `-Dcurtain.log.dir=<carpeta>` cambia la carpeta de los registros. Las pruebas (`:desktopApp:test`), `benchReading` y `replayReading` escriben siempre en `desktopApp\build\logs\test`, `…\bench` y `…\replay`, nunca en los registros del usuario.

**Escritura sin esperas.** La app nunca espera al disco: los registros pasan por una cola de 8.192 entradas que vacía un hilo propio (`curtain-log-writer`); el fichero se vuelca cuando la cola se vacía y, con actividad continua, al menos cada 250 ms. Si la cola se llena, los registros sobrantes se descartan y, en cuanto hay sitio, aparece `event=log_dropped count=<descartados>`. Al cerrar la app se escriben los pendientes, con una espera máxima de 1 s. Si la carpeta no se puede abrir, el registro sigue por la salida de errores y en memoria, y anota `event=log_open_failed type=<excepción>`; un fallo de escritura posterior anota `event=log_write_failed`. `event=log_continued part=<n>` abre cada fichero de continuación.

**Errores.** Un error se escribe como `event=error stage=<etapa> type=<excepción> at=<marcos> cause=<excepción de la causa o none>`. `at=` lista hasta cinco marcos del propio código (`Clase.método:línea`, del más interno al más externo, separados por `<`); nunca se escribe el mensaje de la excepción. Algunos errores y avisos (`event=warn`) llevan además `reason=<código>`. Una excepción que nadie captura, en cualquier hilo de la app (también el de la interfaz Swing), se escribe como `event=crash stage=thread:<hilo>` con los mismos `type=`, `at=` y `cause=`; en un ámbito de corrutinas con su propio manejador, `stage=` es el nombre de ese ámbito.

Los registros guardan **recuentos, estados y tiempos**, no texto leído, traducciones, respuestas HTTP, URL, imágenes, claves ni rutas. Las capturas en vivo pasan al proceso OCR por un canal binario local: no se escribe un BMP temporal. La elección del motor sigue determinando si los textos salen del equipo.

| Si observas… | Mira estos datos |
|---|---|
| Letras mal reconocidas antes de traducir | `ocr_language`: compara `requested` y `active`. Si falta el paquete OCR de español o francés en Windows, el selector de destino no lo instala. Tras instalarlo, reinicia la app. |
| Faltan bloques | En `scan`, compara `ocrBlocks` con `eligible` (filtro), `prepared` (nuevos), `retained` (conservados con píxeles idénticos), `aligned` (situados) y `visible` (en el lado traducido al publicar). Las frases que el motor no devolvió se cuentan como `missing` en `provider_batch`. No se puede deducir cobertura semántica de estos números. |
| Resultados lentos | `captureMs`, `paceWaitMs` (espera por el ritmo del OCR) y `ocrMs` (incluye el envío al ayudante OCR) en `recognition`; `queuedMs` y `providerMs` de cada lote en `provider_batch`; `layoutMs` en `scan`; `ageMs` hasta publicar. `cacheHits` cuenta textos resueltos por la caché. |
| La primera página tarda en pintarse tras iniciar la cortina | `typography_warmup` aparece una vez por proceso: `masks` cuenta las máscaras de glifos de las fuentes candidatas preparadas en segundo plano (hilo `curtain-typography-warmup`) al iniciar la sesión de lectura, y `warmMs` lo que tardó. Mientras no aparece, la primera página puede pagar glifos en frío. Si falla, se anota `error stage=typography_warmup` y la lectura sigue preparando los glifos al usarlos. |
| La traducción usa otra tipografía que la página, o tarda en aparecer en una página nueva | `font_vote`, una línea por página nueva: `family` (familia elegida, con `_` en lugar de espacios), `samples` (palabras de muestra, una por bloque), `voteMs` (duración), `blockedMs` (cuánto esperaron por ella la preparación de traducciones o el reconocimiento; 0 si terminó antes de hacer falta), `retained` (la página continúa la anterior y se vota antes de entregar el OCR) y `switched` (la familia cambió respecto a la de la página anterior, o a la predeterminada si no la había). La votación empieza en segundo plano en cuanto termina el OCR. Si falla, se anota `error stage=font_vote` y se mantiene la familia anterior. |
| Texto desplazado | `tracking` agrega cada ~5 s los sondeos reales y el número acumulado de bloques movidos u ocultos; no son FPS. `processLagMsAvg` y `processLagMsMax`: espera media y máxima entre que se ofrece un sondeo y que el seguimiento lo toma. |
| Se interrumpe la traducción | `provider_error` incluye motor, tipo de fallo y código HTTP, y `provider_health` dice si el motor quedó bloqueado; `error` incluye etapa, tipo de excepción y marcos. Si `overlay captureExcluded=false`, se detiene la cortina para evitar realimentar el OCR con su propia salida. |

## Velocidad y cobertura: comprobación del 26-11-2026

| Qué se midió | Resultado | Qué significa |
|---|---|---|
| 36 escaneos finales del registro anterior a este cambio | Mediana hasta publicar: **780 ms**. Medianas por separado: captura 36 ms, OCR 227 ms, proveedor 474 ms. | No hubo respuestas ausentes en esa muestra; eso no prueba que el OCR reconociera todo ni que la traducción fuera correcta. |
| Reproducción local del segundo vídeo (01:36 y 01:06), con un rótulo añadido para simular una edición pequeña | Seis fotogramas, con dos repeticiones idénticas. **1.313 ms** forzando OCR completo frente a **885 ms** con reutilización. Las dos repeticiones pasaron de 237/228 ms a 9/1 ms. | Se compararon las palabras, su multiplicidad y sus cuatro coordenadas con el OCR completo en cada paso: **cero diferencias**. Es solo tiempo de OCR local, no latencia del servicio ni velocidad garantizada durante scroll continuo. |
| Respuesta incompleta, cancelación y párrafo largo con acentos y caracteres suplementarios | Pruebas con respuestas simuladas; sin conexiones externas. | Fast Web reintenta solo claves identificables que faltan. Si la lista viene acortada sin índices, se rechaza entera para no desplazar traducciones. Un párrafo dividido no se publica si falta algún fragmento. |

**Cómo interpretar el registro:** `ocrMode=identical` reutiliza el OCR solo si todos los píxeles son iguales, con el mismo monitor, escala e idioma. En una edición, cambio de página o escaneo manual se hace OCR completo. No se usa OCR por franjas: en una prueba las palabras seguían siendo correctas, pero sus cajas se desviaron más de 20 px. En lectura automática estable, una comparación exacta cada ~900 ms complementa la firma dispersa para detectar pequeños cambios; no es un plazo máximo de traducción. `provider_partial` indica que al menos una entrada del lote no se resolvió en ese intento. Un resultado vacío de OCR tampoco queda guardado como éxito.

Para repetir la comparación local con dos imágenes, sin proveedor de traducción:

```powershell
.\gradlew.bat --offline :desktopApp:replayReading '--args=--bench-ocr es "C:/QA/formulario.bmp" "C:/QA/otra-pagina.bmp"'
```

## Segundo vídeo: qué fallaba y cómo repetir la comprobación

- **Escaneos interrumpidos.** El registro de la sesión contiene 38 errores de archivo. Al reescribir inmediatamente el BMP que acababa de procesar el ayudante antiguo, Windows rechazó la escritura. El ayudante nuevo recibe `FRAME:<longitud>` y exactamente esos bytes por stdin; anuncia la versión de protocolo en el saludo. En una prueba con cuatro fotogramas reales alternados 48 veces en total hubo cero errores (mediana del OCR nativo: 194 ms, sin proveedor ni dibujo).
- **Traducción que volvía al original.** Una respuesta parcial podía reemplazar la escena entera por sus pocos aciertos. Un sondeo más reciente también bastaba para ocultar toda la escena aunque la página siguiera quieta. Ahora se verifican las posiciones, se conservan zonas idénticas del mismo idioma/motor y se publican los lotes empezando por el lado de lectura. Un cambio real de página sigue invalidando los bloques viejos.
- **Controles sin pintar.** El suavizado de la letra produce bordes de colores, incluso en botones planos. La nueva comprobación distingue esos bordes de una ilustración; solo concede espacio adicional si está libre hasta el siguiente borde o icono. El contador `artwork` se desglosa en `noPaper`, `noInk` y `mixedInk`. La etiqueta `localLabels` cuenta términos de formulario resueltos localmente, en un grupo de controles, no en el texto de una novela.
- **Sentido de lectura.** El registro comenzó en EN → ES sobre una página española y después cambió a ES → EN. En escritorio se propone ES → EN si no hay preferencia; se guarda el par cuando el lector lo cambia. El contador visible no incluye traducciones que han quedado del otro lado de la cortina.
- **Resultado en 01:36.** De los 22 rótulos y valores en la zona de filtros, 20 tuvieron traducción local y todos esos 20 llegaron a pintarse, entre ellos «Orden», «Filtrar» y «Aleatorio». Es una composición a partir de un fotograma del vídeo de 2:03,60, no una captura de la ventana en vivo. No se usó red. Lo demás sigue la vía normal del motor. En 01:06 del manga, el OCR inglés confunde letras de diálogo español: no se verificó una traducción completa de esos bocadillos.

Repetir la composición real de los controles, sin proveedor ni texto de prueba (el PNG de salida no debe existir):

```powershell
.\gradlew.bat --offline :desktopApp:replayReading '--args=--form-preview es en "C:/QA/filtros.bmp" "C:/QA/comprobacion.png"'
```

## Primer vídeo: comprobaciones del 25-11-2026

- **Vídeo de 3:12,90, 1904 × 1002 a 30 fps.** En la grabación se distingue el manga y después la página de filtros y portadas. No aparece una capa de Windows medible: el overlay solicita exclusión de capturas. La prueba separa las páginas grabadas, los síntomas descritos y la composición reconstruida localmente.
- El OCR nativo en los segundos **68, 82, 128 y 149** devolvió **60, 50, 69 y 68 líneas** respectivamente (141–148 ms en esas ejecuciones). Solo anunció `en-GB`, incluso al solicitar español. En el manga llegó a confundir «TUYA» con «TOYA». Ningún cambio de tipografía posterior puede reparar ese dato con certeza.
- **Reproducción local sin proveedor:** se usó texto de prueba para ejercitar los 32 bloques agrupados a 01:08, no para evaluar calidad lingüística. Se prepararon 29 y se protegieron 3. A 01:18,40 y 01:18,55, el estimador detectó desplazamientos de 64 y 100 px: 19 bloques siguieron a la página, 9 siguieron fijos y 1 quedó oculto. Al cambiar al sitio de portadas se ocultaron 26; solo siguieron visibles 3 coincidencias fijas. La preparación de esa muestra en frío rondó 396 ms y la repetición del mismo fotograma, 3 ms (29 aciertos). Son medidas de esa ejecución, no latencia en vivo ni tiempo del traductor.
- Pruebas locales: máscara en un bocadillo irregular, arte con textura, papel oscuro, tipografía normal/negrita, escala 125 %, caché de dibujo, scroll en ambos sentidos, respuestas parciales, filtrado de las seis direcciones EN/ES/FR y OCR nativo. **No se enviaron el vídeo ni sus textos a un servicio remoto.**

Para ejecutar la batería y preparar el runtime que usa el lanzador:
```powershell
.\gradlew.bat --offline :desktopApp:test :shared:jvmTest :desktopApp:stageRuntime
```

Para repetir el diagnóstico con tus propios fotogramas (rutas absolutas, sin capturar el escritorio ni usar un traductor):
```powershell
.\gradlew.bat --offline :desktopApp:replayReading '--args=es "C:/QA/antes.bmp" "C:/QA/despues.bmp"'
```
El primer fichero es el ancla. El resto se compara con ella, no entre sí. La herramienta imprime el idioma OCR activo, recuentos y desplazamientos en píxeles. En la repetición incluida durante la validación: 191 ms para preparar en frío, 3 ms para reutilizar y 9/11 ms para situar los bloques en los dos fotogramas de scroll. Estas cifras excluyen la latencia del proveedor.

Para auditar la calidad de traducción real, probar por separado diálogo y prosa con un original legible, el paquete OCR de origen instalado y el motor elegido. Primero distinguir una palabra mal reconocida de una traducción incorrecta; después comparar sentido, tono y omisiones en contexto. El vídeo por sí solo no prueba ninguna de esas tres cosas.
