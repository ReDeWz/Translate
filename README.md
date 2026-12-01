# Translate

**Curtain Translator** traduce el texto que ves en pantalla sin copiarlo ni abandonar la app que estás usando. Arrastra la cortina para elegir qué parte ves traducida y cuál queda en el idioma original. Funciona en Windows y Android, también sobre imágenes con texto reconocible.

- [Instalar y usar en Windows](#windows)
- [Instalar y usar en Android](#android)
- [Probar que funciona](#probar-que-funciona)
- [Solucionar problemas](#solucionar-problemas)

## Preparar el proyecto

Estas instrucciones compilan la app desde el código fuente. Necesitas Git, un **JDK 17 o 21** y conexión en la primera compilación para descargar las dependencias. Comprueba el JDK con `java -version`.

```powershell
git clone https://github.com/ReDeWz/Translate.git
cd Translate
```

Los comandos de esta guía usan PowerShell. En macOS o Linux, para compilar Android, usa `bash ./gradlew` en lugar de `./gradlew.bat`.

## Windows

### Instalar y abrir

1. Usa **Windows 11 de 64 bits**. La compilación incluye un ayudante que usa el OCR de Windows y el compilador de .NET Framework incluido en el sistema.
2. Instala el reconocimiento de texto del **idioma original**. En **Configuración → Hora e idioma → Idioma y región**, añade el idioma. Si falta su paquete OCR, sigue los pasos de [solución de problemas](#comprobar-el-ocr-de-windows). Reinicia Translate si ya lo tenías abierto.
3. Desde la raíz del proyecto, compila y abre la distribución:

   ```powershell
   .\gradlew.bat :desktopApp:installDist
   .\desktopApp\build\install\desktopApp\bin\desktopApp.bat
   ```

Para volver a abrir la app, basta el segundo comando. Mantén juntas las carpetas `bin` y `lib` de la distribución.

### Usar la cortina

1. En el panel, elige el idioma de **origen** y el de **destino**. Si tienes varios monitores, elige el que vas a leer.
2. Pulsa **Activar cortina**. Abre una página con texto y arrastra la línea: el lado **Arriba** o **Abajo** que selecciones se traduce; el otro conserva el texto original.
3. Deja activo el **escaneo automático** si vas a hacer scroll. Si está desactivado, fuerza un escaneo con `Alt + Mayús + R` cuando cambie la página.
4. Cuando termines, pulsa **Detener cortina** o `Alt + Mayús + T`.

| Atajo | Acción |
| --- | --- |
| `Alt + Mayús + T` | Activar o detener la cortina |
| `Alt + Mayús + I` | Invertir el lado traducido |
| `Alt + Mayús + L` | Mostrar u ocultar el modo de línea mínima |
| `Alt + Mayús + R` | Forzar un escaneo |
| `Alt + Mayús + C` | Centrar la cortina |
| `Alt + Mayús + P` | Preparar un recorte de Windows; vuelve a pulsarlo para reanudar el OCR |
| `Alt + Mayús + G` | Iniciar o detener la grabación local de lo que ves |

El OCR se ejecuta en el equipo. Si eliges un traductor web, el texto reconocido se envía al proveedor de traducción. Para recortes, grabación y registros, consulta la [guía de lectura en Windows](docs/lectura-en-windows.md).

## Android

### Instalar en un móvil o emulador

1. Necesitas **Android 8.0 o posterior** (API 26), en un móvil o emulador. En Android Studio, instala **Android SDK Platform 35**, las **Platform-Tools** y, si usas un emulador, crea y arranca un dispositivo virtual.
2. Abre el proyecto en Android Studio para que configure `local.properties`, o define `ANDROID_HOME` con la ruta del SDK antes de compilar desde terminal.
3. Si usas un móvil, activa **Depuración USB** en las opciones de desarrollador, conéctalo y acepta la autorización que aparece en el móvil. Si usas un emulador, déjalo abierto.
4. Compila el APK e instálalo. Ejecuta `adb` desde `platform-tools` si no está en el `PATH`:

   ```powershell
   .\gradlew.bat :androidApp:assembleDebug
   adb devices
   adb install -r .\androidApp\build\outputs\apk\debug\androidApp-debug.apk
   ```

   El dispositivo debe aparecer como `device`. Si hay varios, usa `adb -s <serie> install -r <ruta-al-apk>` para elegir uno. También puedes abrir `androidApp` en Android Studio, elegir el dispositivo y pulsar **Run**.

### Usar la cortina

1. Abre **Curtain Translator** y permite **mostrar sobre otras aplicaciones**. Si Android lo pide, permite las notificaciones para poder acceder al control del servicio.
2. Selecciona el idioma de origen y el de destino. Pulsa **Descargar** si falta un modelo; la primera descarga necesita Internet. La traducción se ejecuta en el móvil una vez descargados los modelos.
3. Pulsa **Activar Cortina** y acepta la captura de pantalla que pide Android. Abre otra app con texto, por ejemplo el navegador, y arrastra la línea. En **Dirección y comportamiento** puedes elegir qué lado se traduce.
4. Cuando acabes, vuelve a Curtain Translator y pulsa el botón para detener la cortina.

## Probar que funciona

### Prueba manual rápida

1. Abre una página con varios párrafos en español sobre un fondo sencillo. Configura **Español → Inglés** y activa la cortina.
2. Deja un párrafo en cada lado de la línea. Confirma que el lado seleccionado muestra inglés y el otro sigue en español.
3. Arrastra la línea, invierte el lado y haz scroll lentamente. Con el escaneo automático activo, deben aparecer traducciones del contenido nuevo, no del párrafo que ya salió de pantalla.
4. Detén la cortina. Deben desaparecer tanto la línea como el texto superpuesto.

### Pruebas automatizadas

Desde la raíz del proyecto:

```powershell
# Motor compartido y aplicación de escritorio (en Windows)
.\gradlew.bat :shared:jvmTest :desktopApp:test

# Pruebas unitarias de Android (requieren el SDK; no necesitan un dispositivo)
.\gradlew.bat :androidApp:testDebugUnitTest
```

Si una prueba falla, abre el `index.html` del módulo en `shared/build/reports/tests/jvmTest`, `desktopApp/build/reports/tests/test` o `androidApp/build/reports/tests/testDebugUnitTest`.

## Solucionar problemas

| Si pasa esto… | Prueba esto |
| --- | --- |
| Gradle no encuentra Java | Comprueba `java -version` y configura `JAVA_HOME` con la ruta del JDK. |
| Gradle no encuentra el SDK de Android | Configura `ANDROID_HOME` o abre el proyecto en Android Studio y comprueba que tengas instalada la plataforma API 35. |
| En Windows la cortina sale, pero reconoce mal el texto | Revisa que el idioma de origen coincida con la página y que Windows tenga instalado su OCR. Prueba con un texto grande, sobre fondo uniforme. |
| La cortina no aparece en una captura de Windows | Usa `Alt + Mayús + P` y luego `Win + Mayús + S`. La cortina se oculta en las capturas normales para que el OCR no se lea a sí mismo. |
| En Android no aparece la cortina o no traduce | Revisa el permiso de superposición, acepta la captura, comprueba los modelos y prueba en un navegador; algunas apps bloquean las capturas. |

### Comprobar el OCR de Windows

En PowerShell como administrador, comprueba qué paquetes tienen el estado `Installed`. Por ejemplo, para instalar OCR de español de España (`es-ES`) si aparece como `NotPresent`:

```powershell
Get-WindowsCapability -Online | Where-Object Name -like 'Language.OCR*' | Format-Table Name, State
Add-WindowsCapability -Online -Name 'Language.OCR~~~es-ES~0.0.1.0'
```

Para otro idioma, sustituye el nombre por el de la primera lista y reinicia Translate después de instalarlo.
