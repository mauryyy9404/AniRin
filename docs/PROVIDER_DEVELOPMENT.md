# Guía para añadir proveedores en español

Esta guía recoge el flujo usado para integrar AnimeAV1, JKAnime, AnimeYT y TioAnime. La meta es poder
añadir el próximo proveedor con evidencia comprobable, pocos cambios y una ruta clara para
diagnosticar fallas.

## Contrato actual

Los proveedores en español se conectan como adaptadores nativos de Anivexa. Cada clase implementa
`NativeSpanishProvider` en
`app/src/main/java/com/anizen/data/remote/`:

```kotlin
internal interface NativeSpanishProvider {
    val providerId: String
    fun episodeAvailability(media: Media): EpisodeAvailability
    fun sources(media: Media, audio: String, episode: Int): SourcesResult
}
```

`episodeAvailability` anuncia los episodios de SUB y DUB que el sitio realmente tiene para el
título. `sources` resuelve una petición concreta y devuelve streams, subtítulos y metadatos en el
modelo común de la app. El identificador debe ser estable, en minúsculas y sin espacios.

## 1. Reunir evidencia antes de programar

Para cada proveedor, solicitar y guardar:

1. Dominio que abre en el dispositivo de prueba.
2. Una ficha de anime y una búsqueda que demuestre cómo aparece en el catálogo del sitio.
3. Enlaces de dos episodios distintos: uno temprano y otro más adelante. Para películas, un
   ejemplo completo.
4. Idioma por episodio y servidor elegido, indicando si es SUB, doblaje latino u otro doblaje.
5. Si el sitio ofrece varias temporadas, un ejemplo de temporada que pueda confundirse con otra.
6. El HTML guardado desde el navegador de la búsqueda, ficha y episodio. Incluir la página del
   reproductor solo si el HTML del episodio no muestra su dirección.
7. Notas sobre redirecciones, errores, ventanas emergentes y requisitos de Referer.

No hacen falta contraseñas, cookies de sesión ni información privada. Si un archivo HAR contiene
cabeceras o tokens, se deben quitar antes de compartirlo. El HTML suele bastar para entender las
rutas y los botones de servidores.

Antes de escribir el adaptador, contestar con evidencia estas preguntas:

- ¿Cuál es la ruta de búsqueda canónica? ¿El formulario usa otra ruta o parámetros que devuelven
  una página vacía?
- ¿Qué campos permiten confirmar una ficha: nombre, nombre alternativo, año, formato, temporada,
  sinopsis y cantidad/números de episodios?
- ¿Cómo se representa el idioma? No inferir doblaje o subtítulos solo por el nombre del sitio.
- ¿El episodio trae enlaces, iframes, `data-src`, plantillas inertes o datos generados por JavaScript?
- ¿El servidor entrega un archivo/playlist reproducible o una página embed que debe abrirse en el
  reproductor WebView interno?
- ¿Los enlaces vencen o dependen de Referer, Origin o cabeceras adicionales?

## 2. Implementar el adaptador sin excepciones innecesarias

Crear `NombreProvider.kt` con dos partes pequeñas:

- `NombreProvider : NativeSpanishProvider`: hace peticiones HTTP, confirma la ficha, informa los
  idiomas y crea `SourcesResult`.
- `NombreParser`: transforma HTML/JSON en resultados, detalles, episodios y servidores. Mantener
  la lógica de parseo separada de la red para que los HTML guardados puedan verificarse con pruebas
  unitarias deterministas.

Usar `NativeProviderParsers` para normalizar títulos, limpiar HTML, decodificar entidades y formar
URLs absolutas donde corresponda. Reutilizar esas funciones en vez de añadir otra versión de la
misma lógica.

Reglas que evitan los fallos más costosos:

- Confirmar un resultado de búsqueda con los datos de la ficha. Comparar título y alias junto con
  año, formato/temporada y sinopsis cuando el sitio los publique. Una coincidencia aproximada de
  nombre por sí sola puede seleccionar otra serie o película.
- Usar aliases por AniList ID solo cuando se haya comprobado el cruce entre catálogos. Mantenerlos
  específicos y documentar por qué hacen falta; no resolver un caso aislado debilitando el puntaje
  global de todos los títulos.
- Traducir la numeración del sitio a la numeración de episodios que usa la app. En películas que el
  sitio llama “Movie 14”, la app normalmente pide el episodio `1`; aplicar la traducción solo con
  evidencia de que es una obra de un episodio.
- Informar SUB y DUB por separado. No anunciar todo el catálogo en ambos idiomas si solo se comprobó
  uno.
