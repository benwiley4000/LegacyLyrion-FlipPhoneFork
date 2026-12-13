<p align="center"><img src="art/legacylyrion_512.png" width="160" alt="LegacyLyrion icon"></p>

# LegacyLyrion

A [Lyrion Music Server](https://lyrion.org) (formerly Logitech Media Server / Squeezebox Server) client for **old Android phones, 4.0 Ice Cream Sandwich and newer**. It is a Spotify-first remote that also plays YouTube Music and your own library, and at the same time it turns the phone itself into a Squeezebox player.

Built for giving phones from the 2011 to 2014 era a second life as music players, and made to look at home on each maker's own skin.

## Features

- **Spotify first.** Search and browse Spotify through the [Spotty](https://github.com/michaelherger/Spotty-Plugin) plugin: results grouped into top result, songs, artists, albums and playlists; your Daily Mixes and playlists on the home screen. Tap a song to play it with the rest of the list queued after it.
- **YouTube Music.** Pick *YouTube Music* as the music source (menu > *Music source*) to browse and search it through the [YouTube Music for LMS](https://github.com/schmij97/lms-ytmusic) plugin: Featured, New Releases and Charts as shelves on the home screen, Moods & Genres and Podcasts, and search grouped into songs, artists, albums and playlists.
- **Local library.** The third music source shows only the music stored on your Lyrion server, with the same search and home screen.
- **The phone is a player.** Built-in SlimProto player: Lyrion sees the phone as a Squeezebox named `Android - <model>` (for example `Android - LT26i`), and it plays through the phone's speaker or headphones. Each phone gets its own player ID, so several phones can play at once.
- **Control any player.** Pick any Lyrion player (Squeezebox, piCorePlayer, squeezelite, another phone) and control it.
- **Stock-player behaviour.** Media notification with artwork and previous / play / next, lock-screen controls, headset and Bluetooth buttons, pause when headphones are unplugged, and the phone's own sound effects (equaliser, Walkman / ClearAudio+ and similar) applied to playback.
- **Native look on each skin.** Uses the maker's own theme where it has one: HTC Sense 5 (dark by default, light optional, with HTC's action bar, text fields and section bars), LG Optimus UI, Sony Xperia (the carbon background, Sony's section headers and the accent colour of the phone's chosen theme, with a Now Playing screen in the style of the Walkman player), and Samsung and other skins through Android's device theme. Plain Holo light and dark can be picked on any phone, and Material light and dark on Android 5.0 and newer.
- **UI size.** *Settings > Size* draws the whole app smaller or larger (60 to 125%), like changing the phone's DPI for this app only; handy on 240x320 flip phones.
- **Password-protected servers.** If the server (Lyrion's own password protection, or a proxy in front of it) asks for a login, the app asks for a username and password once and sends them with every request to that server (HTTP Basic). They are stored on the phone only; ⋮ > *Server login* changes or removes them.
- **Away from home, over https.** With the [LyrionJS](https://github.com/JameZUK/LyrionJS) plugin on the server, the phone can be a player through Lyrion's normal web port, so a single https port through a reverse proxy is enough (see *Using it away from home*).
- **Gapless playback.** The phone tells Lyrion a track is done decoding shortly before it ends, so Lyrion sends the next one early; it is fetched while the last plays and takes over the moment that ends (chained with Android's `setNextMediaPlayer` on 4.1+, started the instant the last one ends on 4.0). This needs the player to know the track's length; if it doesn't, tracks change as before. *Player log* shows what happened.
- **First-run setup** finds your Lyrion server on the Wi-Fi automatically, or takes an address by hand, then checks which music plugins the server has: with none it starts in your library, with one it starts there, and with both Spotty and YouTube Music it asks which should be the main source.
- **Updates itself** from this repository's GitHub releases (Android 4.1 and newer; see below).

## Requirements

- Android 4.0 or newer (tested on Sony Xperia S / 4.1.2, HTC One M7 / 4.2.2, LG G2 / 4.4.2).
- Lyrion Music Server 8 or 9 on your network. Linux (a Raspberry Pi, NAS or home server) or a Mac is the recommended host. Windows works too, but on a PC with more than one network adapter (Wi-Fi and Ethernet together, a VPN, or the virtual adapters VirtualBox, Hyper-V, WSL or Docker add) Lyrion for Windows can end up listening on the wrong one, and phones then can't find it, can't connect, or connect but stay silent. See the setup guide's troubleshooting section for the fix.
- For Spotify: the Spotty plugin and a Spotify Premium account.
- For YouTube Music: the YouTube Music for LMS plugin (no account needed), which needs Python 3 and its yt-dlp downloader on the server.
- For playback on the phone: Lyrion must be able to convert to MP3 (the phone player asks for MP3 only, because that's what every Android 4.x phone decodes reliably). The Windows and macOS builds of Lyrion include the converter; on Linux, install `lame`.

See **[docs/setup-guide.md](docs/setup-guide.md)** for a step-by-step install of Lyrion, Spotty and the app.

## Install

Download the APK from the [latest release](../../releases/latest) on the phone, allow *Unknown sources* in Settings > Security, and open it.

If you sideloaded a test build before 1.0.0, uninstall it first: release builds are signed with a different key.

## Updates

The app checks this repository's latest release once a day (and from *Check for updates* in the menu). A release whose tag (for example `v1.1.0`) is newer than the installed version, with an `.apk` attached, is offered for download and install.

GitHub requires TLS 1.2. Android 4.1 to 4.3 have it but leave it switched off, so the updater turns it on. **Android 4.0 cannot reach GitHub at all**; update those phones by downloading the APK from another device or a computer.

## Using it away from home

Browsing, control and a login already work through a reverse proxy: type the address with its protocol in the server field (`https://music.example.com`) and the port in the port field (for example `9100`; leave it empty or `443` for the standard one). To also play on the phone from outside, without exposing Lyrion's player port (3483):

1. Install the **LyrionJS** plugin on the server. It lets a player connect through a WebSocket on the web port.
2. In the app, *Settings > Phone player connection* picks how the phone connects: *SlimProto (port 3483)* is the default for a plain address, *LyrionJS bridge (web port)* needs only the one http/https port, and *Automatic* (the default) uses the bridge for an address typed with a protocol.
3. Your reverse proxy must pass WebSocket upgrades to Lyrion. For nginx:

```
location / {
    proxy_pass http://127.0.0.1:9000;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
    proxy_read_timeout 120s;
}
```

Through the bridge the phone shows up in Lyrion as a separate player (its ID starts with `02:4c:4a`, the prefix LyrionJS reserves), and the audio comes from the same address. If the connection drops for a few seconds (a phone changing networks) it is resumed without Lyrion noticing. If Lyrion has a password, the same login is used.

Limits: https needs TLS 1.2, which Android 4.1 to 4.3 have but leave off (the app switches it on) and Android 4.0 does not have, so those phones keep using the plain connection. Phones older than Android 7.1 may not trust certificates from Let's Encrypt, whose root they lack; use a certificate from another authority or install that root on the phone.

### Switching between servers

Each server you connect to is saved, with everything that belongs to it: its address and port, which player is controlled, whether the phone is a player and how it connects, the music source and the login. *Menu > Find server* lists the servers found on the network and the ones you saved; tapping one brings all of its settings back. A saved server that is found on the network is listed once, among the found ones, and still gets its saved settings. A server seen for the first time starts from defaults. Press and hold a saved server to forget it (and its login). The look and size of the app are shared by all servers. *Settings* has the name and settings of the server in use.

*Find server* has two lists. **Available servers** holds the servers found on the Wi-Fi *and* every saved server that answers from where the phone is now, so a saved address behind a reverse proxy shows up there as soon as you are away from home. **Saved servers not reachable now** holds the rest, which you can still tap to try.

#### When the server goes away

If the server in use stops answering (you left the Wi-Fi, its address stopped working) the app notices, whether the phone connects as a player over SlimProto or over the LyrionJS bridge, and looks through your saved servers.

If another one can be reached **and it can take over the music**, the app goes there by itself, without asking, so moving from one Wi-Fi network to another, or from Wi-Fi to mobile data, carries on with the same song (see *Carrying the music over*). A toast says which server it moved to. Only a server that is the same Lyrion server under another address qualifies: the app checks that the player you were using is known there and that its playlist is the one you were playing, so a different Lyrion server that merely remembers this phone is not mistaken for it.

If no server could take over, you are always told that the connection failed: a dialog if the app is open, a notification if it is not. It lists the servers that can be reached (it says so when there are none) and leads to *Find server*. While the notification stands the app keeps looking for a few minutes, since mobile data can take a moment to come up, and moves by itself if a server that can take over turns up; the notification then goes away. If the server comes back on its own, it goes away too.

#### Carrying the music over

When the music is carried over, whether by itself or because you picked a server in *Find server*, and the player you were controlling is also known to the new server (it is the same Lyrion server under another address), the app does not start a fresh session. The player of the new server is synced to the old one and, if the old one is gone, the old one then leaves the group, like moving a session between players in Squeezer, so you carry on from the same playlist on a player that stands on its own. The decision is taken as soon as the server is chosen, without waiting for the phone's player to connect, and until it has been carried out the phone's player is muted for any new stream and the screens wait for the player's status, so the track the new server had queued before is neither heard nor shown. Whatever the phone is playing from its buffer meanwhile is not muted and plays on until the new stream replaces it.

How the position is picked up depends on the old player:

- **Lyrion still has it playing** (a speaker you were only controlling, or this phone in the seconds before Lyrion notices it left): Lyrion starts the new player at the old one's current position, as it does for any sync. A speaker that is still playing is joined and stays in its group; the phone that just left is replaced (synced, then unsynced), the way Squeezer moves a playlist from one player to another, with no restart.
- **It is gone** (it was this phone, now connecting another way; with the bridge the phone is a different player ID than over SlimProto): its current track is restarted at the position it had reached. When the old player was this phone the app knows that exactly: a lost connection often leaves the rest of the track in the phone's buffer, so the music played on for some seconds after the loss, and the position is taken from how far the phone's own player got, not from when the connection broke.
- **It was paused**: the phone is synced and stays paused.

The phone's own player has to reconnect to the new server (a new WebSocket for the bridge, a new socket for SlimProto) and the stream starts again, so expect a short rebuffer rather than a seamless join when the phone itself is the player that moves networks. When the old player is another device that stays on, its own connection is never cut, but Lyrion restarts the group's stream when the phone joins, so that can re-buffer briefly too.

## Building

The project is a plain Gradle project (Android Gradle Plugin 4.2.2, Gradle 6.9, JDK 8, SDK 28, no dependencies).

```
gradle assembleDebug
```

Releases are built by GitHub Actions: pushing a tag like `v1.1.0` builds an APK signed with the release key (stored as repository secrets) and publishes it as a release. See `.github/workflows/release.yml`.

## How it works

- **Browsing and control** use Lyrion's JSON-RPC API (`/jsonrpc.js`). Spotify and YouTube Music browsing go through the plugins' Squeezebox-controller (Jive) menus, the same ones a Squeezebox Touch uses, so both share one code path.
- **Playback on the phone** is a small SlimProto client (TCP port 3483) that streams MP3 from Lyrion into Android's `MediaPlayer`. Through the LyrionJS bridge the same client talks SlimProto over a WebSocket (`/plugins/LyrionJS/ws`, `WsClient` and `BridgeLink`) and streams from the web port.
- **Skins:** most makers restyle Android's `Theme.DeviceDefault`, so the app just uses it. HTC Sense and LG keep their looks in their own resource packages (`com.htc`, `com.lge.internal`); the app detects and loads those at runtime, and reaches HTC's widget classes by reflection, so one APK runs everywhere.
- **Icons** are SVG files in `res/raw`, drawn by a small built-in SVG path renderer (Android 4.x has no vector drawables), so they stay sharp at every screen density.

## Credits

See [NOTICE](NOTICE). Spotify is a trademark of Spotify AB; YouTube and YouTube Music are trademarks of Google LLC. This project is not affiliated with Spotify, Google, Lyrion or Logitech. Spotify and YouTube Music playback depend on third-party plugins (Spotty, YouTube Music for LMS) that describe themselves as unofficial and may stop working when those services change; use them at your own risk and within the services' terms.
