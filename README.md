<p align="center">
  <img src="app/src/main/res/drawable-nodpi/anirin_launcher.png" width="112" alt="Icono de AniRin" />
</p>

<h1 align="center">AniRin</h1>

<p align="center">
  <strong>Anime en Android, Android TV y Fire TV.</strong><br />
  Reproductor nativo, descargas y sincronización opcional con AniList, MyAnimeList y Simkl.
</p>

<p align="center">
  <a href="https://github.com/mauryyy9404/AniRin/releases"><strong>Descargas oficiales</strong></a>
  · <a href="#capturas">Capturas</a>
  · <a href="#compilar-desde-el-código-fuente">Compilación</a>
  · <a href="#aviso-de-independencia-y-derechos-de-autor">Derechos de autor</a>
</p>

---

## Descarga e instalación

Los APK firmados se publican en [GitHub Releases](https://github.com/mauryyy9404/AniRin/releases).
Elige el APK universal de tu dispositivo si no conoces su arquitectura.

| Dispositivo | APK universal |
| --- | --- |
| Teléfono o tablet Android | `AniRin.apk` |
| Android TV o Fire TV | `AniRin_tv.apk` |

Tras instalarlo, puedes consultar nuevas versiones desde **Ajustes → Acerca de → Buscar actualizaciones**.

## Capturas

### Móvil

Capturas de AniRin Debug en un LG.

<table>
  <tr>
    <th width="50%">Inicio y episodios nuevos</th>
    <th width="50%">Explorar por categorías</th>
  </tr>
  <tr>
    <td align="center"><a href="showcase/mobile/anirin-inicio.jpg"><img src="showcase/mobile/anirin-inicio.jpg" width="285" alt="Inicio de AniRin con títulos destacados y episodios nuevos" /></a></td>
    <td align="center"><a href="showcase/mobile/anirin-buscar.jpg"><img src="showcase/mobile/anirin-buscar.jpg" width="285" alt="Catálogo de AniRin con búsqueda y filtros" /></a></td>
  </tr>
  <tr>
    <th>Temas y colores personalizados</th>
    <th>Filtro de episodios de relleno</th>
  </tr>
  <tr>
    <td align="center"><a href="showcase/mobile/anirin-apariencia.jpg"><img src="showcase/mobile/anirin-apariencia.jpg" width="285" alt="Ajustes de apariencia y previsualización del tema" /></a></td>
    <td align="center"><a href="showcase/mobile/anirin-relleno.jpg"><img src="showcase/mobile/anirin-relleno.jpg" width="285" alt="Ficha de Bleach con el filtro de relleno activado" /></a></td>
  </tr>
</table>

<p align="center">
  <strong>Selector de proveedores con filtro de doblaje</strong><br />
  <a href="showcase/mobile/anirin-proveedores.jpg"><img src="showcase/mobile/anirin-proveedores.jpg" width="285" alt="Selector de servidores doblados con AnimeTosho y TsukiHime" /></a>
</p>

### Android TV y Fire TV

<details>
<summary>Ver la galería de TV de la versión anterior</summary>

<table>
  <tr>
    <th width="50%">Inicio con control remoto</th>
    <th width="50%">Ficha y lista de episodios</th>
  </tr>
  <tr>
    <td><a href="showcase/tv/home.webp"><img src="showcase/tv/home.webp" width="100%" alt="AniRin home screen on Android TV" /></a></td>
    <td><a href="showcase/tv/details.webp"><img src="showcase/tv/details.webp" width="100%" alt="AniRin anime details and episode list on Android TV" /></a></td>
  </tr>
</table>

<p align="center">
  <strong>Reproductor para control remoto</strong><br /><br />
  <a href="showcase/tv/player.webp"><img src="showcase/tv/player.webp" width="92%" alt="AniRin fullscreen Android TV player controls" /></a>
</p>

</details>

## Funciones

- **Audio y subtítulos.** Audio japonés con subtítulos en español y doblaje latino cuando el proveedor los ofrece.
- **Reproducción.** Media3, elección automática de proveedor, selector de fuente, pistas, calidad y subtítulos personalizados.
- **Episodios.** La ficha permite ocultar los episodios etiquetados como relleno. El reproductor conserva el punto de reanudación.
- **Biblioteca.** Perfiles locales, descargas compatibles, copias de seguridad y sincronización opcional con AniList, MyAnimeList y Simkl.
- **Compatibilidad.** Interfaz táctil y navegación con control remoto. Algunas funciones dependen del dispositivo, del proveedor y del registro de aplicaciones de la compilación.

## Compilar desde el código fuente

<details>
  <summary>Developer setup and release notes</summary>

### Requirements

- JDK 17
- Android Studio or Android SDK API 36
- Gradle 8.13 when building without the included wrapper

### Build

```bash
./gradlew assembleDebug
```

On Windows:

```powershell
gradlew.bat assembleDebug
```

Online subtitle search is optional. Register a free API consumer at OpenSubtitles.com and provide
its key outside the checkout, either as `openSubtitlesApiKey=...` in your Gradle user properties
(`~/.gradle/gradle.properties`) or through the `OPEN_SUBTITLES_API_KEY` environment variable.
Never commit the key. Viewers sign in once under Settings with their own free OpenSubtitles.com
account. Their credentials are encrypted in the app's device-private account store and used only
to renew OpenSubtitles' short-lived API session automatically. Builds without a consumer key still
support manual SRT, VTT, ASS, SSA, TTML, and XML subtitle import.

The app builds in two product flavors on one codebase — `mobile` and `tv` — and each produces a
universal APK plus `arm64-v8a` and `armeabi-v7a` variants:

```bash
./gradlew assembleMobileRelease assembleTvRelease
```

Release APKs are generated separately for mobile and TV, as universal APKs and ABI-specific variants.
Install a release over an existing copy only when both are signed with the same key.

Keep the signing key, `keystore.properties` and publisher settings in a private folder named
`AniRin-private` next to the checkout. To use another folder, set `ANIRIN_PRIVATE_DIR` to its
absolute path. Resolve `storeFile` in `keystore.properties` relative to that private folder
or use an absolute path. See [Distribution security](docs/SECURITY.md).

### Publish updates

AniRin checks [GitHub Releases](https://github.com/mauryyy9404/AniRin/releases) in the background
and from **Settings → About → Check for updates**. It offers a downloadable APK for the installed
mobile or TV flavor.

1. Increase `appVersionCode` and `appVersionName` in `app/build.gradle.kts`.
2. Build and verify the signed APKs. In GitHub, publish a stable release tagged with the matching
   version, for example `v1.0.1+98`. The number after `+` is the APK version code. A tag such as
   `v1.0.1` is also supported when the display version increases.
3. Attach the original build outputs for the forms you distribute. The universal assets are
   `AniRin.apk` for mobile and `AniRin_tv.apk` for TV. You can also use the ABI variants
   `AniRin_arm64-v8a.apk`, `AniRin_armeabi-v7a.apk`, `AniRin_tv_arm64-v8a.apk`, and
   `AniRin_tv_armeabi-v7a.apk`.

Other distributions can override `ANIRIN_RELEASES_REPOSITORY` with their own public GitHub
`owner/repository` pair. Android's installer handles the user confirmation and signature check.

### Project map

| Path | Purpose |
| --- | --- |
| `app/src/main/java/com/anirin/data` | Models, provider catalog, storage, and sync |
| `app/src/main/java/com/anirin/data/remote` | AniList, MAL, and provider clients |
| `app/src/main/java/com/anirin/ui` | Compose screens and player UI |
| `showcase/mobile` and `showcase/tv` | Optimized screenshots used in this README |
| `docs/` | Privacy, diagnostics and provider development notes |

</details>

## Créditos y licencias

AniRin está basado en [Anilili de sanilili](https://github.com/sanilili/Anilili).
El aviso original y la licencia MIT No Attribution están en [LICENSE](LICENSE).
El motor torrent tiene sus [avisos y código fuente correspondiente](app/src/main/assets/torrent-engine-licenses/SOURCE.md).
El índice de relleno incluye su [atribución y licencia](app/src/main/assets/licenses/filler-index.txt).

## Aviso de independencia y derechos de autor

**AniRin es una aplicación independiente para Android y Android TV.** El proyecto carece de
afiliación, patrocinio o respaldo de AniList, MyAnimeList, Simkl, los sitios que consulta o los
titulares de las obras. Las integraciones con AniList, MyAnimeList y Simkl se usan para funciones de
catálogo o sincronización de listas y progreso.

**Fuentes de reproducción.** La aplicación reúne y presenta referencias a episodios y películas
que ofrecen sitios de terceros. Al elegir una fuente, el reproductor accede al enlace externo.
Las fuentes BitTorrent conectan el dispositivo con pares y pueden intercambiar partes del archivo.
GitHub Releases distribuye el APK de la aplicación. Los episodios y películas se obtienen desde las
fuentes externas en tiempo de uso.

**Derechos y disponibilidad.** Las obras, imágenes, subtítulos, marcas y logotipos pertenecen a sus
respectivos titulares. Que una fuente esté disponible a través de AniRin no acredita que tenga
autorización para distribuir esa obra. Usa la aplicación con fuentes autorizadas y conforme a la
legislación aplicable y a los términos de los servicios que consultes.

**Reclamaciones.** Si eres titular de derechos o actúas en su nombre y quieres informar de una
integración o un enlace, puedes indicar la obra, la fuente y dónde aparece en la aplicación en
[Issues de AniRin](https://github.com/mauryyy9404/AniRin/issues). Evita incluir credenciales o datos
personales en el reporte. Para una reclamación formal sobre material alojado en el repositorio o en
Releases, consulta la [política de retirada por derechos de autor de GitHub](https://docs.github.com/en/site-policy/content-removal-policies/dmca-takedown-policy).
