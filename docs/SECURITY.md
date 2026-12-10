# Distribution security

AniRin uses the application ID `com.anirin`. Android installs it separately from the previous
`com.anizen` app, with its own local data and accounts. Future AniRin updates preserve that data
when they use the same application ID and signing key. Never distribute `keystore/`,
`keystore.properties`, `local.properties`, a signing
key or the development workspace. The certificate embedded in an APK is public; its private key
is not included. Keep a separate private backup of the signing key for future updates.

The default publisher folder is `AniRin-private`, a sibling of the checkout. Keep
`keystore.properties`, the referenced signing key and `publisher.properties` there.
`ANIRIN_PRIVATE_DIR` can point to a different private directory.
Gradle also recognizes the existing private folder and its previous property names, so it can
still sign builds without moving the private key.

## Protections

- Release disables app/JNI/WebView debugging and benchmark intent controls.
- Private developer OpenSubtitles/TMDB environment credentials are excluded from release
  BuildConfig. Both were unset in the checked project, so current provider playback and catalogue
  behavior are preserved. These optional integrations need a separate distribution design before
  enabling developer-funded credentials for other users; APK obfuscation cannot hide a secret.
- `verifyReleaseInputs` runs before each release build and rejects signing/configuration files
  accidentally added to packaged assets or raw resources.
- Android cloud backup and device transfer exclude app data, including login/cookie storage.
  The app's explicit manual backup and encrypted TV pairing flows remain available.
- OAuth callbacks retain their state/PKCE checks. Unexpected Discord callback URLs are discarded.
- Remote WebViews cannot access local file/content storage, file-origin cross-origin access or
  geolocation. JavaScript, media playback, remote cookies and provider headers are preserved.
- Bridge reports have size/numeric bounds. A media URL discovered by a remote frame must use
  HTTP(S), contain no userinfo/control characters, and not target a local literal address.
  This does not constitute complete DNS-rebinding or redirect-based SSRF protection.
- Diagnostics redact credentials, Basic/Bearer authorization, API keys and OAuth callbacks.
  Error codes remain useful. Screenshots are user-selected and are not automatically redacted.
  The exported launcher shortcut now asks for confirmation before creating a report in Downloads.
- OkHttp 4.12.1 carries the certificate-distrust security patch for devices without updated Google
  Play Services, while retaining the existing Android/API compatibility line.

## Network destinations and diagnostic sharing

- Home and search use AniList for catalogue data, including in local mode. Search terms
  and title IDs can be sent to the catalogue API. An active list session also authorizes
  requests to its own service. Simkl receives title IDs and viewing progress when linked.
- The update checker sends an unauthenticated request to GitHub Releases for the configured
  public repository. The request carries the app version in its user agent. Opening an offered
  APK uses the system browser.
- Playback can contact the selected provider and its media hosts. Miruro hosts remain
  dependencies for Miruro-backed providers. AnimeRift uses Firebase Installations,
  Firebase Remote Config and its gateway when the provider initializes a session.
  Torrent playback can contact indexers, trackers and peers.
- Diagnostic reports are generated locally. Sharing uses the Android chooser.
  The copied Debug provider report keeps stream hosts and omits URL paths, queries,
  credentials and magnet identifiers. It still includes the title ID and episode.

### Mobile Debug verification

On a clean, signed-out Samsung Galaxy A55 installation, an app-filtered capture
showed AniList's GraphQL and image hosts and jsDelivr during launch and search.
The jsDelivr requests matched the public metadata index, including the dub index.
Opening and playing Ao no Hako episode 1 added catalogue helpers, provider lookups
(including AnimeTosho) and video hosts for AnimeAV1. MAL and Simkl synchronization
were verified separately on the linked test installation.

The diagnostic shortcut produced a local ZIP and opened the Android chooser.
An initial run also restarted the main process via the reminders receiver and
refreshed the dub index. A repeat in a fresh capture recorded no outbound
connections attributed to AniRin during report creation or chooser display.

The capture identifies destinations, without decrypting TLS. It covers the
tested flows and does not enumerate every provider, redirect or BitTorrent peer.

## Verify the final APK

### Publisher-owned OAuth registrations

New sign-ins use the publisher's public application identifiers. Set the identifiers for the
services this build should offer in private `publisher.properties`, the user Gradle properties file
(`%USERPROFILE%\.gradle\gradle.properties` on Windows) or as environment variables with the same
names. Omit a service to disable new sign-ins for it. Local profiles, viewing history, lists and
downloads work with every identifier absent.

