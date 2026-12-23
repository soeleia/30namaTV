# Performance evidence

## Measure an existing install

Open 30namaTV on an already connected TV. The [benchmark script](../scripts/tv-benchmark.py) reads Android system counters without launching or stopping apps, sending keys, installing anything, resetting counters or changing playback. It saves only numeric metrics and fixed labels, including the Android API level, app version code, available RAM, online CPU cores and display configuration. Raw system dumps, device serials, playback positions and title names stay out of the report.

```sh
python3 scripts/tv-benchmark.py --self-test
python3 scripts/tv-benchmark.py --serial YOUR_TV_IP:5555
python3 scripts/tv-benchmark.py --serial YOUR_TV_IP:5555 --duration 60 --interval 5 --output browse.json
python3 scripts/tv-benchmark.py --serial YOUR_TV_IP:5555 --duration 3600 --interval 30 --output playback.json
```

The self-test uses synthetic dumps and works without adb. The second command prints one snapshot. For a series, choose a new local file each time. The sampler uses the adb executable on PATH or in the Android SDK and skips missed intervals on slow devices. Unsupported readings are null or absent.

1. Use the same physical TV, release build type, language, account mode, network and cache conditions for each comparison. Record the model and build separately. Start with a settled home snapshot.
2. During the browsing run, move between the same rows, open the same long series, then return to home. Compare the share of janky frames. Each interval uses counter differences within one process and graphics stats period. A restart, counter reset or missing reading skips the interval. The p50, p95 and p99 frame times are cumulative [Android UI measurements](https://developer.android.com/tools/dumpsys), including earlier frames. Video decoder drops are separate.
3. During playback, use the same title, quality and playback speed. Compare sampled peak PSS, PSS after returning home, and the number of samples in each media session state. Short stalls can fall between samples. Record first-frame delay, seek delay, dropped frames, estimated connection speed and seconds ready ahead from **Quality & Speed > Playback diagnostics**. Playback changes real watch history unless private viewing is enabled.
4. On Android 15 and later, `launch_history` lists available [system startup records](https://developer.android.com/reference/android/app/ApplicationStartInfo) with a launch and first app frame. These may predate the run. Compare cold launches separately from warm or hot launches. On older TVs, time the interval from selecting the launcher icon to the first responsive home selection with an external stopwatch. Keep that measurement separate from time to first frame.

Repeat each run three times. Report the median and range, along with missing readings. Sampling itself adds load, especially on older TVs. Keep intervals identical across builds.

## 2026-12-23 Starting and buffering films

On a simulated connection like the one to 30nama's video server that day, a film played **10.8x sooner** after Play, 24 seconds were ready **2.0x sooner** and a seek past all that was fetched played on **1.4x sooner** than in 1.5.16.

| Elapsed time, ms | 1.5.16 | After |
| --- | ---: | ---: |
| Playing after Play | 2,460 (1,845 to 2,691) | 228 (156 to 856) |
| 24 s buffered | 6,428 (5,459 to 7,325) | 3,214 (2,986 to 4,224) |
| From seek to new picture | 1,196 (1,187 to 1,216) | 770 (275 to 831) |
| From seek to playing again | 1,468 (1,453 to 1,508) | 1,060 (519 to 1,103) |

Medians and ranges of eight films per build, four on each of two emulators. Each time Play was pressed on the title page, 1.5 seconds after that had fetched what it fetches. The film starts once 2.5 seconds are ready. Neither build stalled. The seek went to 181 seconds, past everything fetched.

With the emulator posing as a TV, films played after 194 ms (166 to 370) against 3,152 ms (2,960 to 3,288). There the old build also fetched the stereo sound, dropped it and began again with the 5.1.

30nama's films keep their sound in files of its own, beside the picture's. The checks of 2026-12-14 below used a clip without that and missed that the parallel loading they measured never ran on a film. It looked for two requests in a row from one playlist, and the picture's and the sound's take turns. So while the memory buffer filled, films in 1.5.14 to 1.5.16 came one picture segment and one sound segment at a time. The clip is now laid out as the films are, and each check also counts the connections.

What changed:

- **Before Play.** Details fetches all three playlists the player goes through, the last two together. It used to fetch the first, and Play then waited for the others one after the other.
- **The opening on disk.** Then it fetches the segments that Play waits for, from where the film will start, and the subtitle. In 1080p that is about 1.7 MB for every title page opened, watched or not, and up to twice that for a film left late in a segment. With Data Saver on Details fetches nothing, and with preload off only the playlists. Play pressed before the opening is all there reads along with it, and leaving the page for anything else stops it. How fast it came counts as if the player had asked for it itself. Without that, a film on a connection slower than the last viewing's started sooner and then stopped for three seconds. Episode tiles take their frames after it.
- **No false start.** The player loads the first quality and sound listed before it chooses, and threw them away when it chose others. The playlist it gets now lists its choice first: the quality Auto will start in and, on a TV, the sound with the most channels.
- **Several segments at once.** Up to four of the picture and two of the sound, as many as will all be there by the time the film needs the next one, even if they share the viewer's own line. After a seek the first one has the line to itself, in a quality one connection can carry, and goes out over a connection that is already open. It used to wait for a new one.
- **Sound on disk.** The read-ahead used to save the picture alone, so an outage stopped the film where the memory buffer ended. It now saves both, for the film and for the next episode's first 30 seconds.

The other lines, a check each, in ms unless it says otherwise:

| Check | Measured | 1.5.16 | After |
| --- | --- | ---: | ---: |
| `streamheld` | Playing after Play | 5,054 (5,041 to 7,172) | 190 (155 to 423) |
| `streamheld` | 24 s buffered | 12,362 (11,160 to 17,456) | 9,503 (9,448 to 10,402) |
| `streamheld` | From seek to playing again | 1,418 (1,401 to 3,469) | 938 (925 to 1,018) |
| `streampinned` | Playing after Play | 5,509 (4,953 to 5,576) | 250 (143 to 386) |
| `streampinned` | 24 s buffered | 40,004 (39,386 to 40,033) | 20,222 (20,055 to 20,483) |
| `streampinned` | Stalled before that | 15,460 (15,423 to 15,595) | 0 (0 to 0) |
| `streamnarrow` | Playing after Play | 3,816 (3,667 to 5,090) | 330 (133 to 465) |
| `streamnarrow` | 24 s buffered | 13,564 (13,475 to 15,925) | 12,197 (11,923 to 12,756) |
| `streamnarrow` | From seek to playing again | 2,222 (2,200 to 2,242) | 1,767 (1,742 to 2,002) |
| `streamnear` | Playing after Play | 380 (298 to 606) | 196 (164 to 398) |
| `streamnear` | 24 s buffered | 1,224 (1,142 to 1,484) | 1,016 (960 to 1,325) |
| `streamopen` | Playing, left just before a segment ends | 3,320 to 3,331 | 551 to 583 |
| `streamopen` | Playing, Play pressed 1.8 s after the title answered | 1,831 to 2,662 | 711 to 726 |
| `streamopen` | Playing, line slower than the last viewing | 7,027 to 7,041 | 193 to 195 |
| `streamopen` | The same, left just before a segment ends | 9,772 to 9,842 | 253 to 261 |
| `streamopen` | Playing at double speed, a series | 3,272 to 3,291 | 192 to 253 |
| `streamoff` | Playing after Play, Data Saver on | 3,357 to 3,396 | 2,320 to 2,788 |
| `streamoff` | Playing after Play, preload off | 2,627 to 2,628 | 963 to 986 |
| `streamdisk` | 180 s on disk, paused | 30,112 (29,100 to 30,899) | 15,956 (15,467 to 16,691) |
| `streamdisk` | Connection lost, 40 s past the memory buffer | stops | plays on |
| `streamnext` | Next episode playing | 1,688 (1,610 to 1,757) | 167 (159 to 221) |
| `streamrefused` | 24 s buffered, two connections taken | 6,112 (5,490 to 6,284) | 3,717 (3,595 to 4,391) |
| `streamrefused` | 24 s buffered in 1080p, three taken | 39,849 to 39,946 | 26,077 to 26,079 |
| `streamrefused` | 24 s buffered in 1080p, every second new one refused | 39,369 to 40,549 | 27,474 to 32,874 |

Where the viewer's own line is the limit (`streamnarrow`, 4 Mb/s in all), fetching together brings nothing after the start, and takes no longer. What was fetched ahead is lost to a viewer who skips past it: the picture took 6.3 MB there by the end of the seek, against 5.1 MB. `streampinned` is 1080p at 3 Mb/s over connections that get 1.9 Mb/s each: one at a time can't keep up with it, several can.

`streamheld` gives each connection 1.9 Mb/s of a faster line, as a throttled route does. Auto goes by what several connections get together. There a film opens with about 12 seconds in 240p and goes on in 1080p, where 1.5.16 opened with four seconds in 720p, went down to 240p and stayed there. A film's first segment, and the first after a seek, still comes over one connection. Auto chooses those by what one connection gets and goes up from there. Going by all of them together, a seek took 6.3 seconds to play on. In a fixed quality (`streampinned`) seeks take as long as before.

`streamopen` opens films at the harder moments: left a second before a segment ends, with Play pressed while the opening comes, on a connection slower than the last viewing's, and a series watched at double speed. It fails if anything the title page fetched is left unplayed, or is fetched again.

The rest are connections that misbehave:

- `streamrefused` is a server that takes only two or three requests at once and answers any more with 403 or 503, or that refuses every second new connection for good, as when a VPN has several exits. When one is turned down the app halves how many it asks for at once, and adds one back after every ten that come.
- `streamsilent` is a connection that stops answering without a word, as when a VPN drops. The player waits two seconds for a segment that has stopped coming ahead of it and four for a playlist or for what the title page is fetching, then asks for it itself. With one connection dead, films played after 4 to 10 seconds, against 5 to 38 in 1.5.16. The player's own request over such a connection still waits out its 30 seconds, as before.
- `streamback` goes back five seconds, with the connection and without it. What has just played is on disk, so it plays in about 0.2 seconds either way, in the quality it had.
- `streamquiet` is a film that opens on black. Its small first segments say little about the connection, and a seek still goes to the quality that one connection can carry.

These are debug builds on two emulators with the same Android 16 phone image, run at the same moment on a busy host, with the real player, decoder and disk cache. The [stream checks](../app/src/androidTest/java/com/doxigo/tv30/StreamTiming.kt) answer the app's requests themselves, at the pace of a connection with that delay and speed, slow start included. The delay (140 ms a request, 560 ms for a new connection) was measured to the real server from one place. Its speed was not, as no film is free to stream signed out, nor was how it takes six connections at once. On a physical TV, compare **Quality & Speed > Playback diagnostics** instead.

Run on a disposable, signed-out emulator with FFmpeg on the host:

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
python3 scripts/tv-checks.py --serial emulator-5554 --check streamfar --check streamheld --check streampinned \
  --check streamnarrow --check streamnear --check streamoff --check streamdisk --check streamnext \
  --check streamback --check streamrefused --check streamsilent --check streamquiet \
  --check streamopen
```

## 2026-12-14 HLS playback

On a delayed test stream, the player buffered the first 24 seconds of video **2.40x faster**. Playback started **15% sooner**. Seeking to an uncached point barely changed.

| Elapsed time, ms | Before | After |
| --- | ---: | ---: |
| First frame | 342 (326 to 366) | 208 (198 to 275) |
| First frame and playing | 647 (625 to 680) | 547 (540 to 590) |
| Buffered through 24 s | 3,531 (3,511 to 3,578) | 1,472 (1,455 to 1,514) |
| From seek to new frame | 159 (146 to 165) | 153 (148 to 159) |
| From seek to playing again | 473 (458 to 481) | 464 (449 to 474) |

These are medians and ranges from nine warm launches per build, three runs of four launches with the first launch of each run excluded. The baseline includes the poster and episode changes below. Both debug builds ran on the same Android 16 arm64 emulator at 1920x1080. The experiment used the real player, decoder and disk cache, a prepared stream answer, a completed Details warmup and fresh segment URLs. Time spent on Details and getting the stream answer is outside the measured interval. The seek went to 180 seconds. The checks sampled playback every 10 ms and detected no stalls through the first 24 seconds buffered.

When Details used to warm a playlist, Play requested it again. It can now reuse the selected VOD or master playlist once for the same signed URL and session within 30 seconds. A quick Play can also share an outstanding stream request with Details. After the player is ready, up to three nearby segments can load alongside the current request. This only applies to whole, unencrypted TS segments on disk-backed VOD with preload enabled. Data Saver, short response times, slow transfers, seeks and failures limit or stop the extra work. The startup buffer and requested quality are unchanged.

The table isolates the foreground changes. At the 24-second mark, median video bytes read increased from 2,050,780 to 2,109,000. Extra requests can already be in progress when the user skips ahead or exits. Neither build requested a segment twice on this delayed link. After the disk changes, a repeat of the packaged check gave median times of 218 ms to a frame, 545 ms to playing and 1,455 ms to buffer through 24 seconds.

The stream checks used FFmpeg with libx264 to generate a 240-second, 320x180, 24 fps test pattern at a target of 600 kb/s, without audio, in two-second segments. A local OkHttp interceptor adds 120 ms per request and 6 ms per 8 KiB read on the delayed link. Each request gets its own bandwidth in this mode. The gains depend on the server and network allowing that concurrency. This test cannot establish a speedup for a physical TV, VPN or production CDN.

The shared-link check charges each 8 KiB read 45 ms per active request, plus the same initial 120 ms per request. Through 24 seconds buffered, the two runs went from 15.28 and 14.91 seconds to 13.73 and 13.47 seconds. The preview extractor now waits for spare buffer before opening automatically. Repeated segment requests fell from two to zero in both runs. Manual scrubbing can still open it immediately.

With preload set to 100% and playback paused as soon as it started, the player reached **180 seconds cached in 9.63 seconds**, down from **26.64 seconds** on the delayed link. Three runs per build ranged from 26.58 to 27.16 seconds before and 9.51 to 9.71 seconds after. The portion after the memory buffer filled fell from 8.46 to 2.92 seconds. Background read-ahead can download up to three segments together after the player's last writes finish. No segment was requested twice. The last batch ran slightly past the measurement point, so the check counted 14.75 MB compared with 14.43 MB before.

On the fast link (3 ms per request, no added read delay), median playback start was essentially unchanged at 564 versus 562 ms across nine warm launches each. Both builds used one request at a time. The separate Data Saver and zero-preload checks also stayed sequential.

In separate checks against the public Mux demo stream, the emulator dropped 0 of 2,300 frames during measured seeks after the foreground changes and 0 of 2,310 with the final changes. It loaded all 64 preview thumbnails in 12.3 and 15.7 seconds respectively. The first cached preview appeared 21 and 13 ms after the remote press. Both runs recovered after a six-second outage and played the buffer out during a permanent outage. These checks exercise behavior on a variable public network. The optimized release also launched and opened a guest poster in Details.

The checks behind these numbers are gone. Those of [2026-12-23](#2026-12-23-starting-and-buffering-films) took their place, with a clip laid out as real films are.

## 2026-12-14 poster and episode timings

Home used to format the billboard, synopsis and caption for every title before showing the rows. It now prepares the first seven captions in the background and formats the other text as needed. The player builds episode cards as their tiles come into view.

The largest gain was **14.2x for preparing the first screen of poster text**. Cached Home reached the first visible, focused poster **42% sooner**. Opening a long season and reaching the current episode took **31% less time**.

| Work measured in ms | Before (`86ae76a`) | After | Samples per build |
| --- | ---: | ---: | ---: |
| Create 96 cards, read seven captions and one billboard with synopsis | 27.53 (24.68 to 32.56) | 1.93 (1.70 to 2.64) | 21 |
| Also read every caption and billboard line | 27.60 (24.77 to 32.68) | 23.40 (21.06 to 57.76) | 21 |
| Start cached Home to first draw with a focused poster | 172.05 (124.42 to 1124.90) | 99.17 (83.35 to 157.17) | 24 |
| Open the 1,100-episode menu on the UI thread, before layout | 18.91 (14.83 to 29.51) | 5.34 (3.65 to 13.08) | 21 |
| Open the same menu through focus on episode 1,003 | 36.37 (22.88 to 46.12) | 25.20 (15.52 to 55.30) | 21 |

Values are pooled medians and ranges from three runs per build on one Android 16 arm64 emulator with four virtual cores, host graphics and a 1920x1080 display at 320 dpi. Both builds were debug APKs in Persian. The first screen allocated about 160 KiB versus 2.75 MiB before, from ART's process-wide allocation counter. This measures allocation during card preparation, separate from retained memory.

A separate back-to-back run with the packaged checks reproduced the result. Median poster preparation fell from 28.38 to 2.15 ms, cached Home from 154 to 91 ms and episode focus from 40 to 23 ms. Keep the host idle during measurements. Compiling a release in parallel substantially increased Home timings.

The [timing checks](../app/src/androidTest/java/com/doxigo/tv30/TimingChecks.kt) repeat titles from the [Home fixture](../app/src/androidTest/assets/logos/home-fa.json) with distinct IDs. The card and silent player tests discard four warmups each. The Home test discards the first activity launch, then opens four cached rows of 24 with the network held back, no artwork, no intro and no featured title. During 16 Left presses spaced 110 ms apart, median frame time was essentially unchanged (17.19 to 17.17 ms across runs). These measurements exclude cold startup, downloads, decoding and physical TV performance.

To repeat, use a disposable guest emulator on API 24 or later. To test `86ae76a`, copy `TimingChecks.kt` and `scripts/tv-checks.py` and add the two `cards` and `hometiming` registrations from `PerformanceChecks.kt` to that checkout. Keep the same fonts for both builds. The runner replaces the installed debug app and test APK. Reports use microseconds except for the byte counter and frame count.

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
for run in 1 2 3
do
  python3 scripts/tv-checks.py --serial emulator-5554 --check cards --check hometiming \
    --output "build/timings/$run"
done
```

## 2026-12-12 emulator baseline

This local build includes the changes after `e7b5ca0` and still reports version code 26. The final optimized APK was 5,348,185 bytes. The disposable Android 16 Google APIs emulator ran arm64 with four virtual cores, 2,473 MiB of RAM reported by Android, host graphics, 1920x1080 pixels and 320 dpi. It ran the TV UI on a general Android system image.

| Metric | Run 1 | Run 2 | Run 3 | Median |
| --- | ---: | ---: | ---: | ---: |
| Cold launch to first app frame, ms | 107.36 | 153.66 | 214.13 | 153.66 |
| Peak sampled PSS, MiB | 50.59 | 50.48 | 50.23 | 50.48 |
| UI frames during navigation | 419 | 418 | 424 | 419 |
| Janky UI frames during navigation | 5.49% | 5.50% | 5.19% | 5.49% |
| Cumulative p95 frame time at end, ms | 21 | 21 | 20 | 21 |

The release ran offline, in Persian, with the default opening logo and the [guest Home fixture](../app/src/androidTest/assets/logos/home-fa.json) saved in the Home cache. Four featured items and seven suggestions were available. Artwork was absent. Each run used a fresh process with the same app data. The first app frame includes the opening screen. The catalogue takes longer to become interactive.

To repeat on a disposable emulator with the fixture, start `.MainActivity` with `am start -S -W -n com.doxigo.tv30/.MainActivity --ez guest true`. Wait six seconds, then run the benchmark with `--duration 15 --interval 5`. After two seconds, press Left twice, Right twice, Down, Left three times, Right three times and Up, waiting 750 ms after each press. Use the newest cold record and the difference between graphics counters in each interval. Each run returned all three intervals. The benchmark script itself sends no input.

These short runs exclude artwork downloads and video playback. The historical measurements below used a different emulator and workload. A physical TV and a long playback session are still needed to evaluate decoder performance and sustained memory use.

### HLS playback and seek previews

On the same emulator, the debug instrumentation used the public Mux Big Buck Bunny HLS stream at 480p with 240p previews. The stream metadata came from a fixture. The app measured first video frame from player opening. The player and Android graphics counters measure different events.

| Check | First run | Repeat |
| --- | ---: | ---: |
| First video frame in the Persian session | 2,099 ms | 1,754 ms |
| First video frame in the following English session | 1,117 ms | 1,205 ms |
| Time to build all 64 thumbnails in the English session | 13.85 s | 18.64 s |
| Remote press to first preview after loading | 27 ms | 25 ms |
| Dropped video frames during measured seeks | 0 of 2,315 | 0 of 2,318 |

Before overlapping the next two thumbnail reads, the live check timed out twice. The instrumented retry reached 42 of 64 frames in 60 seconds. Both subsequent runs finished within the same deadline. CDN latency and cache state varied, so these observations cannot establish an exact speedup. The extractor still uses one software decoder. The two speculative reads together hold at most 512 KiB of segment data, and require 30 seconds of playback buffered before they start.

## Historical emulator results

The local verification device is a disposable Android 9 arm64 emulator at 1920x1080, with two CPU cores, 1536 MB RAM, a 128 MB app heap and software graphics. GitHub tests use Android 11 TV with the same core/RAM/heap limits. Neither device models a Sony GPU, hardware decoder or network.

### Local optimized release smoke test

| Measurement | Observed value | Meaning |
| --- | --- | --- |
| APK size | 5,044,056 bytes | R8 and resource shrinking enabled; no native ABI libraries |
| Cold Activity launch (`am start -W`) | 662 ms | Activity launch only; excludes catalogue/image completion |
| Guest home process PSS | 95.6 MiB | One settled home snapshot, not a long-session peak |
| Software-rendered startup frames | 316/329 janky frames; median 32 ms | This emulator did not sustain 60 fps during startup; these timings cannot certify physical TV smoothness |

The guest catalogue and artwork loaded in the optimized APK, and no fatal exception or ANR was found in this smoke-test log. The real Settings update action reached GitHub. The automated startup fixture also verifies that blocked menu/account extras do not hold catalogue rendering; its subsecond timing is a fixture result, not real network speed.

### Checks for that release

27 JVM tests and full release lint passed. Native regressions covered paging/cancellation, startup, original motion-logo cleanup, player controls/seeks, text columns, captions, title bounds, skip progress, My Lists, search, genres and updater validation/status. Local native playback decoded and advanced the public Animals HLS trailer.

The release uses sized image decoding and bounded caches, cancels replaced work, hides idle controls and stops unused video/animation work. Update networking and APK verification run off the UI thread; Android Download Manager owns the background download.

## Public release and installation verification

The [v1.0.3 tag run](https://github.com/soeleia/30namaTV/actions/runs/38218000079) passed build, full release lint, 27 JVM tests and all 12 Android 11 TV regression suites, collecting 25 PNG screenshots. The live Animals HLS trailer decoded and advanced. The tag's TV job passed on its second attempt; the first failed the intro pause-freeze sample, while the identical main run passed. The regression now waits for playback-thread pause completion before taking its baseline, retaining the same 600 ms freeze assertion.

On the disposable Android 9 emulator, a temporary version 0.9.0/code 1 baseline used the production v1.0.3 updater and the public release signing key. Opening home automatically downloaded the actual stable GitHub release without a manual update check. Its size was 5,044,478 bytes and its SHA-256 was `cd5b554fcc590cfecc5425fd8551a9e9e8fa3addd4b53c9e206cb83607c75e65`, matching the signed CI artifact and GitHub asset digest.

The app accepted the downloaded APK and opened Android's unknown-source permission screen. After enabling permission and selecting Install again, the system installer offered an update preserving existing data. D-pad confirmation installed version 1.0.3/code 5; the installed `base.apk` matched the public release hash exactly. Reduce Motion, explicitly enabled before installation, remained enabled afterward. The updater reported Current and removed the downloaded APK on the next launch. No ADB install, uninstall or preference reset was used during this update cycle. This guest test establishes settings preservation, not retention of a signed-in account or physical Sony behavior.

## Hardware verification still needed

Run the [Sony TV checklist](testing.md), including a 20-minute playback/browse session and memory/frame captures. Do not infer a frame-rate guarantee or real-world startup benchmark from fixture success. Verify the exact photographed Friends subtitle cue and account retention during a future public update on the TV.
