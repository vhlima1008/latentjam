<p align="center">
  <img src="branding/logo.svg" width="120" alt="LatentJam logo">
</p>

<h1 align="center">LatentJam</h1>

<p align="center">
  <b>A music player that knows what your library <i>sounds</i> like.</b><br>
  Free and offline, for the songs already on your phone: no account, no streaming, no network.
</p>

<p align="center">
  <a href="https://github.com/Nikita-sud/latentjam/releases/latest"><img alt="Release" src="https://img.shields.io/github/v/release/Nikita-sud/latentjam?style=flat-square&color=2E7D32"></a>
  <a href="https://f-droid.org/packages/io.github.nikitasud.latentjam.kmp/"><img alt="F-Droid" src="https://img.shields.io/f-droid/v/io.github.nikitasud.latentjam.kmp?style=flat-square&color=1976D2&logo=fdroid&logoColor=white"></a>
  <a href="https://github.com/Nikita-sud/latentjam/releases"><img alt="Downloads" src="https://img.shields.io/github/downloads/Nikita-sud/latentjam/total?style=flat-square&color=00695C&label=downloads"></a>
  <a href="https://github.com/Nikita-sud/latentjam/stargazers"><img alt="Stars" src="https://img.shields.io/github/stars/Nikita-sud/latentjam?style=flat-square&color=F9A825"></a>
  <img alt="Platforms" src="https://img.shields.io/badge/platform-Android%207%2B%20%7C%20iOS%2015.1%2B-1450A8?style=flat-square">
  <a href="LICENSE"><img alt="License" src="https://img.shields.io/badge/license-Apache%202.0-8E24AA.svg?style=flat-square"></a>
  <img alt="Status: beta" src="https://img.shields.io/badge/status-beta-F9A825?style=flat-square">
  <a href="https://github.com/sponsors/Nikita-sud"><img alt="Sponsor" src="https://img.shields.io/badge/sponsor-%E2%9D%A4-EA4AAA?style=flat-square&logo=githubsponsors&logoColor=white"></a>
  <a href="https://paypal.me/NichitaBulgaru"><img alt="PayPal" src="https://img.shields.io/badge/PayPal-donate-003087?style=flat-square&logo=paypal&logoColor=white"></a>
</p>

<p align="center">
  <b><a href="https://github.com/Nikita-sud/latentjam/releases/latest">Android APK</a></b> ·
  <b><a href="https://f-droid.org/packages/io.github.nikitasud.latentjam.kmp/">F-Droid</a></b> ·
  <b><a href="#install">iPhone (sideload, not on the App Store)</a></b><br>
  <sub>No account · no analytics · no ads · no internet permission on Android · <a href="#support">Support</a> · <a href="PRIVACY.md">Privacy</a> · <a href="#install">Install guide</a></sub>
</p>

---

## LatentJam Web · MVP self-hosted

This repository also contains a private family music player for Linux servers. It reuses the original
Kotlin SMART engine and ONNX assets, while Ktor serves the React/TypeScript player, the catalog and
authenticated audio streams. PostgreSQL with pgvector stores the shared catalog and embeddings; user
history, playlists, favorites and playback preferences remain scoped to each account.

The browser app includes login, search, artists and albums, favorites, playlists, listening history,
acoustic recommendations, SMART Queue, a persistent player, queue editing and Web Audio crossfade.
An Owner can create family accounts, reset member passwords, start or pause library analysis and
follow indexing progress. There is no public signup or Owner creation endpoint.

The “Para você” Home also composes an individual recommendation feed from the original acoustic
worlds, the listener's own history, favorites, playlists and feedback. It can persist recommendation
mixes, weekly discoveries and listening collections per account; the underlying music and embeddings
remain shared. Personal learning can be disabled in user preferences. See
[`docs/PERSONALIZATION.md`](docs/PERSONALIZATION.md) and
[`docs/RECOMMENDATIONS_API.md`](docs/RECOMMENDATIONS_API.md) for signals, privacy and API contracts.

