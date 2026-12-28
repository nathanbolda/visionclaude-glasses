# Windows setup

VisionClaude has two separate parts:

- The **iOS app** is Swift and depends on Apple's iOS SDK and Meta's Wearables Device Access Toolkit (MWDAT). It must be compiled on macOS with Xcode. WSL2 and Linux VMs cannot compile or sign this iOS app.
- The **Claude Code channel backend** is Bun/TypeScript and can run in WSL2 or a Linux VM. It talks to the iPhone over a private network and does not need an Anthropic API key when used with your signed-in Claude Code session.

The repository's `setup.sh` is the interactive Mac installer; it exits on non-macOS and runs Xcode, Keychain, and `devicectl` commands. Do not run it in WSL. CI is separate: [the unsigned iOS workflow](.github/workflows/ios-unsigned-build.yml) runs on `macos-26`, generates the project, resolves the pinned Meta SDK package, builds the ARM64 device target, and publishes an unsigned IPA. The workflow does not need Apple credentials or signing secrets.

## What CI's IPA does and does not mean

The workflow proves that Xcode can compile the app for the `iphoneos` SDK and that the executable contains ARM64 code. It packages the resulting `.app` in IPA layout for transport. It does **not** sign the app, embed a provisioning profile, install it, or test an iPhone, glasses, Bluetooth audio, camera streaming, background operation, wake words, Claude Code, or Tailscale. A ZIP-format `.ipa` is not evidence of a device-installable app.

The workflow turns code signing off intentionally. A normal Apple ID signature needs an Apple-issued provisioning profile for the chosen App ID and device. CI has no such profile, certificate, or private key. If you configure repository variables `IOS_DEVELOPMENT_TEAM` (the 10-character Team ID) and `IOS_BUNDLE_IDENTIFIER` (an App ID you control), the build substitutes those non-secret values into the app; they do not sign it. Without them, the default identifier is `com.example.visionclaude` and the Meta SDK Team ID is blank. Never put a private key, certificate, certificate password, Apple password, or provisioning profile in a variable or commit it. This workflow does not consume signing secrets.

## Windows and a private backend

### Option A: WSL2 (same-home-network use)

1. Install WSL2 with an Ubuntu distribution from an elevated PowerShell window:

   ```powershell
   wsl --install -d Ubuntu
   ```

   Reboot if Windows requests it, launch Ubuntu, and create its Linux user.
2. In Ubuntu, install the backend prerequisites and clone the repository **inside the Linux filesystem** (for example under `~/src`, not `/mnt/c`):

   ```bash
   sudo apt update
   sudo apt install -y curl git tmux
   curl -fsSL https://bun.sh/install | bash
   ```

   Restart the shell so Bun is on `PATH`, then:

   ```bash
   mkdir -p ~/src
   cd ~/src
   git clone https://github.com/nathanbolda/visionclaude-glasses.git
   cd visionclaude-glasses/ClaudeVision/channel
   bun install --frozen-lockfile
   ```

3. Install Claude Code in the Ubuntu environment using Anthropic's current Linux instructions at [claude.com/claude-code](https://claude.com/claude-code), sign in there, and run `claude --version`. Your Claude Code authentication stays in that Linux user profile; do not copy it into the repository or GitHub.
4. Create the private session folder from the templates and fix the example paths for your Linux username and checkout:

   ```bash
   mkdir -p ~/visionclaude-session/.claude
   cp ~/src/visionclaude-glasses/ClaudeVision/session-template/CLAUDE.md ~/visionclaude-session/CLAUDE.md
   cp ~/src/visionclaude-glasses/ClaudeVision/always-on/mcp.json.example ~/visionclaude-session/.mcp.json
   cp ~/src/visionclaude-glasses/ClaudeVision/always-on/settings.local.json.example ~/visionclaude-session/.claude/settings.local.json
   chmod 600 ~/visionclaude-session/.mcp.json ~/visionclaude-session/.claude/settings.local.json
   ```

   Edit `.mcp.json` to use the real Linux paths and a private interface address for `VISIONCLAUDE_HOST`. The included settings default to `dontAsk` and deny shell, write, and agent tools; review the allow-list and keep the restrictions that match your threat model. Edit `ClaudeVision/always-on/run.sh` only if you want a different session directory; its default is `~/visionclaude-session`. Start it with `bash ~/src/visionclaude-glasses/ClaudeVision/always-on/run.sh`; inspect the private tmux session with `tmux -L visionclaude attach -t visionclaude`. The server must be reachable from the phone on TCP port `18790`.
