# Freefall Android (experimental port)

An Android client for the Freefall 0.6.0 desktop brain. This is a native Kotlin/Android project, not a repackaged Windows installer or Linux AppImage.

## What it does in this first port

- Connects to a running Freefall brain over the v1 WebSocket protocol at `/v1/session`.
- Sends typed task requests and receives task/status messages.
- Requests Android's system MediaProjection permission before any screen frames are sent.
- Captures the phone display, resizes frames to a maximum width of 1600 px, JPEG-compresses them, and sends the v1 binary frame packet followed by `media.frame.meta`.
- Uses an explicitly enabled Android AccessibilityService for visible UI element discovery and a limited set of phone actions.
- Supports `dry-run` by default, `guide` (never acts), and `drive` only after a separate explicit consent checkbox. Each action confirmation is still handled separately.
- Excludes password-type accessibility nodes and masks detected password rectangles in the outgoing screenshot when Android exposes those fields to accessibility.

## Important limitations

This is an experimental first Android client, not a complete port of the Windows/Linux and macOS experiences.

- The Python Freefall brain is **not** bundled in the APK. Run the brain on a Windows or Linux computer and connect the phone to it over a trusted network.
- The v0.6.0 protocol's `platform` enum has only `macos`, `windows`, and `linux`. For compatibility, this client reports `linux` (Ctrl-style shortcut convention) while identifying itself as `freefall-android/0.1.0`. This is a documented compatibility shim, not a claim that Android is an upstream platform.
- Android Drive currently supports basic screen-coordinate click/double-click, drag, scroll, focused text entry, a limited set of keys, and accessibility element click/focus/type. `type` currently replaces the accessible text field value rather than simulating character-by-character typing. Unsupported commands fail closed.
- Guide annotations, voice input/output, Live, Private/app-only capture, memory, routines, drawing overlays, target-app management, clipboard image copy, keyboard shortcuts/modifier chords, screen-rotation reconfiguration, and the complete desktop input surface are not implemented yet.
- Android accessibility implementations vary. Password nodes are filtered and detectable password rectangles are masked. A frame is withheld whenever an accessibility root cannot be inspected or the secure-field walk reaches its safety cap. Even so, apps may hide secure content from Android accessibility altogether; masking is a safeguard, not a guarantee. Avoid sharing a screen containing information you do not want sent to your configured Freefall brain/provider.
- The app requests Accessibility separately from screen capture. Do not enable Drive unless you intend to let Freefall perform actions on your phone. Android's persistent foreground notification includes a Stop action.

## Requirements

- Android 8.0 (API 26) or newer.
- A computer running the matching Freefall desktop brain (source supplied with this port was Freefall 0.6.0).
- Android Studio or a Java 17 + Gradle 8.11.1 + Android SDK 36 toolchain to build locally.

## Start the desktop brain for a phone on the same trusted LAN

Freefall binds to loopback by default. To allow a remote client, Freefall 0.6.0 requires an explicit remote opt-in and a bearer token of at least 32 printable ASCII characters.

### Linux

```bash
# A GUI-launched brain uses a private owner token that this Android preview does not implement.
unset FREEFALL_OWNER_TOKEN
export FREEFALL_MCP_TOKEN="$(openssl rand -hex 32)"
freefall serve --host 0.0.0.0 --port 8765 --allow-remote
```

### Windows PowerShell

```powershell
Remove-Item Env:FREEFALL_OWNER_TOKEN -ErrorAction SilentlyContinue
$env:FREEFALL_MCP_TOKEN = ([guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N'))
freefall serve --host 0.0.0.0 --port 8765 --allow-remote
```

Allow TCP port `8765` through the computer firewall only on the trusted private network. The exact provider and decider configuration remain those of your desktop Freefall setup.

**Important for the desktop-app setup:** the Windows/Linux GUI launcher can start an owner-only brain by setting `FREEFALL_OWNER_TOKEN`. This Android preview implements the remote bearer-token check (`FREEFALL_MCP_TOKEN`) but not the separate owner-token HMAC handshake. Start a separate `freefall serve` process as above with `FREEFALL_OWNER_TOKEN` unset; do not try to connect this build to a GUI-owned brain process.

**Drive mode:** Freefall 0.6.0 refuses a non-owner client asking for Drive unless `drive_allowed = true` is enabled in the desktop brain's Freefall configuration. Leave Drive off unless you intentionally configure this. The Android app also requires its own Drive checkbox and asks again before a task's Drive grant.

In the Android app, enter `ws://COMPUTER_LAN_IP:8765/v1/session`, paste the same token, choose a mode, and connect. The app names the planner/provider and safety decider returned by the brain before letting you continue to screen sharing.

### Network security warning

The desktop server's built-in remote WebSocket listener uses `ws://` and does not provide TLS itself. A bearer token sent over `ws://` is not encrypted in transit. Use this only on a trusted LAN, or put a TLS-terminating reverse proxy in front of Freefall and connect using `wss://`. Do not expose port 8765 directly to the public internet.

## Build

```bash
./gradlew :app:assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

A GitHub Actions workflow at `.github/workflows/android.yml` builds the debug APK on each push and pull request and uploads it as an artifact. This repository snapshot was authored without an Android SDK installed in the authoring environment, so a local APK build has not been verified here. The CI workflow is the first full Android toolchain build check.

## Protocol and attribution

The protocol schema was copied from the supplied Freefall 0.6.0 source archive into `protocol/`. The upstream SBOM was omitted from this Android-only repository snapshot. The original MIT license is included as `LICENSE`. This Android client is an independent, incomplete platform port; it is not an official upstream Android release.