The metadata module reads Picard-style MusicBrainz tags and FFprobe properties, resolves identities
through MusicBrainz and optionally enriches artists through Wikidata and licensed Commons images.
Cover Art Archive images remain remote because the archive states they are copyrighted by their
respective owners. Metadata enrichment has its own persistent queue and never blocks playback. The
worker defaults to one task, while automatic library-wide enrichment defaults off; the Owner can
queue metadata work from the admin API. No listening history, favorites, playlists, usernames, local
paths or full audio files are sent to providers. Optional providers remain off until configured.
See [`docs/METADATA_API.md`](docs/METADATA_API.md) for frontend contracts,
[`docs/METADATA_PROVIDERS.md`](docs/METADATA_PROVIDERS.md) for provider conditions, and
[`docs/METADATA_ARCHITECTURE.md`](docs/METADATA_ARCHITECTURE.md) for persistence and data flow.

### Local Docker run

Requirements: Docker Engine and Docker Compose v2, `openssl`, and a directory containing music files.
The Compose stack starts only the application and PostgreSQL/pgvector; Traefik and Syncthing remain
external. The database has no published host port. The app image contains FFmpeg, ONNX Runtime,
the original LatentJam Q4 ONNX operator and the licensed model assets.

```sh
cp .env.example .env
openssl rand -base64 48
```

Set distinct random values in `.env` for `POSTGRES_ADMIN_PASSWORD`, `DATABASE_PASSWORD`, `JWT_SECRET`
and `OWNER_BOOTSTRAP_TOKEN`. Keep `APP_ENV=development` for a local HTTP-only run. Set
`MUSIC_HOST_PATH` to the library directory (the production default is `/srv/media/music`) and make
sure container UID 10001 can read its files. Compose mounts it read-only at `/music`. For the current
development host, the library can be set to `/home/vhlima/Músicas`; on other hosts, use the absolute
path on the machine running Docker. The Web app only sees the configured mount, so a browser cannot
browse arbitrary server folders.

```sh
mkdir -p /srv/media/music
docker compose up --build -d
docker compose ps
curl --fail http://127.0.0.1:8080/health
```

The first start builds the frontend, compiles the C++ custom ONNX operator and JVM backend, runs the
backend tests, then starts PostgreSQL and the app. The database is initialized on its first start;
later container restarts retain it in the `pgdata` volume.

### Provision the first Owner

Provisioning runs only inside the application container through an interactive terminal. It is not
an HTTP endpoint and the password is read without echoing it:

```sh
docker compose exec -it application /opt/latentjam/app/bin/latentjam-web-backend provision-owner
```

Enter the Owner username and a password of at least 12 characters. Once it succeeds, remove
`OWNER_BOOTSTRAP_TOKEN` from `.env` (set it to an empty value) and restart the application. Sign in
through the web player, then create members from **Administração**. A new member's temporary password
is shown once and must be changed at first sign-in.

### Dokploy

Use the Compose deployment with both `docker-compose.yml` and `docker-compose.dokploy.yml`, and set
`APP_ENV=production`, `MUSIC_HOST_PATH=/srv/media/music`, and the secrets in the Dokploy environment.
The override attaches only the app to the existing external `dokploy-network` and adds Traefik rules
for `music.vhstudio.com.br`, HTTP-to-HTTPS redirection and the `letsencrypt` certificate resolver.
PostgreSQL stays on the isolated private Compose network. Do not deploy another Traefik or Syncthing.
Create the DNS record separately and configure that host path on the VPS before deploying. If using
Dokploy's Domains tab instead of the supplied Traefik labels, use the base Compose file and let
Dokploy add the routing labels and network membership itself.

The app listens on `0.0.0.0:${APP_PORT}` inside its container. The base Compose file publishes the
port on host loopback only for local use; Traefik reaches the production service through
`dokploy-network`. Cookies become `Secure` when `APP_ENV=production`.

### Operations and limits

- Start a new scan from **Administração → Indexar biblioteca**. Analysis is incremental and persisted;
  a later scan continues to skip files whose size and modification time are unchanged. Pause takes
  effect at the next analysis batch. Starting another scan later picks up from persisted vectors.
  On a clean installation, the status is `IDLE` with zeroed indicators until the Owner starts the
  first scan; this initial state does not create a placeholder row in `analysis_jobs`.
- Tune `ANALYSIS_BATCH_SIZE`, `ORT_INTRA_OP_THREADS`, `ORT_INTER_OP_THREADS` and `JAVA_TOOL_OPTIONS` for
  the VPS. One analysis job runs at a time; the original SMART engine decodes one track at a time.
  ONNX and FFmpeg each default to one worker thread; ONNX thread settings are capped at two. Default
  JVM heap is 768 MiB; Compose caps the app at 1.5 GiB and the database at 768 MiB. These are resource
  limits, not measured usage claims.