5. With WSL's default NAT networking, a phone on Wi-Fi generally cannot connect directly to the changing WSL IP. On supported Windows 11 versions, configure WSL mirrored networking in `%UserProfile%\.wslconfig`:

   ```ini
   [wsl2]
   networkingMode=mirrored
   ```

   Apply it with `wsl --shutdown`, restart Ubuntu, and test connectivity from the phone's network. If mirrored networking is unavailable or unreliable, use Option B rather than exposing a port broadly. Windows Firewall should allow TCP `18790` only on the **Private** profile and only from the home LAN; do not create a Public-profile rule or router port-forward.
6. In the iOS app, configure **Host** to the Windows host's private LAN address and port `18790`, then enter the channel token displayed by the backend dashboard. Keep the phone and Windows PC on the same trusted home network.

WSL2 is not itself an iOS build environment, and `devicectl`/Xcode device installation are unavailable inside it. Keep the CI IPA or a Mac-generated build artifact separate from the backend deployment.

### Option B: Linux VM (recommended for away-from-home access)

1. Create an Ubuntu or other supported Linux VM on a hypervisor you control. Use a **bridged/private LAN** interface with a DHCP reservation, or install Tailscale inside the VM and use its private tailnet address. Avoid public cloud exposure.
2. Install Git, `tmux`, Bun and Claude Code in the VM, clone this repository, and run `bun install --frozen-lockfile` from `ClaudeVision/channel`.
3. Configure the channel server to bind only to the VM's private LAN or Tailscale interface (`VISIONCLAUDE_HOST`); do not bind it to a public interface. Start/configure the channel using the files under `ClaudeVision/always-on/`. Store tokens and any Home Assistant credentials in private files with restrictive permissions (for example `chmod 600`), never in Git.
4. Restrict the VM firewall to allow TCP `18790` only from the phone's home subnet or your tailnet. Do not use router port forwarding, a public reverse proxy, or Tailscale Funnel. In the iOS app, set **Host** to the VM's private address and **Away Host** to its Tailscale MagicDNS name if you need both home and away access.
5. The app's existing `*.ts.net` ATS exception accommodates its current plain-HTTP client only for Tailscale MagicDNS names. Keep that traffic on Tailscale; never use that exception as a reason to expose port `18790` to the public internet.

## Install on an iPhone from Windows

The iOS device still needs to be paired with a Windows computer for driver/device discovery, but the build artifact must be signed for that specific Apple team and App ID before iOS can install it.

