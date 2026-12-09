# Kodi-Segovia-Player

Proyecto experimental para estudiar y compilar el motor de reproducción original de Kodi en Android ARM64.

## Fuente original

- Repositorio oficial: https://github.com/xbmc/xbmc
- Documentación Android oficial: https://github.com/xbmc/xbmc/blob/master/docs/README.Android.md
- Se conservarán los avisos de copyright y las licencias de Kodi y de cada dependencia.

## Objetivo

Crear un reproductor Android de pruebas, separado de la aplicación Kodi completa y de los proyectos anteriores de Segovia TV, reutilizando componentes originales del reproductor Kodi.

## Regla principal

No se reemplazarán ni se reescribirán los componentes originales del motor para simular su comportamiento. Antes de definir el empaquetado se estudiará el grafo real de dependencias del reproductor y el punto de entrada Android.

## Alcance inicial de investigación

1. Identificar el punto de entrada de reproducción y la integración Android.
2. Trazar las dependencias necesarias de VideoPlayer, input streams, demuxers, codecs, renderers y audio.
3. Determinar qué partes pueden compilarse como biblioteca nativa reutilizable y cuáles dependen del ciclo de vida de la aplicación Kodi.
4. Preparar una compilación reproducible ARM64 en GitHub Actions.
5. No declarar soporte Dolby Vision ni compatibilidad de seek hasta probarlo en dispositivos reales.

## Estado

- Repositorio de trabajo creado.
- Sin código de motor modificado todavía.
- Sin cambios en Cloudflare ni en otros repositorios.

## Nota técnica

La guía oficial de Android compila y empaqueta Kodi como aplicación completa. Un reproductor independiente que reutilice su motor requiere trabajo adicional de integración; no debe confundirse con cambiar el nombre del APK oficial.


## Interfaz Segovia TV

La pantalla completa del reproductor conserva KodiLib como motor y presenta la marca Segovia TV, los datos de serie/temporada/capítulo y una playlist lateral cuando la actividad recibe los extras `segovia_direct_titles` y `segovia_direct_urls`.