- Original embeddings are stored in PostgreSQL `vector` columns, then loaded into the original SMART
  index so its existing ranking and queue math remain intact. The app does not substitute metadata-only
  recommendations for acoustic similarity.
- Audio formats supported by the browser stream directly with HTTP Range requests. Other formats use
  an FFmpeg-generated MP3 stream; seeking restarts that stream at a source-time offset. Browser
  autoplay, background playback and audio routing remain subject to browser and mobile OS policies.
- The crossfade uses two media elements and Web Audio gains while the page is active. A browser that
  suspends a background tab or its audio context can interrupt a transition.
- Keep a database backup before image or PostgreSQL major-version upgrades. Useful commands:

```sh
docker compose logs -f application
docker compose logs -f database
docker compose exec -T database pg_dump -U latentjam -d latentjam > latentjam.sql
```

For the architecture audit and validated MVP status, see
[`docs/UPSTREAM_ANALYSIS.md`](docs/UPSTREAM_ANALYSIS.md) and [`docs/MVP_REPORT.md`](docs/MVP_REPORT.md).
Metadata implementation and validation results are recorded in
[`docs/METADATA_REPORT.md`](docs/METADATA_REPORT.md).
This Web MVP does not publish images, change DNS, or deploy to production.

---

Shuffle on a local player is a dice roll. Pick a song in LatentJam and **SMART**, its shuffle, queues
up others from your own library that sound like they belong next to it. **For You** brings back the
records you own and forgot. Edit your tags, follow synced lyrics, see your library as a map. The
models that listen to your music run on the phone itself, so nothing about your listening ever
leaves it.

<p align="center">
  <img src="docs/media/walkthrough.gif" width="270" alt="LatentJam: opening the player and following synchronised lyrics">
</p>

<p align="center"><a href="docs/media/player-demo.mp4">Player & lyrics · 25 seconds</a> · <a href="docs/media/walkthrough.mp4">Explore the app · 46 seconds</a></p>

<p align="center">
  <img src="docs/media/player.png" width="170" alt="Now playing in SMART mode">&nbsp;&nbsp;
  <img src="docs/media/for-you.png" width="170" alt="For You page">&nbsp;&nbsp;
  <img src="docs/media/lyrics.png" width="170" alt="Synchronised lyrics with tap-to-seek">&nbsp;&nbsp;
  <img src="docs/media/playlists.png" width="170" alt="Favourite, recent and personal playlists">
</p>