- No guardar URLs firmadas o temporales en caché persistente. Resolverlas de nuevo cuando se
  solicita la reproducción y declarar en `ProviderCatalog` si sus URLs tienen vida corta.
- Respetar el orden de servidores observado. No escoger el primero por intuición: probar el host y
  dejar alternativas como fallback.
- Para embeds, devolver `type = "embed"` con `referer` correcto. Leer `data-src` antes de `src` si
  el HTML usa carga diferida, y descartar `about:blank`. No simular clics de la página ni abrir sus
  enlaces desde un navegador externo para obtener la fuente; eso puede disparar pop-ups.
- No marcar como nativo un servidor que solo funciona como página embed. La forma de reproducción
  también afecta controles, descargas y subtítulos disponibles.
- Limitar búsquedas y HTML candidato; los parsers se ejecutan en teléfonos. Evitar expresiones
  regulares recompiladas dentro de bucles y búsquedas de aliases ilimitadas.
- No envolver una petición de red en `runCatching` sin preservar la cancelación. El catálogo limita
  cada proveedor a 15 s; si se traga la cancelación, el adaptador puede seguir consultando aliases
  después de que la app ya lo descartó y el proveedor no aparecerá en el selector. Usar
  `runCatchingProviderLookup` para peticiones recuperables: convierte errores normales en fallos
  recuperables, pero propaga la cancelación.
- Probar una ruta directa derivada del título cuando el sitio tenga URLs predecibles y confirmar su
  año, formato y título antes de aceptarla. Si no coincide, hacer una búsqueda acotada y parar en la
  primera ficha que pase la confirmación.

## 3. Registrar el proveedor en todos los puntos

La clase por sí sola no hace que el proveedor se consulte ni aparezca en Ajustes. Revisar:

| Archivo | Cambio |
| --- | --- |
| `AnivexaClient.kt` | Crear la instancia y agregarla a `spanishProviders`. |
| `ProviderCatalog.kt` | Agregar el ID a `supportedProviders`, `anivexaProviders` y `declaredLanguages`; definir `label` y su posición en `defaultPriority`. |
| `ProviderCatalog.kt` | Agregarlo a `shortLivedStreamUrls` si sus URLs vencen; revisar las reglas de embed y descarga si su salida lo requiere. |
| Pruebas de `data/remote/` | Agregar pruebas del parser y del mapeo del adaptador con las páginas guardadas. |

Las opciones de Ajustes se generan desde `ProviderCatalog.selectableProviders`; normalmente no se
necesita una lista adicional en la pantalla. La lista de `AnivexaClient` controla la consulta del
catálogo y las fuentes. Asegurar que los IDs coincidan exactamente en todos los archivos.

Si el código compila y aparece el nombre en Ajustes pero no en el selector de reproducción, revisar
en este orden: allowlist `supportedProviders`, fan-out `anivexaProviders`, instancia y mapa del
adaptador en `AnivexaClient`, idioma declarado, disponibilidad SUB/DUB y caché de catálogo anterior.
No añadir otro registro en la UI antes de verificar esos pasos.

## 4. Pruebas por capas

### Pruebas de parser

Usar fragmentos representativos de los HTML/JSON capturados. Probar explícitamente:

- tarjetas con enlaces e imágenes repetidos;
- enlaces absolutos y relativos, entidades HTML y nombres alternativos;
- ficha con año/formato/temporada y recuento de episodios;
- selección correcta entre títulos casi idénticos;
- idiomas SUB/DUB separados;
- episodios con numeración diferente a AniList;
- fuentes con `src`, `data-src`, plantillas y `about:blank`;
- iframe del servidor elegido y sus cabeceras/referer.

No guardar una sesión del sitio ni un enlace firmado como fixture. Guardar el HTML mínimo que
reproduzca el caso y censurar tokens temporales.

### Verificación en el teléfono

Después de compilar e instalar la versión nueva:

1. Confirmar el número de versión instalada para evitar probar el APK anterior.
2. Buscar un título conocido y confirmar que aparece el proveedor en el selector, tanto en el
   idioma que sí tiene como en el que no tiene.
3. Reproducir un episodio temprano y otro distante; comprobar la identidad del título y la
   temporada, además del audio/subtítulos.
4. Probar primero el servidor preferido y luego un fallback. Verificar que los fallos no abren
   pestañas/ventanas externas ni dejan la reproducción bloqueada.
5. Comprobar que el video realmente avanza, no basta con que cargue una página o muestre un
   reproductor vacío.
6. Revisar logs del dispositivo: `catalog.provider`, `catalog.availability.learned`,
   `Watch resolve success`, `Watch source inventory`, `PLAY-*`, `SRC-*` y el host de los errores.
7. Anotar exactamente título, temporada, episodio, idioma, servidor, resultado y código de error.

