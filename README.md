# Streambox — Android IPTV player

A native Android player for **Xtream Codes** IPTV logins (server URL + username + password),
laid out like the app in your screenshots. Kotlin, Jetpack Compose, Media3/ExoPlayer.

No channels or logins are bundled. You add your provider's details on first launch.

## Build & install

1. Install **Android Studio** (Ladybug or newer).
2. *File → Open…* and pick this `Streambox` folder. Let Gradle sync (it downloads Gradle 8.14.3,
   AGP 8.7.3, Kotlin 2.1.0, Compose, Media3, etc.).
3. Plug in your phone with USB debugging on and press **Run ▶**.
   Or build an APK: *Build → Build App Bundle(s)/APK(s) → Build APK(s)*, or from a terminal:
   `./gradlew assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`

minSdk 26 (Android 8.0), targetSdk 35.

## What's in it

| Screen | Matches screenshot | Notes |
|---|---|---|
| Select IPTV Profile | ✔ | Edit (blue), star = open on launch (yellow), delete (red), `+` FAB |
| Edit IPTV Profile | ✔ | List name, server URL, username, password with eye toggle. Save checks the login first |
| Home | ✔ | Profile name + "Expires: …" from the panel, LIVE TV / MOVIES / SERIES tiles (movie & series tiles are collages of your newest posters), Downloads + Replay |
| Live TV Categories N | ✔ | All, Favorites (n), Recently watched, then the provider's categories |
| Channel list | ✔ | Logo, name, now-playing in blue, next 3 in grey ("No EPG info" when none). Search, favourites filter, sort, list/grid toggle. Long-press = favourite. Yellow focus border for remotes/keyboards |
| Player | ✔ | Back button, heart, logo + name + "Next: …" bar, guide, play/pause, aspect ratio (Fit/Zoom/Stretch), subtitles & audio tracks |
| Picture-in-picture | ✔ | PiP button, plus auto PiP when you press Home while playing |
| Movies / Series | — | Poster grids, movie page, series page with season chips and episodes (auto-plays next episode) |
| Replay | — | Catch-up for channels where your provider has archive enabled |
| Downloads | — | Movies/episodes via Android DownloadManager into the app's own folder |
| Settings | — | Live format HLS (.m3u8) or MPEG-TS (.ts), 24-hour clock, refresh lists |

Live TV extras: swipe up/down on the video (or the ▲▼ buttons, or channel up/down keys) to change channel.

## Project layout

```
app/src/main/java/com/streambox/app/
  MainActivity.kt        navigation between screens
  data/Xtream.kt         Xtream Codes API client (player_api.php), EPG, stream URLs
  data/Prefs.kt          profiles, favourites, recents, settings (SharedPreferences)
  data/Repo.kt           shared OkHttp + per-profile client cache
  data/Downloads.kt      DownloadManager wrapper
  ui/                    Compose screens + shared components/theme
  player/                PlayerActivity (ExoPlayer, PiP) and the overlay UI
```

## Notes

- Logins are stored in the app's private storage on the phone. For more protection,
  swap `Prefs` over to EncryptedSharedPreferences or the Android Keystore.
- Cleartext http is allowed (`res/xml/network_security_config.xml`) because many panels don't use https.
- Large panels (50k+ movies) load the full list once per session and keep it in memory.
  Use ⋮ → *Refresh* on the home screen to reload.
- If live channels won't start, switch the stream format in Settings.

## Get the APK without Android Studio

Every push to `main` builds the app on GitHub and publishes it as a release.
On your phone, open this link to download the newest version:

**https://github.com/Heart12056944/Streambox/releases/latest/download/Streambox.apk**

Open the downloaded file to install. With the signing secrets set (below), newer builds
install over older ones as updates and keep your profiles and favourites.

### Signing secrets (one time)
Repo **Settings → Secrets and variables → Actions → New repository secret**:
- `SIGNING_KEYSTORE_B64` — the keystore file, base64-encoded
- `SIGNING_PASSWORD` — its password (key alias: `streambox`)

To start a build by hand: Actions → Build APK → **Run workflow**.
