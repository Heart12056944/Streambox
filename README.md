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

minSdk 25 (Android 7.1 / Fire OS 6), targetSdk 35.

## Fire TV

The same APK runs on Fire TV sticks and boxes with **Fire OS 6 or newer** (not Vega OS models).
On a TV it switches to a layout for the remote; nothing changes on phones.

Easiest: turn on *ADB debugging* in the Fire TV's developer options, then in Streambox on a phone choose
*Settings → Install on a Fire TV*. Or with Downloader:

1. On the Fire TV: *Settings → My Fire TV → About*, press the device name 7 times.
2. Install **Downloader** from the Appstore, then turn it on in *My Fire TV → Developer options → Install unknown apps*.
3. In Downloader, enter the APK address below.
4. Open Streambox, pick **Set up from your phone**, and scan the code.

Remote, while something plays: OK shows the controls, up/down changes channel, left/right skips in a movie,
☰ opens presets, Back leaves. Everywhere else, ☰ opens search and ⏯ adds what you're on to favourites (or saves an alert, for an upcoming show).

## Multiscreen

Search by channel or by program, or add from the TV guide:

- **Remote:** fast-forward asks which place, rewind uses an open place or replaces the oldest one.
- **Phone:** hold a program down, then Add to multiscreen.
- **PC:** right-click a program, then Add to multiscreen.

Programs that haven't started are queued: the place switches to each one when it starts, while multiscreen is open. Just before, it asks: Keep watching puts the switch off for 15 minutes, and no answer lets it switch. A picture's menu shows its queue. Double-click a picture (double tap, or OK twice) to fill the screen with it, and Back or Escape for all of them again.

Inside multiscreen, the guide opens under the pictures and changes the one you're on.

## Subtitles

Movies and shows get subtitles by themselves, from [OpenSubtitles.com](https://www.opensubtitles.com), when they have none of their own in your language. Downloads on the phone and TV get theirs when they finish, saved beside the movie, so they work without internet.

- **Settings > Find subtitles for movies and shows**: the language, or Off. It starts as your device's own.
- While watching, **Subtitles & audio** turns them on or off (it remembers), moves them half a second earlier or later, and tries another version if they don't match.
- **Downloads > Get subtitles** gets them for everything you downloaded before. If the day's limit runs out, the rest follow by themselves over the next days.
- OpenSubtitles allows 5 downloads a day, or 20 with a free account, which you can sign in to under Settings. Each one is only downloaded once.
- Not while casting to a Chromecast. A Fire TV with Streambox finds its own.

Building it yourself: make a free API key at opensubtitles.com (API consumers) and add it to the repo's Actions secrets as `OPENSUBTITLES_KEY`. Without it this part is off.

## On a poor connection

- **Weak Wi-Fi** (Settings, off to begin with) plays live channels up to about 20 to 30 seconds behind, so short dropouts don't show. Channels your provider only sends as they happen get there little by little: the phone and TV play 5% slower for a few minutes, and the PC waits some seconds first.
- After a freeze it saves up more before going on, each time a little longer.
- A connection that goes silent is replaced after about 8 seconds, and a movie carries on from where it was.
- Channels sent in several qualities go down when the connection can't keep up, and back up when it can. Most providers list the qualities as separate channels instead; then pick the SD or HD one.
- Movies load minutes ahead, as far as there's memory for it.

## Pausing and rewinding live channels

Live channels can be paused, rewound and fast-forwarded, as far back as when you opened the channel (within the space there is). The app saves the channel to temporary storage as it plays, over the one connection it already has, and deletes it when you leave.

- **Remote, at full screen:** play/pause, rewind and fast-forward. In multiscreen that goes for a picture you've made full size.
- **Remote, in lists and guides:** the same buttons keep their other jobs (favourites, adding to multiscreen).
- **PC:** Space, Left and Right, or the buttons.

## Small window

Going back from a channel or multiscreen leaves it playing in a small window: over the lists on a phone (drag it anywhere), beside them on a TV (press Right), and as a window of its own on a PC. It has Full screen, Swap (multiscreen) and Stop buttons. Stop ends playback and closes every connection to the provider. Settings can turn the small window off.

On a TV and a PC, a list beside the small picture shows every channel with the same game or show on, from the guide and from games written in channel names ("Bruins @ Blackhawks" counts as "Chicago Blackhawks vs. Boston Bruins"). Choose one to switch to it, and choose it again for full screen. With multiscreen it follows the picture you're hearing.

## Windows and Linux

- **Windows 10/11:** https://github.com/Heart12056944/Streambox/releases/latest/download/Streambox-Windows-Setup.exe
- **Linux:** https://github.com/Heart12056944/Streambox/releases/latest/download/Streambox-Linux.AppImage (mark it executable, then open it)

The code is in `desktop/` (Python and Qt). `desktop/test_app.py` runs the real window against `smoke/server.py`.

## Playing on the TV from a phone

Open Streambox on the TV, press the cast button in Streambox on the phone and pick the TV. The first time, type
the code the TV shows. After that, whatever you choose on the phone plays on the TV. The two talk directly
over your Wi-Fi (TV port 47815, plain http), so only use this on a network you trust.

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
| Downloads | — | Movies/episodes, one at a time in the background, into the app's own folder |
| Settings | — | Live format HLS (.m3u8) or MPEG-TS (.ts), 24-hour clock, refresh lists |

| Multiscreen | — | 2 to 4 live channels at once, with sound from one. Each uses one of your provider's connections |

| Recording | — | Record a live channel now, or schedule it from the guide or search. Uses one provider connection; kept with Downloads |
| Your own categories | — | Long-press a channel (hold OK on a TV) to put it in a category such as Hockey |

Live TV extras: swipe up/down on the video (or the ▲▼ buttons, or channel up/down keys) to change channel.

## Project layout

```
app/src/main/java/com/streambox/app/
  MainActivity.kt        navigation between screens
  data/Xtream.kt         Xtream Codes API client (player_api.php), EPG, stream URLs
  data/Prefs.kt          profiles, favourites, recents, settings (SharedPreferences)
  data/Repo.kt           shared OkHttp + per-profile client cache
  data/Downloads.kt      download queue (WorkManager)
  data/TvLink.kt         the TV's side of playing from a phone
  data/Pairing.kt        setting up a TV by QR code
  Tv.kt                  remote-control helpers, used only on a TV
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

**https://github.com/Heart12056944/Streambox/releases/latest/download/Streambox-phone.apk** (phones and tablets, updates itself)

**https://github.com/Heart12056944/Streambox/releases/latest/download/Streambox.apk** (Fire TV and other TVs)

Open the downloaded file to install. With the signing secrets set (below), newer builds
install over older ones as updates and keep your profiles and favourites.

### Signing secrets (one time)
Repo **Settings → Secrets and variables → Actions → New repository secret**:
- `SIGNING_KEYSTORE_B64` — the keystore file, base64-encoded
- `SIGNING_PASSWORD` — its password (key alias: `streambox`)

To start a build by hand: Actions → Build APK → **Run workflow**.