Si el equipo de desarrollo tiene poca memoria, la compilación la puede ejecutar la persona que
mantiene el dispositivo; se puede revisar el resultado y continuar las pruebas por ADB sin volver
a compilar en esa computadora.

## Errores que ya vimos y cómo resolverlos

| Síntoma | Causa a revisar | Resolución |
| --- | --- | --- |
| El proveedor está implementado pero no aparece al reproducir. | Faltó un registro, el idioma/disponibilidad quedó vacío o el resultado completo quedó cacheado sin ese proveedor. | Revisar `supportedProviders`, `anivexaProviders`, el mapa de `AnivexaClient`, el idioma y `catalog.availability.learned`. Si cambia la lógica de consulta, invalidar también la versión de `episodes:vN:anivexa` para no servir un resultado incompleto viejo. |
| El proveedor desaparece del selector aunque el sitio responda. | Su búsqueda supera el límite del catálogo o el adaptador se traga la cancelación y sigue pidiendo aliases. | Revisar `Native episode catalog timeout` y `catalog.summary`. Acotar búsquedas, confirmar pronto con una ficha directa cuando sea seguro y propagar cancelaciones mediante `runCatchingProviderLookup`. |
| TioAnime encuentra la ficha pero la descarta como si no tuviera episodios. | La página inicial deja `.episodes-list` vacía y la rellena con el arreglo JavaScript `episodes`; no hay enlaces `/ver/` que parsear en el HTML inicial. | Leer `anime_info` y `episodes` del HTML y construir las rutas `/ver/{slug}-{n}`; conservar el parser de enlaces como fallback. |
| Aparece el proveedor, pero no lista ningún episodio (`SRC-01`/`SRC-02`). | La búsqueda encontró otra ficha, el parser leyó mal el listado o los números no coinciden con AniList. | Comparar URL de ficha, año, formato, temporada, sinopsis y enlaces de episodio. Ajustar alias o conversión de números solo con evidencia. |
| No hay fuente reproducible (`SRC-03`/`SRC-04`). | Se anunció disponibilidad sin poder extraer un reproductor válido, o se confundió una página del sitio con una fuente. | Revisar `SourcesResult` y `Watch source inventory`; probar cada botón del sitio, parser y tipo de stream. |
| El embed devuelve `PLAY-06` o HTTP 404. | URL de servidor incorrecta, `data-src` ignorado, plantilla asociada al botón equivocado o página no disponible para ese episodio. | Comparar índice del botón/plantilla, URL final y host con HTML de ese episodio. Probar otro episodio y una alternativa. Ejemplo visto: Tera falló con 404 en Kaiju No. 8 ep. 1; Alpha de BurstCloud cargó el ep. 12. |
| La app reproduce el proveedor equivocado para una temporada/película. | El emparejamiento se basó solo en texto parecido. | Validar metadatos del resultado y la ficha. Mantener tolerancia a transliteraciones sin aceptar otra obra por un puntaje fuzzy genérico. |
| Error Kotlin: `Detail` no se puede usar como `Entry`. | El parser y el adaptador retornan modelos distintos y faltó convertir el resultado después de validarlo. | Hacer una conversión explícita `Detail -> Entry` en el punto de selección; conservar tipos claros para búsqueda, ficha y proveedor. |
| Error de `substringBefore` por tipo de argumento. | El delimitador no coincide con la sobrecarga usada (`Char` o `String`) o la expresión terminó con tipo inesperado. | Comprobar el tipo y usar una forma consistente, por ejemplo `substringBefore("/")` para delimitador de texto. No encadenar reemplazos hasta ocultar la causa del tipo. |
| La compilación falla por configuración cacheada en `syncParityCorpus`. | Problema de configuración de Gradle, ajeno al parser del proveedor. | Diagnosticar esa tarea de Gradle por separado; no modificar la extracción del sitio para corregir un fallo de configuración. |

## Reporte mínimo para depurar una falla

```text
Proveedor / versión instalada:
Título y temporada:
URL de ficha del proveedor:
Episodio y URL:
Idioma solicitado (SUB o DUB):
Servidor elegido:
Resultado observado:
Código SRC/PLAY y host, si aparece:
HTML de búsqueda / ficha / episodio adjunto:
```

Este reporte permite identificar la capa afectada —catálogo, identidad, disponibilidad,
extracción del servidor o reproducción— antes de cambiar código. Cuando se resuelva un fallo nuevo,
añadir una prueba pequeña con el HTML que lo reproduce y una fila a la tabla de errores si el
diagnóstico sirve para futuras integraciones. El historial general de códigos de la app está en
[ERROR_CODES.md](ERROR_CODES.md).
