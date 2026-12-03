# MeshCall: offline mesh calls + shared music (MVP)

Android app for phones that are near each other, with **no SIM, no router, no internet**:

- **Calls:** 1:1 or group calls (up to 6 people), carried by a **mesh** in which every phone relays for every
  other phone, whether it's in the call or not.
- **Music:** find songs on YouTube (that part needs internet), build playlists, share them with every phone in
  the mesh, sync all songs between phones over Wi-Fi Direct, and **listen together** in sync.

```
   Sam ~~~BLE~~~ Alex ~~~BLE~~~ Kim ~~~BLE~~~ Lee         ~~~ = mesh link
    \                            /
     ======= Wi-Fi Direct =======                         === = fast lane (calls) / file link (music)

   Sam calls Lee: INVITE hops Sam -> Alex -> Kim -> Lee, voice flows back the same way.
   Kim walks off: Lee loses its only path, so the others see "Lee lost signal".
   The moment Lee is back in Bluetooth range of anyone in the mesh, the path heals and Lee is back.
```

The app has two tabs: **Calls** and **Music**.

## How it works

### The mesh

- **Links.** Every phone keeps Bluetooth LE links to every MeshCall phone in range (up to 7), as both
  GATT client and server. When phones are on a Wi-Fi Direct group (during a call, or while moving music)
  they mesh over it too. Between two phones the router uses the freshest Wi-Fi link, else Bluetooth.
- **Relaying.** Every frame carries (origin, sequence, hop limit 8). Each phone hands every frame it
  hasn't seen before to its other neighbours, skipping the ones its sender already reached (neighbour
  lists travel in each link's 1-second HELLO). Every phone gets each frame once, along every path
  that exists, and no phone is in charge.
- **Map.** Each phone floods a short ANNOUNCE every 4 s, so everyone knows who's reachable and how
  ("Direct · Bluetooth", "3 hops via Sam"). You can call anyone on that list, however many hops away.

### Nearby list (Calls tab)

- Bluetooth scanning restarts every 10 s (the refresh button forces one; Android allows 5 scan starts per 30 s).
- A phone not heard from for 10 s leaves the list: direct neighbours after 4 s of missed hellos, phones further
  away once nobody lists them (10 s at most). Phones seen over Bluetooth but not linked into the mesh yet
  show as "Connecting…" and can't be called until they are (normally a second or two).
- **Previously connected** (`core/DeviceHistory.kt`): every phone you've been in the mesh with, kept across
  restarts, with "last seen" and how many calls you've had. Each can be forgotten, or the whole list cleared.
  When a phone comes back in range it moves back up to Nearby.

### Calls

- No host. Every member floods a PRESENCE each second plus its audio (Opus 16 kbps, 40 ms frames).
  Each phone mixes everyone it hears (one jitter buffer + decoder per speaker). Anyone can add people.
  The call goes on as long as anyone is in it.
- **Weak signal:** no presence from someone for 5 s means they're shown as "lost signal". Nobody else is
  affected. There's no rejoin step: when any path exists again, through anyone, their presence and
  audio arrive again and they're back. A phone cut off from everyone waits up to 10 minutes. If it gave
  up, the member with the lowest id rings it back in once the mesh can reach it (seat kept 15 minutes).
- **Wi-Fi fast lane:** the caller starts a Wi-Fi Direct group. If its owner leaves, the member with the
  lowest id starts a new one (higher "epoch"), and everyone moves to the newest one. Bluetooth carries
  the call in the meantime, and for anyone out of Wi-Fi range.
- **Audio routing:** earpiece, speaker, wired/USB headsets, Bluetooth headsets and car kits, switching
  automatically like a normal phone call. Calls are registered with Android's Telecom (self-managed), so
  headset answer/hang-up buttons and car kits work where the phone maker allows it.

### Music: getting songs

- **Search + download:** yt-dlp (bundled with its own Python and the QuickJS runtime via `youtubedl-android`)
  searches YouTube with `ytsearch`, no API key needed, and downloads the best audio-only stream (m4a or opus,
  not re-encoded). This needs internet (mobile data or a Wi-Fi network); nothing else in the Music tab does.
