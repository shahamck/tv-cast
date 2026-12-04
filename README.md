# TV Cast

Send links, photos, videos, music and live screen/camera streams to the Mi TV from any
phone or computer on the home Wi-Fi. Senders don't install anything: they open a web
page that the TV itself serves.

```
 phone / Mac browser  ──HTTP + WebSocket──▶  TV Cast app on the TV (port 8080, https 8444)
   web sender (web/)                          ├─ Java server (core/)  pairing, uploads, relay
                                              └─ WebView receiver page (web/receiver.*)
                                                   plays video/photo/audio, WebRTC streams,
                                                   hands YouTube links to the YouTube app
```

## What a sender can do

| | Mac (Chrome / Safari) | iPhone (Safari) |
|---|---|---|
| Send a YouTube / web link | ✓ (or drag a link onto the page, or paste) | ✓ |
| Play videos & music from the device (streamed, nothing stored on the TV) | ✓ (also drag & drop) | ✓ (keep Safari open, screen on) |
| Show photos | ✓ | ✓ (HEIC photos are converted to JPEG) |
| Choose the audio track (dual-audio MKV/MP4), like VLC | ✓ | ✓ |
| Subtitles for videos (SRT, VTT, ASS) | ✓ | ✓ |
| Take a photo/video and send it | – | ✓ |
| Play / pause / seek / TV volume / stop | ✓ | ✓ |
| Mirror a tab, window or screen (WebRTC) | ✓ in secure mode | iOS can't capture the screen |
| Live camera (WebRTC) | ✓ in secure mode | ✓ in secure mode |