| Gradle property or environment variable | Registration and redirect |
| --- | --- |
| `ANIRIN_ANILIST_CLIENT_ID` | AniList app using implicit grant, with the redirect URL `http://localhost`. |
| `ANIRIN_MAL_CLIENT_ID` | MyAnimeList app with public Android client type and redirect URL `https://localhost`. The app uses MAL's plain PKCE challenge. |
| `ANIRIN_SIMKL_CLIENT_ID` | Simkl AUTH V2 public client, with mobile/browser PKCE and redirect URL `com.anirin://auth/simkl`. |
| `ANIRIN_SIMKL_DEVICE_CLIENT_ID` | Separate Simkl AUTH V2 registration of type TV, devices & command line for PIN sign-in. No redirect URL is used. |
| `ANIRIN_DISCORD_APPLICATION_ID` | Discord public application with presence scopes enabled. Register `discord-<application-id>:/authorize/callback` and `http://127.0.0.1/discord/callback` for the browser and in-app fallback, respectively. Upload your own presence assets if you want branded artwork. |

Use the same AniList and MyAnimeList registrations on the phone and TV for sign-in pairing, and the
same MyAnimeList registration on both ends if you use the optional login hand-off in an encrypted
backup. Android Debug and Release have different installation IDs. When both builds are installed
and Android offers a callback app picker, choose the variant that started the login.

Only public application IDs go into BuildConfig. Never put an OAuth client secret, private key or
user token into Gradle build fields or app resources. Owning an application registration and enabling
its capabilities must be done in that service's developer portal.

**Updating an existing installation.** AniList and MyAnimeList sessions remain usable as before.
MyAnimeList refreshes an existing grant with its issuing client ID, including legacy tokens. To move
an existing list-service account to the publisher's registration, disconnect it and sign in again.
Simkl and Discord only activate grants issued for the configured registration. Older grants without
an issuer and grants from a different registration stay in encrypted storage until replaced by a
new sign-in. Re-authorizing does not migrate a grant between applications. Use the account's
authorized-apps settings if you also want to revoke the old grant.

References: [AniList OAuth](https://docs.anilist.co/guide/auth/),
[Simkl authentication](https://api.simkl.org/authentication),
[Discord Social SDK authentication](https://discord.com/developers/docs/social-sdk/authentication).

### Artifact inspection

After compiling the release, run from the project folder:

```powershell
.\scripts\verify-release-apk.ps1 -Apk app/build/outputs/apk/mobile/release/AniRin.apk
.\scripts\verify-release-apk.ps1 -Apk app/build/outputs/apk/tv/release/AniRin_tv.apk
```

The PowerShell 5.1-compatible script uses the installed Android SDK and Java, verifies the signature
against the existing AniRin release certificate and checks the release package,
rejects debug/test APKs and unexpected permissions, checks the compiled backup and network
policies and private files,
and prints APK/certificate SHA-256 fingerprints without printing certificate subject details.
It does not upload the APK. Verify newly generated APKs; an older APK does not contain source fixes.
The trusted certificate SHA-256 is `8084f0e0430f625eb375a1a5c10fb7f43592be851fe5839df818656f64d18589`.
This fingerprint is public. It does not expose the signing key or password. A deliberate signing-key
change requires reviewing this pin and update compatibility; do not replace it to accept an unknown APK.

## Limits

Local profiles keep separate diagnostic events and crash logs. Legacy shared logs
are excluded from profile reports. Android's package-wide exit history is excluded
when profiles are active. On shared installations, open the intended profile and
create the report from Settings. Copies already saved to Downloads remain visible
at the device level.

A separate Debug installation on the LG G7 verified both generated ZIPs with
distinct profile events and a legacy shared event. Each ZIP contained its own
event only. A simulated interruption after one incoming account file was restored
also preserved both profiles' synthetic ownership markers.

A follow-up on the LG G7 used two AniList accounts. The second profile showed
the AniList login form after the switch. Each profile restored its own encrypted
session file and refreshed its list after switching away and back. Signing out
of the second profile left the first profile signed in and able to refresh.
The browser check covered the AniList sign-in page. Shared caches were outside
this device test.

These checks are not an independent penetration test, complete dependency audit or a guarantee
that remote provider pages are safe or continuously available. WebView/TLS also depend on the
device's OS and installed WebView provider. An old or rooted device has weaker protections;
legacy devices keep the existing private-storage encryption fallback when Keystore is unavailable.
No universal playback guarantee can be established with unit tests alone: verify SUB/DUB, seek,
subtitles, login and TV pairing using the final release on the devices intended for distribution.

References: [Android WebView bridge risks](https://developer.android.com/privacy-and-security/risks/insecure-webview-native-bridges),
[Android exported components](https://developer.android.com/privacy-and-security/risks/android-exported),
[OkHttp 4.x security patch](https://lysine.dev/okhttp/changelogs/changelog_4x/#version-4121).