- **yt-dlp stays current.** The copy bundled in the library ages fast: YouTube answers old versions with
  HTTP 403 on downloads while search still works. It updates itself before the first download of the day, a
  failed download updates and retries (fetching YouTube's current challenge scripts), and *⋮ → Update yt-dlp*
  forces an update.
- **"Confirm you're not a bot".** YouTube puts this on some networks (mobile data especially). A download tries
  several of yt-dlp's YouTube clients (default, `tv`, `android_vr`, `mweb`, ...) before giving up, and
  remembers the one that worked. If all are blocked, *⋮ → Sign in to YouTube* signs in once on Google's page;
  the youtube.com cookies go to a private cookies.txt passed to yt-dlp (`--cookies`). Sign out deletes it.
  YouTube may flag accounts used heavily this way; a spare account is safer.
- **Covers:** YouTube thumbnails, saved next to the song and sent along with it to other phones, so phones
  without internet show them too.
- Errors show what yt-dlp actually said (bot check, video unavailable, no internet, ...), not a guess.

### Music: playlists

- A song can be in any number of playlists. A playlist is either on this phone only, or **shared with the
  mesh**: every phone in the group gets it and can edit it.
- **Sync = merge, not overwrite.** Shared playlists are a CRDT: the name and "deleted" are last-writer-wins,
  and each song has its own last-writer-wins "in the playlist" flag (hybrid logical clock, ties broken by
  phone id). Every phone floods a digest (one hash per shared playlist) every 10 s and right after a
  change, even when it shares nothing (that's how others know it takes part). A phone whose hash differs
  pushes its copy; a phone missing a playlist pulls it. Edits made out of range merge as soon as any path
  exists again. Deleting a shared playlist deletes it for everyone.
- **Sync status.** A card at the top of the Music tab says who music syncs with ("Music syncs with Rahul's
  phone"), or why not: no phones linked, or a phone that's linked but never answers music sync (an older
  MeshCall). Each shared playlist shows "Synced with 2 phones" / "Syncing…".

### Music: moving songs between phones

Song files are too big for Bluetooth, so they always go over **Wi-Fi Direct TCP** (port 47801). Every
phone serves the songs it has to anyone on its Wi-Fi Direct group; a phone leaves a group music brought it
onto after 45 s with nothing moving.

- **On request.** *Get* on a song asks the mesh who has it (WANT/HAVE) and fetches it from the nearest phone
  that does: directly if you're already on the same Wi-Fi Direct group, otherwise that phone opens a group
  (or shares the one it's on) and you join it. If no nearby phone has it, it's downloaded from YouTube.
- **Every shared song, automatically** (on by default, *⋮ → Get shared songs automatically*): whenever a
  shared playlist changes, or a phone comes into range, each phone fetches the songs from shared playlists
  it's missing. Songs it can't get yet show a grey "Waiting: <why>" and are retried every 30 s.
- **Sync all songs** (`music/LibrarySync.kt`): every phone ends up with every song any phone has downloaded,
  playlist or not.
  - When a phone joins, each side asks the other for its song list. If they differ, a popup offers
    **Sync Now** ("12 songs will come to this phone, 5 will go to Rahul's phone"). *Sync all songs* on the
    Music tab starts one any time.
  - Sync Now on any phone floods SYNC_START. That phone opens one Wi-Fi Direct group for everybody, every
    phone joins it, collects every phone's song list and fetches what it lacks, grouped by phone.
  - A sheet on every phone shows each song coming in, **which phone it's coming from** and its progress, plus
    what this phone is sending to whom. *Hide* keeps it running behind a "Syncing songs" bar.
  - If two phones tap Sync Now at once (both get the popup), the lower session id wins and the other joins it.
  - "Not now", or a finished sync, mutes the popup for those phones for 30 min.

### Music: playback and listening together

- **Player:** Media3/ExoPlayer with a mini player above the tabs, a media notification, lock-screen controls
  and headset buttons.
- **Listen together** (`music/Party.kt`): one phone taps *Start*; the others see "Name is playing …" and
  *Join*, and hear the same song at the same moment. The host floods its player state twice a second; each
  listener syncs its clock to the host's (ping/pong, fastest round trip wins, like NTP) and steers its
  player: seeks for big gaps, plays up to 10% faster/slower (pitch kept) for small ones. Songs a listener
  lacks come from the host over Wi-Fi Direct first, and the next three in the host's queue are fetched
  ahead. Play, pause and skip on the host apply everywhere; touching the controls on a listener's phone
  leaves the session.
- **Calls come first:** music pauses for a call (audio focus) and resumes after. During a call, files only
  move between phones already on the call's Wi-Fi group, and nobody starts a music group.

## Stack

| Layer | What | Where |
|---|---|---|
| UI | Jetpack Compose, Material 3 (dynamic color on Android 12+), Coil for covers | `ui/` |
| Discovery | BLE advertising (service UUID + id + name in scan response), 10 s scan cycle | `ble/BleDiscovery.kt` |
| Mesh router | Flooding with dedup, neighbour coverage, hop limit, mesh map | `mesh/MeshRouter.kt` |
| BLE links | GATT server + client per phone, chunked frames with flow control | `mesh/BleLinks.kt`, `mesh/Chunks.kt` |
| Wi-Fi links | UDP over the Wi-Fi Direct group (beacon + unicast hello) | `mesh/WifiLinks.kt` |
| Wi-Fi Direct | Group create/join via `WifiP2pConfig.Builder` (no "accept?" dialog), one lock shared by calls and music | `wifi/WifiDirectLink.kt` |
| Device history | Previously connected phones, last seen, call counts | `core/DeviceHistory.kt` |
| Call logic | Hostless calls: invite, presence, drop + return, fast-lane election | `call/CallManager.kt` |
| Audio I/O | `AudioRecord` (VOICE_COMMUNICATION + AEC/NS/AGC), `AudioTrack` | `audio/AudioPipeline.kt` |
| Audio routing | Earpiece, speaker, wired/USB, Bluetooth headsets + car kits (HFP, LE Audio), hearing aids; auto-switch like a phone call | `audio/AudioRouter.kt` |
| System calls | Self-managed Telecom `ConnectionService`: headset answer/hang-up buttons, car kits, cellular call conflicts; Telecom routes audio when it has the call | `telecom/` |
| Native (JNI + CMake) | **libopus 1.5.2** codec with in-band FEC + jitter buffer with PLC | `app/src/main/cpp/` |
| YouTube | yt-dlp search/download, self-update, client fallback, cookie sign-in | `music/YouTube.kt`, `music/YouTubeLoginActivity.kt` |
| Music library | Playlists (CRDT), downloaded files, covers, persistence | `music/MusicModel.kt`, `music/MusicStore.kt` |
| Music sync | Playlist digests/merge, WANT/HAVE, Wi-Fi Direct TCP file transfer, auto-fetch, sync status | `music/MusicSync.kt`, `music/Music.kt` |
| Sync all songs | Song-list exchange, join prompt, shared group, per-song progress | `music/LibrarySync.kt`, `ui/SyncSongsUi.kt` |
| Playback | Media3 ExoPlayer + `MediaSessionService` (notification, lock screen) | `music/MusicPlayer.kt`, `music/MusicService.kt` |
| Listen together | Host state flood, NTP-style clock sync, drift correction | `music/Party.kt` |
| Wire format | Frames and messages | `core/Protocol.kt`, `music/MusicWire.kt`, `music/Party.kt` |
| Background | Foreground service keeps you in the mesh (reachable + relaying), call notifications | `service/MeshCallService.kt` |

## Build & run

1. Open the folder in **Android Studio** (Ladybug or newer). Let it sync. It downloads Gradle 8.11.1, AGP 8.7.3, the NDK and CMake 3.22.1 if they're missing.
2. **Git must be on your PATH**. CMake clones libopus from GitHub on the first native build (`FetchContent`).
   No git or no network? Download the opus 1.5.2 source, put it in `app/src/main/cpp/opus/`, and in `CMakeLists.txt` replace the `FetchContent_*` block with `add_subdirectory(opus)`.
3. Build: `./gradlew :app:assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`.
4. Install the **same build on every phone** (Android 10 or newer). The emulator has no BLE or Wi-Fi Direct.
5. On every phone: grant the permissions and switch on **Bluetooth** (required) and **Wi-Fi** (recommended for calls, needed
   to move songs). Wi-Fi only has to be on, not connected to anything.
   On Android 10–11, **Location** must be on for Bluetooth scanning; on Android 10–12, for Wi-Fi Direct.
6. **Calls tab:** each phone shows the others under *Nearby* → tap call, or **Group call** to pick several.
7. **Music tab:** search YouTube (needs internet), download songs, add them to a playlist with *Share with the
   mesh* ticked. Other phones get the playlist and its songs by themselves; when a phone joins, the *Sync songs?*
   popup offers to sync everything. Play a song and tap *Start* under *Listen together* to listen in sync.
8. Unit tests: `./gradlew :app:testDebugUnitTest`.

Tip: test calls in two different rooms, or keep the earpiece (not the speaker) active. Two phones side by side will feed back.

## What's verified

- The native engine (Opus + jitter buffer) was compiled against real libopus 1.5.2 and tested on a desktop host with AddressSanitizer:
  clean audio, 16-bit sequence wrap-around, 5% loss (all recovered by FEC), 15% loss with reordering + duplicates, and a 1 s mute gap. No memory errors.
- The full Gradle build and lint pass.
- 38 unit tests:
  - Mesh router in simulated networks: 200 random topologies with each frame delivered exactly once, relaying
    around broken links, a dropped phone returning next to a different phone, hop limit.
  - BLE chunk packing at every MTU, and every message's encoding.
  - Playlist merging: 100 random three-phone edit histories converge to the same state in any merge order;
    big playlists split into frames and merge back; hostile song ids are rejected.
  - Listen together: clock offset within half the best round trip under uneven delays.
  - Sync all songs: a 300-song library split into pages comes back whole; sync-start messages round-trip.
- **Not yet done:** a test on real phones. That covers calls, music sync, Wi-Fi Direct file transfer, listen
  together and the YouTube download path. Expect tuning on first run (BLE throughput and Wi-Fi Direct
  behaviour differ a lot between phone models).

## Known MVP limitations (and next steps)

- **Security:** frames, including Wi-Fi group passwords, travel in plaintext and every phone in the mesh relays them.
  Anyone on a music Wi-Fi Direct group can fetch any song from any phone on it.
  Next step: per-call key from the invite (ECDH), AES-GCM on PRESENCE/AUDIO, relays forward ciphertext they can't read.
- **Bluetooth bandwidth.** A BLE hop carries roughly 3–5 simultaneous voice streams, depending on the phones.
  Audio is the first thing dropped when a link is congested. Group calls sound best when most people are also on the Wi-Fi lane.
- **Flooding** sends audio to every phone in the mesh, including ones not in the call (they relay, they don't play it).
  Fine for tens of phones, not hundreds. Next step: limit audio to the shortest paths between members.
- **One Wi-Fi Direct group per phone.** Calls and music share it: a call takes it over, and a phone can't be on
  two music groups at once, so songs from different phones arrive one phone at a time.
- **Phone-to-phone through the group owner.** *Sync all songs* puts everyone on one group. Some phones' group owners
  don't pass traffic between their clients; then clients get songs from the owner, and the rest fail with
  "isn't on the shared Wi-Fi link" (retry, or sync again with another phone starting it).
- **Listen together:** Bluetooth headphones add their own delay (~150–250 ms) that the app can't see, so someone
  on Bluetooth headphones hears it slightly late.
- **Background:** relaying and staying reachable need the foreground service (the "MeshCall is on" notification).
  On Android 14+, if the system restarts it in the background it can't get the microphone type. Open the app once.
- **Headset buttons and car kits** depend on the Android version and the phone maker: Telecom has to pass self-managed calls on to Bluetooth (most phones on Android 12+ do; Android Auto does). If Telecom refuses a call, it still works, just without them.
- **One call at a time** per phone. A second invite gets "busy" (the phone still relays the other call).
- BLE manufacturer ID `0xFFFF` is the "testing" ID. Fine for development, not for a store release.
- **Versions:** wire format v3. Builds from before the Music tab ignore music messages; the Music tab's status card
  names phones that don't answer music sync. Update every phone.
- **Storage:** songs and covers live in the app's private storage (`files/music/`). They're deleted when the app is
  uninstalled, and *Sync all songs* copies every song to every phone, so space adds up.
- **App size:** yt-dlp brings its own Python (~14 MB per CPU type, three are bundled, ~115 MB debug APK). For a
  smaller install, enable ABI splits so each phone gets only its own.
- **YouTube:** downloading breaks YouTube's terms of service, and passing songs between phones can infringe
  copyright depending on where you are. Fine for personal use; rethink before any public release. yt-dlp also
  breaks from time to time when YouTube changes; it updates itself, and *Update yt-dlp* forces it.
- **Music traffic over Bluetooth** is small: the playlist digest (≈25 bytes per playlist every 10 s), listen-together
  state (≈150 bytes twice a second while hosting), song lists only when phones join or sync. A large playlist's
  full state (≈3 KB per 40 songs) only moves when something actually differs.

## Tuning knobs

- `core/Protocol.kt`: audio (sample rate, bitrate, frame size, jitter depth), mesh (`DEFAULT_TTL`, `MAX_BLE_LINKS`,
  hello/announce intervals, link and node timeouts) and calls (`MAX_PARTICIPANTS`, `DROP_AFTER_MS`, `REJOIN_WINDOW_MS`, `SEAT_HOLD_MS`).
- `ble/BleDiscovery.kt`: `SCAN_CYCLE_MS` (10 s scan restart), `PEER_TTL_MS` (10 s until a silent phone leaves Nearby).
- `music/MusicSync.kt`: digest interval, push pacing, `GROUP_IDLE_MS` (leave a music Wi-Fi group), `SILENT_AFTER_MS`.
- `music/Music.kt`: `AUTO_INTERVAL_MS` (retry for shared songs). `music/LibrarySync.kt`: `SNOOZE_MS` (popup mute).
- `music/Party.kt`: broadcast rate, seek threshold, in-sync window, max speed correction.
- `music/YouTube.kt`: `CLIENTS` (yt-dlp YouTube clients to try, in order), daily update interval.
- `voice_engine.cpp`: FEC / expected packet loss, Opus complexity, PLC limits.