**Secure mode.** Browsers only allow screen and camera capture on `https://` pages. The
TV also serves the sender over https, on `https://<tv-ip>:8444` for this TV (8443 is taken
by the TV's Cast service, so the app uses the next free port), with a certificate it generated
itself, so the browser shows a one-time "not private" warning. The sender app explains
this and carries the pairing over, so you don't need to enter the PIN again.

**Privacy.** Everything stays on the LAN. A sender has to enter the 4-digit PIN shown on
the TV (scanning the QR code fills it in). After 5 wrong tries an address is locked for
a minute, and after 12 wrong tries the TV shows a new PIN. Paired devices are remembered.
Press **Menu** on the remote while TV Cast is open to forget them all. Only IP addresses,
`localhost` and `.local` names can reach the server, which blocks DNS-rebinding attacks
from web pages. Uploads are deleted when the app restarts.

## Layout

```
core/src/…/core/   CastServer (HTTP, WebSocket relay, uploads, Range streaming), Tls (self-signed cert), Util
android/           AndroidManifest, MainActivity (WebView + native bridge), NativePlayer (ExoPlayer), CastService, BootReceiver, res/
web/               index.html + app.js/css (sender), receiver.html/js/css (TV screen), vendor/qrcode.js (MIT)
dev/DevMain.java   runs the same server on the Mac
libs.sh            downloads Media3 ExoPlayer + Guava into libs/ (pinned SHA-256)
build.sh           javac → d8 → aapt2 → zipalign → apksigner  ⇒  dist/tv-cast.apk
sideload.sh        adb install over the network
dev.sh             local test server
```

## Toolchain (one time, about 1 GB)

```bash
brew install openjdk@17
```

```bash
brew install --cask android-commandlinetools
```

```bash
yes | sdkmanager --sdk_root=/opt/homebrew/share/android-commandlinetools "platform-tools" "build-tools;37.0.0" "platforms;android-34"
```

No Gradle or Android Studio is needed. `build.sh` calls the SDK tools directly. The first build
runs `libs.sh`, which downloads ExoPlayer (AndroidX Media3 1.11.1) and Guava from Google Maven and
Maven Central and refuses any file whose SHA-256 doesn't match the pinned one. Build-tools 37 is
needed because older `d8` versions crash on Media3's bytecode.

## Build

```bash
./build.sh
```

This makes `dist/tv-cast.apk`. The first build also creates a signing key in `keystore/`.
**Keep that folder.** Android only accepts updates signed with the same key.

## Test on the Mac (no TV needed)

```bash
./dev.sh
```

It prints a receiver URL (open it in one browser tab: that tab plays the part of the TV) and
a sender URL with the PIN. On an iPhone on the same Wi-Fi, open `http://<mac-ip>:8080`.
In this desktop mode, web pages and YouTube open in an iframe instead of the YouTube app.

## Put it on the TV

### 1. Turn on debugging on the TV (one time)

1. On the TV, open **Settings** (gear icon) › **Device Preferences** › **About**.
2. Scroll to **Build** and press **OK** on it 7 times, until it says *"You are now a developer"*.
3. Go back to **Device Preferences** › **Developer options**.
4. Turn on **USB debugging**. If you also see **Network debugging** or **ADB over network**, turn that on too.
   - If you only see **Wireless debugging** (Android 11+), turn it on, open it, choose
     **Pair device with pairing code**, then run `./sideload.sh pair <ip>:<pair-port> <code>` on the Mac.
     After that, use the **IP address & Port** shown on that screen with `./sideload.sh <ip>:<port>`.

### 2. Install

```bash
./sideload.sh
```

The first time, the TV asks **"Allow USB debugging?"**. Tick **Always allow from this
computer** and choose **OK**. The script installs the app, lets it come to the front when
something is cast, and opens it.

TV Cast then shows up in the TV's **Apps** row. It also starts at boot, so phones can cast
without opening it first.

### 3. Afterwards

You can turn **USB debugging** off again. Turn it back on before you install an update
(`./build.sh && ./sideload.sh`).

## Notes and limits

- **Movies are streamed, not uploaded.** The file stays on the phone or Mac. The TV asks that
  page for 256 KB blocks as its player needs them, so the TV's 1.4 GB of free space doesn't
  matter. Keep the sending page open: if it closes, the TV stops and says so, and reopening
  the page picks up where it left off. Photos are still uploaded, since they're small.
- **Subtitles.** Picking a video from the device asks "Add subtitles?". Pick a subtitle file
  together with the video (same name, e.g. `Movie.mkv` + `Movie.en.srt`) and it's added
  without asking. While a video plays, the Now Playing card can add or change subtitles, shift
  their timing in 0.5 s steps, or turn them off. SRT, WebVTT and ASS/SSA work, in UTF-8,
  UTF-16 or Windows-1252. The TV page draws them, so they work in both players.
  Subtitle tracks built into MKV files aren't shown yet.
- **Audio tracks.** When a video is picked, the phone reads its track list from the file
  (MKV/WebM and MP4/MOV headers only). Videos with more than one audio track play in the TV
  player, and the Now Playing card gets an **Audio** menu, e.g. "Hindi · Hindi Dub · AC3 5.1".
  Switching happens mid-movie without restarting. On the TV remote, **Menu** during a video
  steps through the audio tracks (when nothing plays, Menu still offers to forget paired devices).
- **Two players.** MP4/WebM play in the page's own player. MKV/AVI/TS files, and files the
  web player can't decode (e.g. AC3/DTS audio, which it plays silently), switch to Android's
  ExoPlayer, which uses the TV's hardware decoders (AC3, E-AC3, DTS, DTS-HD, HEVC). Play, pause,
  seek and stop from the phone work in both. (The Mi video player only opens local files, and
  the TV's built-in Android player hides all but one audio track of an MKV, so neither is used.)
- **Wi-Fi is the limit.** This TV is on 2.4 GHz with a weak signal (about −70 dBm), which
  measured ~10 Mbps. That's fine for most 1080p movies (2–6 Mbps), tight for high-bitrate
  rips, and not enough for 4K. Moving the TV to the router's 5 GHz network, or using an
  Ethernet cable, would help most.
- Web pages open full screen on the TV. Press **Back** on the remote to return.
- Screen mirroring sends tab audio in Chrome. macOS doesn't let browsers capture system audio.
- On this TV (Android 11, WebView 142), sending a link or file brings TV Cast back over YouTube
  automatically. `sideload.sh` grants the permission that allows this.
- Debugging the TV page: with adb connected, open `chrome://inspect` in Chrome on the Mac.