1. For AltStore Classic, install the current iTunes package it requires (its Windows guide currently points to the Microsoft Store version), install AltServer, and run its setup as administrator. Connect the iPhone with a data-capable cable, unlock it, accept **Trust This Computer**, and enable **Settings → Privacy & Security → Developer Mode** on the phone. Restart if prompted. Apple Devices and iTunes support can vary by sideload tool; follow that tool's current Windows instructions.
2. Download the unsigned IPA from the successful GitHub Actions run's Artifacts section. Check that it is the expected run/repository before using it. It contains the app binary, not signing credentials.
3. For a free Apple Account, try a current Windows sideload tool such as [AltStore Classic](https://altstore.io/) / [AltServer](https://faq.altstore.io/altstore-classic/how-to-install-altstore-windows.md) or [Sideloadly](https://sideloadly.io/). Follow the tool's current Windows pairing and Apple authentication steps. With AltStore installed, import the IPA from **My Apps → +**; with Sideloadly, load the IPA into its app window and follow its signing/install prompts. A computer must be available over USB or the configured Wi-Fi sync path to refresh free signatures. Do not provide your Apple credentials to GitHub Actions or place them in repository files.
4. If the signing tool accepts the IPA, use the same Team ID and bundle identifier used to build it. iOS may require **Settings → General → VPN & Device Management** to trust the developer profile. Launch the app and check logs before attempting to connect glasses.
5. If signing reports an unsupported entitlement, cannot form a matching profile, or the app installs but Meta registration fails, stop rather than stripping entitlements or claiming success. See the capability limitations below.

Windows sideload tools may re-sign an IPA, but they cannot grant an entitlement Apple has not issued in the embedded provisioning profile. Renaming the bundle identifier, editing an entitlements plist, or signing with a free account does not bypass Apple's capability authorization. A third-party signer may also not correct the Meta `MWDAT.TeamID` value that was baked into the app at build time; configure the CI Team ID to match the Apple Account used by the signing tool before treating a build as a valid test.

### Free Apple Account: limits and app compatibility

Apple's Personal Team provisioning limits are independent of whether signing is performed by Xcode, AltStore, or Sideloadly. Apple's current account documentation states that a free Personal Team is limited to 10 App IDs and 3 devices, with App IDs/device registrations and provisioning profiles expiring after 7 days; the profile limit is 3 installed apps per device. AltStore Classic also documents the 7-day expiry and 3-app limit. Sideloadly documents 7-day free signatures and offers automatic refresh while its helper computer/device connection is available. Free signing therefore means periodic refresh/reinstall, not permanent distribution.

This app's default Bluetooth Classic glasses-camera path does **not** request the two Wi-Fi capabilities described below. A free Personal Team may be able to sign a personalized build for that Bluetooth path, but this repository has not verified the unsigned CI IPA with AltStore or Sideloadly on a physical iPhone. Free signing is not a promise that Meta SDK registration, background behavior, or every device-specific profile will work.

The optional high-resolution glasses Wi-Fi streaming path uses `ClaudeVision-WiFi.entitlements`, which requests:

- `com.apple.developer.networking.HotspotConfiguration`
- `com.apple.developer.networking.wifi-info`

Apple controls which capabilities are available to a team and provisioning profile. A free Personal Team cannot use these restricted capabilities. Sideloadly/AltStore can re-sign only with entitlements allowed by the profile; they cannot make Wi-Fi streaming authorized by removing profile checks or copying entitlement keys into the IPA. Keep `VC_WIFI_STREAMING=NO`/the standard Bluetooth entitlements for a free account. Do not select the Wi-Fi entitlements with free signing.

For the lowest-cost Apple-supported route that can request the paid-team capabilities, enroll in the **Apple Developer Program** (currently US$99/year; local prices may differ). Use a paid team and a provisioning profile that explicitly includes the required capabilities. Membership alone is not proof those particular entitlements are enabled for the App ID; confirm them in Certificates, Identifiers & Profiles before enabling Wi-Fi streaming. If Apple does not grant a requested capability, use Bluetooth streaming or seek Apple's approval rather than attempting to forge it.

## What remains untested

The CI job verifies Xcode project generation, Swift package resolution, compilation for ARM64, and IPA container integrity. This implementation has **not** been hardware-tested on Windows, WSL2, a Linux VM, a physical iPhone, or Meta glasses. It does not validate pairing, profile trust, 7-day refresh, camera or audio access, Bluetooth streaming, wake-word behavior, background operation, Claude Code, Home Assistant, or Tailscale. The project README's prior Gen 2 hardware-testing statement is not a result from this CI workflow.

## References

- [Apple Developer account overview and Personal Team limits](https://developer.apple.com/help/account/basics/about-your-developer-account/)
- [Apple Developer Program](https://developer.apple.com/programs/)
- [AltStore Classic for Windows](https://faq.altstore.io/altstore-classic/how-to-install-altstore-windows.md)
- [AltStore Classic app expiry and limits](https://faq.altstore.io/altstore-classic/your-altstore.md)
- [Sideloadly](https://sideloadly.io/) and [Sideloadly FAQ](https://sideloadly.io/faq)
- [GitHub macOS 26 runner image](https://github.com/actions/runner-images/blob/main/images/macos/macos-26-Readme.md)
