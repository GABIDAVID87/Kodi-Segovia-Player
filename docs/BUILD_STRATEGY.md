# Estrategia de compilación

## Fase 1 — referencia oficial

El primer flujo descarga el código directamente de `https://github.com/xbmc/xbmc`, compila las dependencias nativas oficiales para `aarch64-linux-android` usando el sistema `tools/depends` de Kodi y sigue el procedimiento CMake/APK documentado por Kodi.

Esta fase genera un APK oficial de referencia. **No es todavía el reproductor independiente Segovia**: compilar y ejecutar el APK original permite verificar la cadena de herramientas, las dependencias y el comportamiento real del motor antes de separarlo.

## Fase 2 — separación del motor

Después de validar la fase 1, se estudiará el grafo real de dependencias del reproductor y la integración Android. No se copiarán clases o APIs inventadas ni se reemplazará el motor por Media3. Cualquier módulo independiente deberá reutilizar código original y conservar avisos/licencias.

## Toolchain

La guía Android oficial de Kodi indica:
- Android NDK 28c: `28.2.13676358`.
- SDK Android disponible en el entorno.
- Java 17 o superior para Gradle 8+.
- Compilación de dependencias con `tools/depends`.
- Configuración y compilación CMake, seguida del objetivo `apk`.

## Ejecución

En GitHub: Actions → **Build original Kodi Android ARM64** → Run workflow.

Se puede indicar una rama, tag o commit upstream en `kodi_ref`; por defecto se usa `master`.

El APK, si la compilación termina correctamente y el empaquetado encuentra el archivo, se publica como artifact durante 14 días.
