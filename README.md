<p align="center">
  <img src="app/src/main/res/drawable-nodpi/anizen_launcher.png" width="112" alt="Icono de AniZen" />
</p>

<h1 align="center">AniZen</h1>

<p align="center">
  <strong>Anime en Android, Android TV y Fire TV.</strong><br />
  Reproductor nativo, descargas y sincronización opcional con AniList, MyAnimeList y Simkl.
</p>

<p align="center">
  <a href="https://github.com/mauryyy9404/AniZen/releases"><strong>Descargas oficiales</strong></a>
  · <a href="#capturas">Capturas</a>
  · <a href="#compilar-desde-el-código-fuente">Compilación</a>
</p>

---

## Descarga e instalación

Los APK firmados se publican en [GitHub Releases](https://github.com/mauryyy9404/AniZen/releases).
Elige el APK universal de tu dispositivo si no conoces su arquitectura.

| Dispositivo | APK universal |
| --- | --- |
| Teléfono o tablet Android | `AniZen.apk` |
| Android TV o Fire TV | `AniZen_tv.apk` |

Tras instalarlo, puedes consultar nuevas versiones desde **Ajustes → Acerca de → Buscar actualizaciones**.

## Capturas

La ficha móvil muestra el filtro actual de relleno. Las demás capturas ilustran pantallas de compilaciones anteriores.

### Móvil

<table>
  <tr>
    <th width="33%">Inicio</th>
    <th width="33%">Explorar</th>
    <th width="33%">Ficha del título</th>
  </tr>
  <tr>
    <td><a href="showcase/mobile/home.webp"><img src="showcase/mobile/home.webp" width="100%" alt="AniZen mobile home with featured anime and continue watching" /></a></td>
    <td><a href="showcase/mobile/discover.webp"><img src="showcase/mobile/discover.webp" width="100%" alt="AniZen mobile anime discovery and search screen" /></a></td>
    <td><a href="showcase/mobile/episodes.jpg"><img src="showcase/mobile/episodes.jpg" width="100%" alt="Ficha móvil de AniZen con el filtro para ocultar relleno" /></a></td>
  </tr>
</table>

<p align="center">
  <strong>Reproductor móvil</strong><br /><br />
  <a href="showcase/mobile/player.webp"><img src="showcase/mobile/player.webp" width="92%" alt="AniZen native mobile video player controls" /></a>
</p>

### Android TV y Fire TV

<table>
  <tr>
    <th width="50%">Inicio con control remoto</th>
    <th width="50%">Ficha y lista de episodios</th>
  </tr>
  <tr>
    <td><a href="showcase/tv/home.webp"><img src="showcase/tv/home.webp" width="100%" alt="AniZen home screen on Android TV" /></a></td>
    <td><a href="showcase/tv/details.webp"><img src="showcase/tv/details.webp" width="100%" alt="AniZen anime details and episode list on Android TV" /></a></td>
  </tr>
</table>

<p align="center">
  <strong>Reproductor para control remoto</strong><br /><br />
  <a href="showcase/tv/player.webp"><img src="showcase/tv/player.webp" width="92%" alt="AniZen fullscreen Android TV player controls" /></a>
</p>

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
`AniZen-private` next to the checkout. To use another folder, set `ANIZEN_PRIVATE_DIR` to its
absolute path. Resolve `storeFile` in `keystore.properties` relative to that private folder
or use an absolute path. See [Distribution security](docs/SECURITY.md).

### Publish updates

AniZen checks [GitHub Releases](https://github.com/mauryyy9404/AniZen/releases) in the background
and from **Settings → About → Check for updates**. It offers a downloadable APK for the installed
mobile or TV flavor.

1. Increase `appVersionCode` and `appVersionName` in `app/build.gradle.kts`.
2. Build and verify the signed APKs. In GitHub, publish a stable release tagged with the matching
   version, for example `v1.0.1+98`. The number after `+` is the APK version code. A tag such as
   `v1.0.1` is also supported when the display version increases.
3. Attach the original build outputs for the forms you distribute. The universal assets are
   `AniZen.apk` for mobile and `AniZen_tv.apk` for TV. You can also use the ABI variants
   `AniZen_arm64-v8a.apk`, `AniZen_armeabi-v7a.apk`, `AniZen_tv_arm64-v8a.apk`, and
   `AniZen_tv_armeabi-v7a.apk`.

Other distributions can override `ANIZEN_RELEASES_REPOSITORY` with their own public GitHub
`owner/repository` pair. Android's installer handles the user confirmation and signature check.

### Project map

| Path | Purpose |
| --- | --- |
| `app/src/main/java/com/anizen/data` | Models, provider catalog, storage, and sync |
| `app/src/main/java/com/anizen/data/remote` | AniList, MAL, and provider clients |
| `app/src/main/java/com/anizen/ui` | Compose screens and player UI |
| `showcase/mobile` and `showcase/tv` | Optimized screenshots used in this README |
| `docs/` | Privacy, diagnostics and provider development notes |

</details>

## Créditos y licencias

AniZen está basado en [Anilili de sanilili](https://github.com/sanilili/Anilili).
El aviso original y la licencia MIT No Attribution están en [LICENSE](LICENSE).
El motor torrent tiene sus [avisos y código fuente correspondiente](app/src/main/assets/torrent-engine-licenses/SOURCE.md).
El índice de relleno incluye su [atribución y licencia](app/src/main/assets/licenses/filler-index.txt).

## Sobre el proyecto

AniZen es un proyecto independiente que consulta servicios de catálogo y fuentes externas en
tiempo de reproducción. La disponibilidad depende del proveedor y de la región.
