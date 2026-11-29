# Casnt

Cast your **Meta Quest 3** to your **Windows PC**, with a cartoony gold UI.
By calm.chasm.

## What's in Stage 1
- **Pairing:** the PC shows a 6-digit code (it changes every 10 minutes and after each pairing). Type it on the Quest, answer **"Is this PC yours? <PC name>"**, and you're paired. One Quest can pair with several PCs.
- **Greetings:** "Good morning / afternoon / evening, <name>". The PC uses its own name, and the Quest uses the name you type on first launch. You can hide the greeting in Settings.
- **Cast to PC:** a big button on the Quest. You choose **Everything** (menus included) or **Just an app** (Horizon OS hides the Meta menus, and it needs the Android 14-based Horizon OS). Then the PC asks **"Meta Quest 3 (Name) is trying to cast to you. Do you accept?"**
- **Works while the window is closed:** Casnt starts with Windows and waits in the tray, so the accept popup still shows up.
- **PC viewer:** windowed or fullscreen, with game audio and mic audio from the Quest, mute buttons and a Stop button.
- **Connection:** Wi-Fi, or USB. When the Quest is plugged in and adb is found (SideQuest's adb works), Casnt forwards its port over the cable.
- **TikTok LIVE button:** asks "Do you have TikTok LIVE Studio installed?", then checks the PC for it and offers the download if it's missing.
- **Look:** cartoony gold with black outlines, or a clean dark/light look picked in Settings.

## New in 0.2.0
- **Quality:** Potato / Medium / Good / Custom. Good is "Set resolution" (1440p) or "Max" (up to 4K72). Quality can be switched live from the Quest or the PC.
- **FOV and Smoothness** on the PC. FOV zooms into the view. Smoothness is a stabilizer that steadies head shake.
- **Audio:** game audio and mic toggles on both sides, plus volume up to 200% on the PC.
- **Stats:** battery, ping, FPS and bitrate, all off by default.
- **More:** recording to webm, and a settings panel beside the cast when it isn't fullscreen.
- **USB instant connect** (on by default): plug the Quest in and it pairs with no code. Casnt bundles its own adb.
- **Updaters:** the PC updates itself from GitHub releases. The Quest can update itself, or the PC can install the new Quest app over USB.
- **More settings:** popup position, auto-accept, auto-decline time, default cast mode, start quality, sound effects, animations, and an Experimental section.
- **Fixes:** Quest screens now shrink to fit the panel, so nothing goes off-screen.

## New in 0.3.0: TikTok LIVE + Cast Player
**TikTok LIVE (PC)**, a Tikfinity-style toolkit:
- **Connect:** type your @username. Casnt waits until you go LIVE and reconnects on its own.
- **Live tab:** live feed, stats, the top gifter, and test buttons so you can try everything without being LIVE.
- **TTS:** reads all chat, a `!tts` command, gifters only or followers only. Pick the Windows voice, speed, pitch and volume. Add blocked words and viewers, a per-viewer cooldown and a queue limit. It can also read gifts and follows.
- **Alerts:** gifts (with a minimum value), follows, shares, subs and like milestones, each with its own sound.
- **28 preset sound effects** (air horn, applause, fanfare, level up, ka-ching, sad trombone…) plus your own MP3/WAV files. Viewers can play them with `!sound name`, with a cooldown.
- **Actions & events:** when a gift, follow, share, sub, every N likes, a chat command or a keyword happens, Casnt can play a sound, say something, show an alert, **press keys in a game**, or show it on the Quest. Each action has its own cooldown and a per-viewer cooldown.
- **Goals:** likes, follows, diamonds, shares, subs and viewers.
- **Viewer points**, with `!points` and `!top`.
- **Overlays** for TikTok LIVE Studio or OBS: alerts, chat, goals, top gifters, gift wall, counters, points, or all of them at once.

**TikTok LIVE (Quest):** the live feed, stats, connect/disconnect, TTS on/off and skip, sounds and alerts on/off, a soundboard and test events.

**Cast Player** (off by default, turned on from the Quest):
- **Setup:** it asks "Do you have Spotify on your PC?", checks the PC, and if Spotify is missing it opens the download on the PC.
- **Controls:** shows what's playing with the album art, plus play/pause, next and back. This works with any Spotify account.
- **Search and playlists** need a linked Spotify account (Casnt on the PC → Settings → Cast Player). Starting a song from the Quest also needs Spotify Premium; without it, Casnt opens the song in Spotify on the PC instead.

## Version numbers
- **Big update:** the first number goes up by one (0.4.0 → **1.0.0**).
- **Medium update:** the middle number goes up (1.0.0 → 1.1.0).
- **Small update:** the last number goes up (1.0.0 → 1.0.1).

## New in 1.0.0: The Big Update (Go Live)
Go Live now has tabs: **📡 Stream · 💬 Chat · 🎨 Overlays · 🎬 Scenes · ✂ Clips**, plus **📱 Phone**.

**Streaming**
- **Multistream:** go live on two platforms at once (e.g. Twitch + YouTube), with both chats merged.
- **Auto quality:** if the Wi-Fi struggles, the bitrate drops by itself, then climbs back when the Wi-Fi recovers.
- **Record the whole stream** to Movies/Casnt Recordings. It's optional and can start automatically. You can also start it while live, or from the notification.

**Twitch login** (device code at twitch.tv/activate)
- Fills in your stream key and sets your title.
- Sends chat (typed, by voice in the headset, or by voice from your phone).
- Gives you follow alerts and your viewer count.
- Needs a free Client ID from dev.twitch.tv (client type: Public).

**Chat & viewers**
- Chat polls: viewers type 1, 2, 3. Results show on stream and are posted in Twitch chat.
- **!commands** with pop-ups on stream.
- **Viewer TTS:** gift, sub, raid and Super Chat messages are read out on stream.
- Viewer counts from Twitch, YouTube and TikTok, added together.
- **Read chat in your headset:** pick the voice and speed, or read alerts only. It skips links, spam and words you block.
- **TikTok chat directly on the Quest.** This is unofficial and uses the Euler Stream sign server like TikTok-Live-Connector. If it stops working, chat falls back to Casnt on the PC.

**You on stream**
- **Phone facecam:** your phone's camera sent over Wi-Fi.
- **PNGTuber:** a quiet picture and a talking picture that switch and bounce with your mic.
- **Room cam:** the Quest 3/3S passthrough camera (Horizon OS v74+). Meta may only allow it while Casnt is open.

**Overlays**
- Five styles: **Gold, Clean, Neon, Pixel, Glass**.
- **Drag** any item on the live preview with the controller and make it bigger or smaller. The corner buttons still work too.
- New widgets: **recent events ticker, countdown, now playing** (music on the Quest, or Spotify/media on your PC), **top gifters**, **viewer count** and **poll**.
- **Alert sounds** your viewers hear. Use the built-in Chime, Fanfare, Coins, Whoosh or Pop, or **your own MP3 for each alert type**.

**Scenes**
- Gameplay, Starting soon (with countdown), Be right back (mutes your mic) and Ending.
- Add your own scenes with your own text and background picture.

**Clips**
- **Auto-clips** on raids, big gifts and when chat goes crazy.
- A **clip gallery** where you can play, trim (no quality loss), rename and delete.
- **Vertical export:** turn any clip into a 9:16 video, Zoom or Fit.

**📱 Phone page** (https on your Wi-Fi, no app to install)
- **Remote:** start, stop, clip, record, scenes, mic and game audio, polls, and the chat feed.
- **Cam:** your phone as a facecam.
- **Talk:** speech to Twitch chat.
- **Keys:** paste stream keys for both destinations and the Twitch Client ID.
- The phone shows a certificate warning once. Tap Advanced → Continue.

**PC app**
- New **Quest Live** tab with the stream's stats, chat, scenes and controls, and a box to send Twitch chat.
- It also passes your PC's now-playing song to the Quest.

## New in 0.4.0: Go Live (no PC needed)
Press **● GO LIVE** on the Quest home screen to stream straight from the headset.
- **Platforms:** Twitch, YouTube, TikTok (if TikTok gives your account a Server URL + Stream key) and **Custom RTMP** (Kick, your own server, anything with `rtmp://` or `rtmps://`).
- **Stream key:** type it, or tap **📱 Send from my phone**. The Quest shows a web address on your Wi-Fi, and you paste the key on your phone. Keys are saved only on the headset.
- **Layout:** Landscape, or **Portrait 9:16** for TikTok and Shorts. Portrait has two styles: **Fit** (the whole game in the middle with room for chat below) and **Zoom** (cropped to fill the screen).
- **Quality:** 720p30, 720p60, 1080p30 or 1080p60, with Low/Normal/High bitrate. It drops down by itself if the Quest's encoder can't do the size.
- **Audio:** game audio and mic, mixed. Mic volume goes up to 200%, and both can be muted live.
- **Chat:** Twitch chat (no login), YouTube chat (read from youtube.com, no login), and TikTok chat/gifts/follows through Casnt's TikTok LIVE tab on your PC when it's open. Chat shows on the Casnt live screen and on the stream.
- **Chat in your headset:** Meta doesn't let apps float over games, so **Read chat** speaks chat aloud while you play. Only you hear it. There's also an optional chat ding.
- **Overlays** on the stream: chat box, pop-up alerts (follows, subs, members, bits, raids, Super Chats, TikTok gifts), a goal bar, your logo, a text badge and a LIVE timer. You pick the corner for each, in a Gold or Clean style. Changes show up live.
- **✂ Clips:** saves the last 15 s / 30 s / 1 min / 2 min as an MP4 in **Movies/Casnt Clips** on the Quest. It works from the live screen or from the **Clip** button in the Quest's notifications, so you can clip without leaving your game.
- **Live screen:** preview of what viewers see, LIVE timer, Mbps / fps / dropped frames / battery, and chat.
- **Test:** runs everything (overlays, chat, clips) without going live.
- **Reconnects** on its own if the Wi-Fi drops for a moment.

Go Live and Cast to PC can't run at the same time, because the Quest only allows one screen capture.

## Install
1. Download the build from **Releases**: `Casnt-Quest.apk` and `Casnt-Setup-x.y.z.exe`.
2. **PC:** run the installer.
3. **Quest:** turn on developer mode, then sideload the APK with SideQuest (or `adb install Casnt-Quest.apk`). It shows up under **Library → Unknown sources**.
4. Open Casnt on both devices, tap **Cast to PC** on the Quest, and type the code from the PC.

The PC and the Quest must be on the same Wi-Fi, or connected by USB. Allow Casnt through Windows Firewall when Windows asks, because it uses TCP 47820 and UDP 47821.

## Building
- PC: `cd pc && npm install && npm start` (tests: `npm test`)
- Quest: `gradle -p quest assembleRelease` (JDK 17 + Android SDK)

## Notes
- The Quest APK is signed with the key in the `CASNT_KEYSTORE_B64` / `CASNT_KEYSTORE_PASSWORD` repo secrets. Without them, CI uses a throwaway key and updates won't install over the old app.
- The TikTok LIVE button uses a generic "LIVE" badge, not TikTok's logo.

## Licence note
The TikTok LIVE connection uses [tiktok-live-connector](https://github.com/zerodytrash/TikTok-Live-Connector), which is AGPL-3.0. Its source and Casnt's own source are public in this repo. See THIRD_PARTY_NOTICES.md.
