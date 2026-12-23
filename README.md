# DailyArt

[![Build APK](https://github.com/Eastman1734/dailyart/actions/workflows/build.yml/badge.svg)](https://github.com/Eastman1734/dailyart/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

**A museum painting on your Android home screen, a different one every day.**

DailyArt is a small Android app: a home-screen widget that shows one painting at a time, edge to edge, with a
full-screen viewer behind it. Paintings come from open museum and Wikimedia collections, are cached on the
device, and change with colourful tile-flip transitions: squares, triangles, isometric cubes, hexagons, diamonds
and Penrose tilings.

## Features

- **One painting fills the whole widget**, with a caption (title, artist, date) along the bottom.
- **Tap zones**: left quarter = previous, right quarter = next, middle = open the viewer.
- **Tile-flip transitions**, a random one each time, in the widget and in the viewer.
- **Full-screen viewer**: swipe left or right, tap to hide or show the caption, the *Save* button and the system bars,
  save the painting in its original resolution (up to 1686 px wide for Chicago) to `Pictures/DailyArt`.
- **Rolling gallery of 300 paintings.** At 00:01 local time the window moves by one: the first painting leaves,
  a new one is downloaded at the end.
- **Wi-Fi only refresh** through `JobScheduler`; everything shown is read from local files, so the widget works offline.
- **Three sources**: The Met Open Access API, the Art Institute of Chicago API and Wikimedia Commons (found through Wikidata).
  If a source stops answering, the others carry on.
- No ads, no analytics, no accounts, no permissions beyond network access.

## How it works

![Architecture](docs/img/architecture.svg)

| Part | Responsibility |
| --- | --- |
| `MuseumRepo` | builds the candidate pool per source, filters it, downloads images, keeps the rolling gallery on disk |
| `MuseumJobService` | background job, runs on unmetered networks only, retried by the system with backoff |
| `ArtWidgetProvider` | draws the widget, handles the tap zones, plays the transition as a short series of widget updates |
| `ViewerActivity`, `GalleryView` | full-screen viewer with swipe and the same transitions drawn on a canvas |
| `Transitions` | builds the tiles (squares, triangles, rhombille cubes, hexagons, diamonds, Penrose) and draws a frame |

### Tap zones

![Tap zones](docs/img/tap-zones.svg)

### Transitions

Every change of painting flips a tiling of the screen tile by tile. Rows below: squares, triangles, cubes,
hexagons, diamonds and Penrose triangles, each shown at 25 %, 50 % and 75 % of the animation
(synthetic artwork, just to show the mechanics).

![Transitions](docs/img/transitions.png)

The Penrose transition uses the classic Robinson-triangle subdivision (P3 tiling), so five-fold "stars" appear
around the centre and the flip spreads outward from it:

![Penrose tiling](docs/img/penrose.png)

## Install

Requirements: **Android 12 or newer** (API 31). Developed and tested on a Samsung Galaxy S25 Edge (One UI).

1. Open the [latest release](../../releases/latest) on your phone and download `DailyArt.apk`.
2. Allow installing from your browser when Android asks, and confirm the Play Protect prompt
   ("More details" → "Install anyway"). The app is not distributed through Google Play.
3. Long-press the home screen, choose *Widgets*, add **DailyArt**.
4. The first gallery is built in the background once the phone is on Wi-Fi. It can take a few minutes,
   because the candidate pool is assembled first.

On Samsung phones set **Battery → Unrestricted** for the app and make sure it is not in the "sleeping apps" list,
otherwise the nightly refresh may be cancelled.

## Build

CI builds the APK on every push to `main` and attaches it to a GitHub Release
(see [`.github/workflows/build.yml`](.github/workflows/build.yml)).

To build locally you need JDK 17, the Android SDK (compile SDK 35) and Gradle 8.9:

```bash
gradle assembleDebug
# app/build/outputs/apk/debug/app-debug.apk
```

Versions: Android Gradle Plugin 8.7.3, Kotlin 2.0.21, `minSdk` 31. The project has no third-party dependencies.

### Signing (optional)

Without any configuration the debug build is signed with the default Android debug key. To sign CI builds with your
own key (so new builds install over old ones), create a PKCS12 keystore with the alias `dailyart` and add two
repository secrets:

| Secret | Value |
| --- | --- |
| `KEYSTORE_B64` | the keystore file, base64-encoded |
| `KEYSTORE_PASSWORD` | the store password (also used as the key password) |

Never commit keystores: `*.keystore`, `*.jks` and `*.p12` are in `.gitignore`.

## Configuration

| What | Where |
| --- | --- |
| Artists to search for | `ARTISTS` in `MuseumRepo.kt` |
| Number of paintings in the gallery | `GALLERY_SIZE` in `MuseumRepo.kt` |
| Widget animation on/off, frame count and delay | `WIDGET_ANIMATION`, `FRAMES`, `FRAME_MS` in `ArtWidgetProvider.kt` |
| Which transitions exist | `Transitions.Kind` in `Transitions.kt` |

## Notes and limitations

- **No swipe on the widget itself.** Home-screen widgets cannot receive horizontal swipes (the launcher uses them
  to switch pages), and the only scrolling widget view, `StackView`, always draws a stack. That is why the widget
  uses tap zones and the full-screen viewer supports real swipes.
- **Widget animation is frame-based.** A widget cannot run animations, so the transition is played as a short burst of
  widget updates. How smooth it is depends on the launcher; set `WIDGET_ANIMATION = false` for an instant change.
- **A source that fails three times in a row is skipped** for that run, so one unreachable host does not stop the gallery.
- **Abstract art is rare in open collections.** Most abstract and modern works are still under copyright, so the
  gallery leans towards older painting. The artist list is easy to change.

## Data sources and licensing

Paintings are **not** stored in this repository. The app downloads them at runtime from:

- **The Metropolitan Museum of Art** (Open Access API): only objects flagged `isPublicDomain` whose classification is a painting.
- **Art Institute of Chicago** (public API): only artworks flagged `is_public_domain` of type *Painting*.
- **Wikimedia Commons**, discovered through **Wikidata** (items that are paintings, created by the listed artist, with an image).
  Every file on Commons has its own licence. The app does **not** check or display it, and the underlying artwork
  can still be protected by copyright in some countries. This source is meant for personal viewing on your own device;
  review the files' licences before redistributing anything.

The app identifies itself with a descriptive `User-Agent` and keeps to the published request limits
(for example, at most 60 requests per minute for the Art Institute of Chicago API). This project is not affiliated with
or endorsed by any of these institutions. Please follow each provider's terms of use.

## Project layout

```
app/src/main/java/com/alex/dailyart/
  MuseumRepo.kt          sources, candidate pool, rolling gallery, downloads
  MuseumJobService.kt    Wi-Fi-only background job
  ArtWidgetProvider.kt   widget, tap zones, nightly shift, widget animation
  ViewerActivity.kt      full-screen viewer
  GalleryView.kt         swipe + transitions on a canvas
  Transitions.kt         tilings and flip animation
app/src/main/res/        widget layout, icons, strings
docs/img/                illustrations used in this README
.github/workflows/       CI: build and publish the APK
```

## License

[MIT](LICENSE) © 2026 Eastman1734. Museum and Wikimedia content is subject to the licences of its providers, see above.