<p align="center"><sub>Android screens from version 0.5 (tag editing and other newer features aren't pictured) with a fictional demo library: invented artists, original artwork and timed demo lyrics. More screens, both themes and the library map are in <a href="docs/media/README.md">docs/media</a>.</sub></p>

## Install

> **Beta, pre-1.0.** Screens and settings can still change between releases. Tag editing writes to
> your real files, so back up the music you care about before a big edit. SMART gets noticeably
> better once the first background analysis has finished. Found a bug?
> [Open an issue](https://github.com/Nikita-sud/latentjam/issues).

**Which one?** On Android, take the arm64 APK: it is always the newest version and the smaller
download. Use F-Droid if you already do (it updates the app for you), but it can be a release
behind, so the newest features may not have arrived there yet. On iPhone, sideload the IPA.

- **Android APK** — from the [Releases page](https://github.com/Nikita-sud/latentjam/releases/latest),
  download `LatentJam-vX.Y.Z-arm64.apk` (about 37 MB; fits almost any phone from the last decade).
  Old 32-bit phones need the `armv7` APK (about 44 MB). Open it on the phone, allow installing
  unknown apps and tap through Play Protect's warning. Requires **Android 7.0+**.
- **[F-Droid](https://f-droid.org/packages/io.github.nikitasud.latentjam.kmp/)** builds LatentJam
  from this source on its own schedule, so it can trail the newest release here; it builds one APK
  per processor type.
- **Google Play (closed test)** — join the [LatentJam testers group](https://groups.google.com/g/latentjam-test),
  then open the [test link](https://play.google.com/apps/testing/io.github.nikitasud.latentjam.kmp) on your
  phone and install [from Google Play](https://play.google.com/store/apps/details?id=io.github.nikitasud.latentjam.kmp).
  Please stay in the test for at least 14 days: Google requires 12 testers for two weeks before the
  app can be published there.
- **iPhone IPA** — not on the App Store or TestFlight. The IPA (about 42 MB) is **unsigned**: install
  it with AltStore Classic, SideStore or Sideloadly, which re-sign it with your Apple ID; with a free
  Apple ID the install must be refreshed every 7 days. Requires **iOS 15.1+**. To get new versions in
  AltStore Classic or SideStore, add this source (Sources → +):
  `https://raw.githubusercontent.com/Nikita-sud/latentjam/main/website/altstore.json`. It points at
  the same IPAs as the Releases page. AltStore PAL (the EU marketplace) installs only apps
  notarized by Apple, so LatentJam is not available there. Music comes from files
  you import through the Files app and from songs downloaded to your Music library. Protected Apple
  Music downloads play and are searchable but can't be analysed by sound, so SMART, the map and the
  mixes work best with imported files or DRM-free purchases.

**Where your music comes from on Android:** LatentJam plays what Android's own media index knows
about; there is no manual "add folder" yet. If songs are missing, try Settings → Library → Refresh
library: it first asks Android to index music it has not indexed yet, on the phone and on SD cards.
If songs are still missing, look for a hidden `.nomedia` file in their folder, which tells Android
to skip it. Settings → Library → Music sources picks which folders appear.

**Updating:** F-Droid updates the app for you. Otherwise install the new APK over the old one (your
library, history and settings stay), or sideload the new IPA (with the source above, AltStore
Classic and SideStore show it as an update). The app never goes online, so it can't
announce new versions: watch this repository for releases (Watch → Custom → Releases).

<details>
<summary>Switching between F-Droid and the GitHub APKs</summary>

They are signed with different keys and can't update each other. Export your data (Settings → Local
backup), uninstall, install the other one, then restore. The backup carries your playlists
(including manual order, addition order and *Keep together in SMART*), your favourites in their order, listening history, recent
searches, hidden tracks, the tracks and artists you told SMART not to recommend, the duplicate
finder's decisions (the copies you marked *Not duplicates*), and your settings. Your current queue
and the equaliser are not part of it, and the song analysis isn't included either and runs again.
Restore with the same version or a newer one: an older version refuses a newer backup whole rather
than restore half of it, so if the install you switch to is behind (F-Droid builds a release some
days after it appears here), wait for its update first.

</details>

**First launch:** LatentJam asks for access to your music (notifications are optional, for analysis
progress; saving edited tags asks for permission to change those files; see [PRIVACY.md](PRIVACY.md)).
It then analyses your songs on the phone and shows a progress count; you can play music meanwhile.
SMART improves as more of the library is done and never falls back to a random shuffle. On iPhone,
analysis runs only while the app is open (plus a short grace period after you leave it), so leave it open
a while at first.

## Features

- 🎧 **SMART shuffle** — tap the shuffle button until it shows SMART, then pick any song. The queue
  that follows stays close to that song's sound and mood and moves gently from track to track. Start
  from an obscure record and you stay in that corner of your library instead of sliding toward your
  most-played songs. It notices what you skip during a session; any track or artist can be marked
  *Don't recommend* (Settings lists your exclusions), and a playlist can be *kept together in SMART*.
- ✨ **For You** — rediscovery, not discovery: you already own everything here. One confident pick,
  then rows such as songs you left unfinished, favourites gone quiet, what you play at this time of
  day, **mixes** of your library grouped by sound and a **sonic journey** from one track to a distant
  one. A never-played pick you pass over rests for a few days.
- 🏷️ **Tags read properly** — albums sort by their original release year (a 2011 remaster of a 1973
  album reads 1973), names garbled by a wrong charset ("GrÃ¼ÃŸe") show as "Grüße" again without
  retagging, and every genre and credited artist of a track is kept.
- ✏️ **Edit your tags** — one song, a whole album, an artist or any selection, in MP3, FLAC, M4A,
  Ogg and Opus: title, artists, album, album artist, genre, year, track and disc numbers (with
  totals), lyrics and cover. The audio is never touched, and a save cut off by a crash or a full
  disk ends as the original file or the edited one, never a mix. On iOS, songs you imported can be
  edited; Music-library songs are read-only.
- 🎤 **Lyrics** — embedded in MP3, FLAC, M4A, Ogg and Opus files, or from a `.lrc` file named like
  the song (on Android, allow its folder under Settings → Library; on iOS, put it beside the song in
  LatentJam's Imported folder). Timed lyrics follow the song, and a tap on a line seeks there.
- 🔎 **Search that ranks like you expect** — titles first, then artist, album, genre, lyrics and
  finally what the words mean, so a query in one language can still find tags in another. Word order
  doesn't matter (`eminem mockingbird`), years and decades narrow results (`80s`), and фонк finds
  *phonk*, all on the phone.
- 🗺️ **A map of your library** — songs that sound alike sit together, so your genres appear as
  islands you can tap through, and any track can show where it lives. Add it as a page under
  Settings → Pages.
- 🎚️ **A real player underneath**
  - The player slides up over your library; the cover flips to show the track's details, and the
    seek bar previews the lyric line as you scrub.
  - An editable queue that survives restarts; playlists with M3U import/export, drag-to-reorder and
    their own sort order; album, artist and genre browsing, and folders as a tree or a flat list.
  - Fades on pause and track changes, an optional crossfade of up to 12 s,
    volume normalisation, an equaliser, a sleep timer.
  - A duplicate finder that recognises the same recording saved twice even when the tags differ,
    and tells you which copy to keep.
  - Local backup and restore.
- ⚙️ **Make it yours** — in **Settings → Pages**, show, hide and reorder pages, pick the one to open
  on, and add the **Statistics** dashboard (listening time, habits, first listens, top tracks and
  artists; also under Settings → Statistics).
- 📱 **On Android** — three home-screen widgets that wear the playing track's colour, a Quick
  Settings tile, Android Auto, and headphone or system media buttons that pick the last queue back
  up without opening the app.
- 🌍 **18 languages** — including Russian, Romanian, Arabic and Hebrew (right-to-left), Chinese,
  Japanese and Korean, with correct plural forms.

iOS has everything above except the Android extras; crossfade, the equaliser and volume normalisation work on imported
files, not on Music-library items (see [the platform table](#one-engine-two-platforms)).

## How SMART works

Every track is described by its sound, its tags and what is known about its artist. SMART picks the
next song by weighing those against what you have just played and the track you started from. All of
it is computed on the device:

| Signal | Dimensions | Where it comes from |
|---|---:|---|
| **Audio embedding** | 960 | A pruned MobileNetV4-Conv-M encoder over the raw waveform, its 4-bit weights run by LatentJam's own ONNX Runtime operator |
| **Metadata embedding** | 384 | A 4 MB text encoder trained to reproduce MiniLM's sentence vectors (with search phrases in twenty languages), over trusted `genre; artist; original year; language` tags |
| **Artist knowledge** | 384 | What an offline teacher wrote about the 350k MusicBrainz and Wikidata artists the name index knows (its 190k confident answers are kept, about 20 bytes each); a small adapter guesses it for the rest |

**Retrieval.** Two rankings are interleaved into one 100-track candidate pool: audio close to the
track you picked, and what is known about the seed's artist (from the knowledge pack, or guessed
from its tags by the adapter when the pack doesn't know them). No hand-tuned weight sits between
them. Songs from a playlist you marked *Keep together in SMART* are added if retrieval missed them.

**No scoring network.** Until 0.8.0 a learned state encoder read your recent plays and a frozen
scorer network voted on the pool. 0.9.0 dropped both: in blind comparisons on public libraries the
queues without them were as good, and plans are built several times faster.

**The queue.** A scoring chain balances local coherence (closeness to the previous pick) against a
steady pull back toward the track you chose, and uses pool-relative semantic scores so niche corners
of a library stay intact. A small learned queue theme adds songs that belong
with the track you chose and gives them a bounded bonus; the walk carries on across top-ups. Metadata rules nudge repeated
artists down instead of banning them (each further song by one artist in a row must fit better by
more; Settings → SMART engine → Artist variety), suppress duplicate titles, other versions of a song
included, and keep one very dense cluster (cinematic and anime soundtracks) from crowding the queue.
Playlists marked *Keep together in SMART* earn points, not reserved slots: their songs join the
candidates and get a soft, bounded bonus next to the song you started from and next to each other,
with or without *Learn from my habits*; with nothing marked the queue is exactly as before. The finished queue is
ordered into gentle transitions.

**Messy tags.** Track *titles* are excluded from the embedding, so a filename like `Hard Techno Mix`
can't inject a genre claim. The language word comes from the file's tag, then from the language the
artist pack says they sing in, then from the script of the title, never from its words. A track with
no year carries its artist's decade.

**Tuning.** Every model SMART uses is frozen and *objective*: SMART ranks by what the music is.
*Learn from my habits* only decides between songs that fit equally well. Listening history is used on
the device, **never trained on and never uploaded**. The chain's constants are chosen by replaying
simulated listeners through the full chain and by blind judges, not by hand.

**Cold start.** The audio index builds in small persisted batches spread over the whole library.
Until it covers enough of the library, SMART builds the queue from the trusted metadata vectors
(genre, artist, year) rather than the audio ones — a real local ranking, never a random shuffle. It
abstains only when there is no trustworthy metadata to rank at all.

**What ships.** Three ONNX graphs ship in-tree: the audio encoder runs once per track while
indexing; the metadata encoder runs at indexing and for search queries; a small semantic head turns
audio embeddings into the genre-family scores the map and the mixes use. The model bundle (graphs,
vocabulary, the artist index and the knowledge pack) is about 20 MB on both Android and iOS. There
is no precomputed per-track catalogue: an imported track takes exactly the same local path as
everything else.

## One engine, two platforms

The intelligence, SMART included, lives in shared Kotlin; each platform supplies only the native
seams.

| | Android | iOS |
|---|:---:|:---:|
| On-device ONNX inference | ORT (JNI) | ORT (native C API, Swift host) |
| Audio decode for indexing | MediaCodec | AVAudioFile / AVAudioConverter |
| Library source | MediaStore | Files import · Music library |
| Playback | Media3 (ExoPlayer) | AVAudioEngine (imported files) · MPMusicPlayerController (Music library) |
| Tag editing (MP3 · FLAC · M4A · Ogg · Opus) | ✓ | ✓ (imported files; Music library is read-only) |
| Equaliser | system effect | own AVAudioEngine graph (imported files) |
| Crossfade · volume normalisation | ✓ | ✓ (imported files) |
| Widgets · QS tile · Android Auto | ✓ | n/a |

## Building

```bash
# Android (debug)
./gradlew :androidApp:assembleDebug

# Android (release: R8-minified, per-ABI splits under androidApp/build/outputs/apk/release/)
./gradlew :androidApp:assembleRelease

# iOS (from the Xcode workspace, after one pod install)
cd iosApp && pod install
xcodebuild -workspace iosApp.xcworkspace -scheme iosApp -sdk iphonesimulator build
```

- **JDK 17+** and the Android SDK; the first build pulls a large Kotlin/Native toolchain. Xcode's
  Gradle phase looks for the JDK on `PATH` plus `/opt/homebrew/opt/openjdk@21/bin`.
- **16 GB of RAM**: Gradle and Kotlin/Native get 8 GiB heaps.
- The Gradle daemon is disabled in `gradle.properties`, so every run starts cold.
- iOS brings ONNX Runtime in through CocoaPods (`onnxruntime-c`) and reaches it from Kotlin through
  the Swift host.
- A release build fails when a method of its DEX needs more than 255 registers: R8 mis-encodes such
  a method and the app would not start. It needs python3 and the SDK's `dexdump`; see
  [tools/README.md](tools/README.md).

The published arm64 APK swaps in a reduced ONNX Runtime (identical results, smaller download); see
[tools/runtime/README.md](tools/runtime/README.md). Without it the build uses the stock runtime.

## Project layout

```
core/smart      similarity engine, SMART chain, ONNX runtimes, tokenizer, MusicBrainz index
core/library    library scanning, tag reading + crash-safe writing (FLAC/Ogg/MP4/ID3),
                lyrics (embedded + .lrc), playlists, catalogue grouping
core/playback   Media3 / AVAudioEngine playback, queue, equaliser
core/history    listening events, aggregates, For You impressions
composeApp      all UI, shared verbatim by both platforms
androidApp      packaging shell (see below)
iosApp          Xcode project + thin Swift host
build-logic     the build's own Gradle plugin: the Kotlin/Native name check
docs            design notes and validation records
fastlane        store listing and per-release changelogs (read by F-Droid)
branding        logo
tools           one-off scripts, research harnesses and the opt-in reduced ONNX Runtime build
```

`androidApp` holds no Kotlin on purpose. AGP 9 won't combine `com.android.application` with the
Kotlin Multiplatform plugin or with `kotlin-android`, so all code, `MainActivity` included, lives in
`composeApp` (an Android library) and `androidApp` only packages it.

## Contributing

Issues and pull requests are welcome; please run the host tests before opening a PR:

```bash
./gradlew testAndroidHostTest
```

They first run `checkNativeIdentifiers`, which catches test names Kotlin/Native rejects but the JVM
accepts (its own tests: `./gradlew :build-logic:test`).

<details>
<summary>Optional checks with fixtures</summary>

Each skips unless its fixture is present, so the default run stays fast and offline.

- **SMART parity** replays the reference implementation's own recorded model outputs through this
  port and asserts the resulting queues match *exactly*. Point `SMART_PARITY_FIXTURE` at a fixture
  made by `tools/export_parity_fixture.py --scorer semtext1344` (generating one needs the
  maintainer's offline data and the 0.8.0 state and scorer nets, which the app no longer ships).
- **Chain and For You simulations** replay recorded outputs and synthetic listeners through the full
  chain; they are how the recommender's constants are chosen and defended. They need
  `SMART_PARITY_FIXTURE` and `SMART_SIM_INPUT`.
- **Real files** check codecs against actual music, because synthetic fixtures only prove a codec
  matches one reading of the spec. Point `TAG_REAL_FILES` at a folder of mixed files (every codec,
  read and edit, never modified) and `TAG_REAL_FILES_OUT` at a scratch folder (adds the crash-safe
  write; copies land there), `ID3_REAL_FILES` at `.mp3`s (ID3 reader) and `REAL_AUDIO_FILE` at one
  track (embedded lyrics).

Gradle doesn't track these variables, so add `--rerun` to the test task, e.g.
`TAG_REAL_FILES=~/Music TAG_REAL_FILES_OUT=/tmp/lj-tags ./gradlew :core:library:testAndroidHostTest --rerun`.

</details>

## Support

LatentJam is free and has no paid tier: no account, no ads, no analytics. You can support it through
**[GitHub Sponsors](https://github.com/sponsors/Nikita-sud)** or **[PayPal](https://paypal.me/NichitaBulgaru)**.
Donations go towards an App Store release and keep the project going. Stars, issues and pull
requests help just as much — see [Contributing](#contributing).

Thank you to everyone who already supports LatentJam — see [SUPPORTERS.md](SUPPORTERS.md).

## Credits

LatentJam builds on:

- **[ONNX Runtime](https://onnxruntime.ai/)** — on-device inference on both platforms
- **[MobileNetV4](https://arxiv.org/abs/2404.10518)** — the audio encoder's architecture
- **[EfficientAT](https://github.com/fschmid56/EfficientAT)** — the audio teacher, and part of the genre head's weights (MIT)
- **[MiniLM](https://arxiv.org/abs/2002.10957)** — the teacher behind the text embeddings and the knowledge pack
- **[MusicBrainz](https://musicbrainz.org/)** and **[Wikidata](https://www.wikidata.org/)** — the CC0 artist data behind smart search and the knowledge pack
- **[DeepSeek](https://www.deepseek.com/)** — the offline teacher whose artist descriptions the knowledge pack distills
- **[Compose Multiplatform](https://www.jetbrains.com/compose-multiplatform/)**, **[Koin](https://insert-koin.io/)**, **[Coil](https://coil-kt.github.io/coil/)**, **[Media3](https://developer.android.com/media/media3)**

## Licence

**Apache-2.0** — see [LICENSE](LICENSE) and [NOTICE](NOTICE).

Bundled models under `androidApp/src/main/assets/ml/` (mirrored in `iosApp/iosApp/ml/`) are covered
by permissive licences documented in [LICENSE-MODEL.txt](androidApp/src/main/assets/ml/LICENSE-MODEL.txt).

**One caveat, from that same file:** two of its sections record that the rights review a public
release requires has not been passed — `mnv4_audio.onnx` (the audio encoder's distillation data) and
`universal_semantic_head.onnx` (the source audio of its FMA-derived branch and of the playlist
libraries its 4-bit matrices were fine-tuned on). The Apache-2.0 grant in that file stands, but anyone repackaging the bundle should read it first: it
states each case in full, with the required third-party attributions.

<p align="center"><sub>Everything runs on your device. Your taste stays there.</sub></p>
