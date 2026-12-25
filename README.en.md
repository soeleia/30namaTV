# 30namaTV

**English** · [فارسی](README.md)

An unofficial Android TV app for watching 30nama, written in Kotlin on Android's own TV toolkit (Leanback and Media3). Everything works with the remote, in Persian or English.

**This is not the official 30nama app, and 30nama has not made or endorsed it.** Subscription content needs a 30nama account and subscription. The app runs on Android 6.0 and later.

[![Android TV build](https://github.com/soeleia/30namaTV/actions/workflows/android.yml/badge.svg)](https://github.com/soeleia/30namaTV/actions/workflows/android.yml)

## Features

- **Home** draws at once from the last saved copy, then refreshes without moving you. 30nama's featured titles page left and right at the top, and the remote's play key starts the one in view.
- **Settings > App** lets you skip the opening logo with **Instant start** and choose the first row on Home. Save frequently used catalogue filters from the filters menu.
- **Quick actions.** Hold OK on any poster for More info, adding it to or removing it from your three lists (Favorites, Watchlist, Notify me), and the trailer. On Continue Watching, the same menu removes a title from the row.
- **Search** has its own Persian keyboard for TVs without one, opened by **Persian keyboard** beside the box. An empty box shows recent searches and 30nama's suggestions.
- **Catalogue.** Movies, Series and Anime can be filtered by genre, country, minimum IMDb score and decade, and sorted six ways. Home's genre row lists every genre and leads to the full genre page.
- **Trailers** play in the app: from Aparat in Iran (no VPN needed, often with Persian subtitles), from YouTube elsewhere, each falling back to the other. Hold OK on **Trailer** to pick the source. YouTube trailers need a WebView from 2019 or later.
- **Player.** Above the seek bar there is only the title's poster and name; below it, the elapsed time, the length and when it ends. Left and right skip five seconds, faster while held. A film's opening loads while its title page is open and the next episode's during the credits, and **Settings > Playback > Preload** keeps more of the film on the TV's storage ahead of time.
- **Quality & Speed > Playback diagnostics** shows the current video resolution, track bitrate, seconds buffered, decoder and dropped frames. It also estimates how long you can keep watching if the connection drops and whether the buffer is growing. **Settings > Playback > Adaptive preload** adjusts how far ahead the player loads within your Preload limit.
- **Resume** picks up where you left off. The TV keeps its own exact position for each title, because 30nama's saved point can lag behind. A title picked up partway offers **Start from the beginning** for its first ten seconds.
- **Episodes** carry a check once watched, and a progress bar with the minutes left while partway through. Hold OK on an episode to jump by number or mark an episode or a season watched or unwatched. These marks stay on this TV and clear on sign-out. **Settings > Account > Hide episode spoilers** hides the names and pictures of unwatched episodes.
- **Private viewing** under **Settings > Account** stops new progress from being saved locally or sent to 30nama and hides the app's Play Next entries. 30nama still receives stream requests.
- **Subtitles.** The player's Audio & Subtitles menu has three tools:
  - **Find subtitles** searches SubSource for the film or exact episode, plus SubDL and OpenSubtitles if you add their keys. It lists Persian first, and the best match for the playing file first, and loads your pick without stopping playback.
  - **Make Persian subtitles** translates the English subtitle into natural Persian with Claude, OpenAI or Gemini. It takes a few minutes while the film keeps playing, then switches itself on. After an interruption, select it again with the same English subtitle and model. The TV reuses every completed batch.
  - **Subtitle timing** shifts a subtitle that is out of sync earlier or later in quarter-second steps.

  To learn a language, turn on **Second subtitle** under **Settings > Subtitles**. It adds a line under the main subtitle in Persian, English, Spanish, French, German, Italian, Turkish, Arabic, Korean or Japanese. When 30nama doesn't have that language, the app looks for it on the subtitle sites by itself. If they don't have it either and you've added a Claude, OpenAI or Gemini key, the player offers to make it with AI, and asks you to confirm the estimated cost first. The player's menu can also find another one, make one with AI, or shift its timing.

  Persian subtitles show Persian ی, ک and digits, and old Windows-1256 files and files typed for left-to-right players display correctly.
- **TV home screen.** Continue Watching also appears in the launcher's Play Next row, so you can resume without opening the app. A finished episode gives way to the next one. When a series you watch, or have on Notify me, gets a new episode, the row says so and its Continue Watching poster shows "New episode".

## Install

Download `30namaTV.apk` from [Releases](https://github.com/soeleia/30namaTV/releases). On the TV, allow your file manager to install apps and open the APK, or install it from a computer with ADB:

```sh
adb connect YOUR_TV_IP:5555
adb -s YOUR_TV_IP:5555 install -r 30namaTV.apk
```

If you have one of the early test builds and the new APK won't install over it, uninstall it first. That also clears its settings and sign-in.

## Updates

On Android 6, open **Settings > App > App update** to download a release manually.

On Android 7 and later, whenever home opens and six hours have passed since the last check, the app looks for a new release on GitHub and downloads it in the background. Once it's ready, home shows "Version … is ready" with **Install** at the top. If you dismiss it, a red dot stays on **Settings** until you install it from **Settings > App > App update**.

Android asks you to confirm the install, and the first time it may ask you to allow installs from this app. The app only installs an APK with the same package name and signing key and a newer version.

## Optional services

Browsing and 30nama playback need no keys. A few extras use API keys from other services, which each viewer enters:

- **TMDB** adds Trending This Week, More Like This, title logos, YouTube trailers, episode stills and Persian names for titles 30nama has none for. Its API key and its read access token both work.
- **SubDL** and **OpenSubtitles** add more results to **Find subtitles**. A free OpenSubtitles key downloads five subtitles a day.
- **Claude**, **OpenAI** and **Gemini** power **Make Persian subtitles**; pick one under **Settings > Services > Model**. Approximate cost for a two-hour film:
  - Claude Opus 5.5, the most faithful Persian of those tested, or Opus 5.6: $0.92
  - Claude Sonnet 5.5 or 5.6: $0.46
  - GPT-6.1 Sol or GPT-6.2 Sol: $0.46
  - GPT-6 Astra: $2.30; GPT-6.3 Astra: $1.84
  - Gemini 3.8 Flash or Gemini Helium: free within Gemini's free tier, then $0.35; 3.8 Flash slips more often than Claude
  - Gemini Neon: $0.69; Gemini Carbon: $0.92. Neither has a free tier
  - Newer models show up in the list by themselves once that service's key is in. The app doesn't know their price and says so before it translates

  Until you pick one, the first service with a key translates, in that order, with Opus 5.5, GPT-6.1 Sol or Gemini 3.8 Flash. Costs go to your own account, and the result stays on the TV, so watching again is free. These services refuse connections from Iran without a VPN.

Before translation starts, the player shows an estimate and asks for confirmation. You can stop a translation and resume later. Requests already sent may still be billed.

Saved keys are encrypted. You can replace or clear a key. At sign-out, you can remove your keys or keep them for the same account. If an older installation had no identifiable account at upgrade, re-enter your keys. Keys added as a guest are shared by guests on that TV.

To add a key, open **Settings > Services** and choose the service. The QR code opens the provider's key page on your phone. Enter the key on the TV using its keyboard, the paired Google TV remote keyboard, or **Paste**.

## Development

Building, checks and releases are covered in [DEVELOPMENT.md](DEVELOPMENT.md).

## Screenshots

| | |
|:-:|:-:|
| ![Home: the billboard of 30nama's featured titles](docs/screenshots/home-fa.png)<br>Home | ![Home rows: each poster with its title, year and IMDb score](docs/screenshots/home-rows-fa.png)<br>Home rows |
| ![Interstellar's title page with Play and Trailer](docs/screenshots/title-fa.png)<br>Title page | ![Interstellar's trailer from Aparat in the app's player](docs/screenshots/trailer-fa.png)<br>Trailer, played in the app |
| ![The player resuming Tears of Steel, with Start from the beginning on offer](docs/screenshots/player-fa.png)<br>Resume | ![The same player in English, laid out left to right](docs/screenshots/player-en.png)<br>Player in English |
| ![Audio & Subtitles with Make Persian subtitles](docs/screenshots/subtitles-ai-fa.png)<br>Make Persian subtitles | ![Make Persian subtitles under way while the film plays](docs/screenshots/subtitles-ai-progress-fa.png)<br>Translation under way |
| ![Search for جوکر typed on the app's Persian keyboard](docs/screenshots/search-keyboard-fa.png)<br>Search with the Persian keyboard | ![Movies narrowed to the 2010s and IMDb 8+](docs/screenshots/catalogue-filters-fa.png)<br>Movies, filtered |
| ![Categories and genres](docs/screenshots/genres-fa.png)<br>Categories and genres | ![Settings, Services: TMDB, the subtitle sites and the translation models](docs/screenshots/settings-services-fa.png)<br>Settings: services |

Captured on an Android emulator ([details](DEVELOPMENT.md#screenshots)). The player screens play Blender's open film [Tears of Steel](https://mango.blender.org/) (CC BY 3.0, Blender Foundation; poster from [Wikimedia Commons](https://commons.wikimedia.org/wiki/File:Tos-poster.png)).

30nama's name and logo belong to 30nama. Publishing this app implies no affiliation with 30nama and no license to reuse its branding, and third-party fonts keep their owners' rights.
