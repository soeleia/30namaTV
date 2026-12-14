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

The [stream checks](../app/src/androidTest/java/com/doxigo/tv30/StreamTiming.kt) use FFmpeg with libx264 to generate a 240-second, 320x180, 24 fps test pattern at a target of 600 kb/s, without audio, in two-second segments. A local OkHttp interceptor adds 120 ms per request and 6 ms per 8 KiB read on the delayed link. Each request gets its own bandwidth in this mode. The gains depend on the server and network allowing that concurrency. This test cannot establish a speedup for a physical TV, VPN or production CDN.

The shared-link check charges each 8 KiB read 45 ms per active request, plus the same initial 120 ms per request. Through 24 seconds buffered, the two runs went from 15.28 and 14.91 seconds to 13.73 and 13.47 seconds. The preview extractor now waits for spare buffer before opening automatically. Repeated segment requests fell from two to zero in both runs. Manual scrubbing can still open it immediately.

With preload set to 100% and playback paused as soon as it started, the player reached **180 seconds cached in 9.63 seconds**, down from **26.64 seconds** on the delayed link. Three runs per build ranged from 26.58 to 27.16 seconds before and 9.51 to 9.71 seconds after. The portion after the memory buffer filled fell from 8.46 to 2.92 seconds. Background read-ahead can download up to three segments together after the player's last writes finish. No segment was requested twice. The last batch ran slightly past the measurement point, so the check counted 14.75 MB compared with 14.43 MB before.

On the fast link (3 ms per request, no added read delay), median playback start was essentially unchanged at 564 versus 562 ms across nine warm launches each. Both builds used one request at a time. The separate Data Saver and zero-preload checks also stayed sequential.

In separate checks against the public Mux demo stream, the emulator dropped 0 of 2,300 frames during measured seeks after the foreground changes and 0 of 2,310 with the final changes. It loaded all 64 preview thumbnails in 12.3 and 15.7 seconds respectively. The first cached preview appeared 21 and 13 ms after the remote press. Both runs recovered after a six-second outage and played the buffer out during a permanent outage. These checks exercise behavior on a variable public network. The optimized release also launched and opened a guest poster in Details.

Run on a disposable, signed-out emulator with FFmpeg on the host. The checks install the debug app and test APK and write generated video into the app cache.

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
python3 scripts/tv-checks.py --serial emulator-5554 --check streamtiming --check streamlinks --check streamfast --check streamdisk
```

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
