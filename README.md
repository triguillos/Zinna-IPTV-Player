# Zinna IPTV Player (ZIP)

App Android para ver TV en directo, películas y series de un proveedor compatible con Xtream.
La app no incluye ningún contenido: cada persona entra con los datos de su propio proveedor.

- Usa el motor de VLC (libVLC), así que reproduce audio AC3 y E-AC3 aunque la tablet no lo admita.
- Favoritos, vistos recientemente, marcas de visto y «Seguir viendo».
- Descargas solo por WiFi, de una en una, que se retoman si se corta la conexión.
- Guía de programación y ventana flotante.
- Se actualiza sola desde las versiones publicadas aquí.

## Instalar

Descarga `Zinna-IPTV-Player.apk` desde [la última versión](../../releases/latest) y ábrelo en la tablet.

## Compilar

Hace falta el SDK de Android y un JDK 11. En Windows, `build.bat` compila, instala por USB y abre la app.
La firma se lee de `firma/firma.properties`, que no está en el repositorio. Para publicar una versión:

1. Subir `versionCode` y `versionName` en `app/build.gradle.kts`.
2. Compilar con `gradlew assembleRelease`, siempre con la misma firma.
3. Crear en GitHub una versión con la etiqueta `vX.Y.Z` y adjuntar `Zinna-IPTV-Player.apk`.

libVLC es de VideoLAN y se distribuye con licencia LGPL.
