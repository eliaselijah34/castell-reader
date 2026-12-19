# Castell's Reader 0.2 — proyecto Android completo

Lector de libros (TXT y EPUB) con **traducción offline** en el propio teléfono (ML Kit). Es un proyecto Gradle
completo: ábrelo en Android Studio (Ladybug o superior) o compílalo con GitHub Actions.

> **Estado:** escrito y revisado a mano, pero **no compilado** (el entorno donde se creó no tenía Android SDK ni acceso a Maven).
> La interfaz web sí se probó en un navegador con un puente Android simulado. Es probable que el primer `Sync` pida algún
> retoque menor de versiones; cualquier error de compilación que salga se arregla rápido.

## Qué hace

- **Importar** TXT (UTF‑8, UTF‑16 o Windows‑1252) y EPUB sin DRM con el selector nativo de Android.
- **Detecta el idioma** del libro (ML Kit Language ID) y propone traducirlo al español (o al inglés si ya es español). Se puede cambiar por libro (🌐).
- **Divide en capítulos** (Chapter/Capítulo/Part/Prólogo…) o en partes de ≤30 000 caracteres; reúne las líneas de los TXT con saltos duros; quita la licencia de Project Gutenberg.
- **Traduce en segundo plano** (WorkManager + servicio en primer plano con notificación), párrafo a párrafo, empezando por el capítulo que lees y siguiendo hacia delante. Si se interrumpe, retoma lo que falte (también al reiniciar el teléfono).
- **Todo en Room**: original y traducción de cada capítulo, posición de lectura, errores. La interfaz se actualiza en vivo y la traducción aparece sola al terminar cada capítulo.
- **Modelos de idioma** (Ajustes ⚙): descargar/borrar por idioma, opción "solo Wi‑Fi". Tras la descarga (~30 MB por idioma) no hace falta Internet.
- Biblioteca, índice de capítulos, tamaño de letra, fondo papel/sepia/noche, botón Atrás coherente.

## Compilar

**Android Studio:** File ▸ Open ▸ carpeta `CastellsReader`. Si pide el wrapper de Gradle, acepta (usa Gradle 8.11.1).

**Sin Android Studio (GitHub):** sube la carpeta a un repositorio, ve a *Actions ▸ Build APK ▸ Run workflow* y descarga el APK debug del artefacto.

Instálalo en el móvil (activa "instalar apps desconocidas"). minSdk 24 (Android 7.0).

## Estructura

- `app/src/main/assets/index.html` — interfaz (HTML/JS, sin dependencias).
- `MainActivity.kt` — WebView seguro (WebViewAssetLoader, sin acceso a archivos), selector de archivos, puente JS.
- `BookImporter.kt` — TXT/EPUB → capítulos.
- `ReaderDatabase.kt` — Room.
- `OfflineTranslator.kt` — ML Kit, modelos, detección de idioma, comprobación de red.
- `BookTranslationWorker.kt` — cola de traducción persistente.

## Límites conocidos

- ML Kit da traducción general, no literaria: nombres propios y estilo pueden quedar rígidos. Se conserva siempre el original.
- Entre dos idiomas distintos del inglés, ML Kit usa el inglés como puente (descarga también ese modelo).
- No hay PDF ni EPUB con DRM. Poesía con saltos de línea en TXT "duro‑envueltos" puede perder los versos.
- Android 15 limita los servicios `dataSync` a unas horas; si se corta, la cola se reanuda sola.
- La primera traducción necesita Internet una vez por idioma (descarga del modelo); después, nada.
