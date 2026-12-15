# VisionClaude for Android

The Android version of the phone app, for phones such as the Samsung Galaxy Z Fold 7. It talks to the same channel server on your Mac (`ClaudeVision/channel`) as the iPhone app does, so everything on the Mac side of the main [README](../../README.md) applies.

```
Glasses ──Bluetooth──▶ Android app ──home Wi-Fi / Tailscale──▶ Claude Code on your Mac
```

**Status: first version.** It covers talking, showing Claude what you see, and hearing the reply. These iPhone features aren't here yet:
- Wake word
- Home Assistant
- Filming mode

It hasn't been tested on glasses yet.

## What it does

- **Capture button on the glasses.** Press once to talk. Double-press to talk *and* send a photo of what you're looking at. On-screen **Talk** and **Look & talk** buttons do the same.
- **Camera only when needed.** The glasses camera turns on for a double press, or when you say words like "this", "look" or "read". It turns off again after 20 seconds.
- **Replies through the glasses' speakers.** It uses the ElevenLabs voice if your Mac has an ElevenLabs key, otherwise the phone's own voice. If the reply ends in a question, it listens for your answer without another button press.
- **Home and away.** Like the iPhone app, it tries the home IP first, then the Away Host (your Mac's Tailscale name). It reconnects on its own when the phone switches between Wi-Fi and mobile data.
- **Keeps running with the phone folded in your pocket.** A notification stays up while it runs; tap **Stop** in the notification to end it.
- **Token protected.** The channel token is encrypted with the Android Keystore. Nothing is sent until you tap **Save** in Settings.

## What you need

| | |
|---|---|
| **Phone** | Android 12 or later (Fold 7 is fine), with the **Meta AI** app and Google's speech services (preinstalled on Samsung phones) |
| **Glasses** | Same list as the main README. Developer Mode must be on in Meta AI. |
| **Mac** | `./start.sh` running (see "Mac only" below) |
| **To build** | [Android Studio](https://developer.android.com/studio) (free), or JDK 17+ and the Android SDK command-line tools |

## Setup

### 1. Mac only (no Xcode needed)

`setup.sh` builds the iPhone app and needs Xcode, so for Android set up just the server:

```bash
brew install oven-sh/bun/bun          # if you don't have Bun
cd ClaudeVision/channel && bun install
```

Then make the launch folder once:

```bash
mkdir -p session/.claude
cp ClaudeVision/session-template/CLAUDE.md session/
cat > session/.mcp.json <<EOF
{ "mcpServers": { "visionclaude": { "command": "$(command -v bun)", "args": ["run", "$PWD/ClaudeVision/channel/server.ts"] } } }
EOF
cat > session/.claude/settings.local.json <<'EOF'
{ "enabledMcpjsonServers": ["visionclaude"],
  "permissions": { "allow": ["mcp__visionclaude__reply", "mcp__visionclaude__edit_message"] } }
EOF
```

Run all of these from the repo's top folder. Then run `./start.sh`. The dashboard at http://localhost:18790 shows your Mac's IP and the token.

### 2. Phone

1. On the Fold, open **Settings → About phone → Software information** and tap **Build number** 7 times. This turns on Developer options.
2. Open **Settings → Developer options** and turn on **USB debugging**.
3. Plug the phone into the Mac with a data cable, and accept the "Allow USB debugging?" prompt.
4. Open `ClaudeVision/android` in Android Studio. Pick your phone at the top and press **Run** ▶.

   Or, without Android Studio, with a JDK 17+ and the Android SDK installed (point `JAVA_HOME` and `ANDROID_HOME` at them):
   ```bash
   cd ClaudeVision/android && ./gradlew installDebug
   ```

### 3. Meta AI and glasses

1. Turn on Developer Mode in Meta AI: **Settings → App Info → tap the version 5 times**, then turn it on for your glasses.
2. Power-cycle the glasses with the power switch.

From December 9, 2026, Meta requires a verified developer account for Developer Mode; see the main README.

### 4. Connect

1. Open VisionClaude. Allow **Nearby devices** (Bluetooth), the **Microphone** and **Notifications**.
2. In **Settings**, enter **Host** (your Mac's IP), **Port** `18790` and the **Channel token**, then tap **Save**.
3. Tap **Connect glasses (Meta AI)** and approve in Meta AI.
4. Tap **Allow glasses camera** and approve.
5. Tap **Start**. You should see "Mac connected (home)" and "Glasses ready".

Now double-press the capture button and ask *"What am I looking at?"*

## Notes and limits

- **Glasses microphone.** By default the app records through the glasses' Bluetooth microphones. If you aren't heard, turn off **Use the glasses' microphone** in Settings to use the phone's microphone instead.
- **Glasses button.** Meta's button support (Inputs) is experimental. If the button does nothing, use the on-screen buttons and check the status line for an Inputs message.
- **Unencrypted connection.** The connection to the Mac is plain HTTP, the same as the iPhone app. Use it on your own Wi-Fi or through Tailscale, never by opening port 18790 to the internet.
- **Messages appear as "iphone".** The server only knows the sources `iphone` and `rayban`, so messages from this app show as `iphone` (or `rayban` when they carry a glasses photo).

## How it's put together

All files are in `app/src/main/java/com/visionclaude/glasses/`:

| File | What it does |
|---|---|
| `Assistant.kt` | Listens, takes a photo, sends to Claude and speaks the reply |
| `ChannelClient.kt` | WebSocket to the Mac: auth, home/away choice, reconnects, reply audio |
| `GlassesManager.kt` | Meta SDK: registration, session, camera on demand, photo to JPEG |
| `GlassesInputs.kt` | The glasses' capture button |
| `Voice.kt` | Speech recognition, Bluetooth mic routing, reply playback, chimes |
| `AssistantService.kt` | Foreground service so it keeps running in the background |
| `Settings.kt` | Settings, with the token encrypted by the Android Keystore |
| `ui/` | The two screens |
