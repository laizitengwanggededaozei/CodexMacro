<div align="center">
  <img src="docs/assets/codex-macro-mark.svg" width="88" alt="Codex Macro"/>
  <h1>Codex Macro</h1>
  <p><b>Your phone. Your Codex controls.</b></p>
  <p>Tap to switch agents · Hold to talk · Keep building.</p>
  <p>English · <a href="README.zh-CN.md">简体中文</a></p>
  <p><a href="https://github.com/laizitengwanggededaozei/CodexMacro/releases/tag/v0.3.0-beta.1"><b>↓ Download Windows Beta</b></a> &nbsp;·&nbsp; <a href="https://github.com/Patchself/CodexMacro">Original project</a></p>
</div>

## A little controller for a big workflow

Turn an Android phone into a companion for the **Codex Micro** integration in ChatGPT Desktop. No extra keypad needed.

- **Six agent keys:** switch between sessions and see their status at a glance.
- **Quick actions:** approve, decline, fork, and send from the familiar controller layout.
- **Push to talk:** use your phone's built-in microphone over the same Bluetooth connection (Windows beta).
- **One pairing:** no separate Wi-Fi connection, IP address, or audio pairing code.

## Try it

1. Download the [Android APK and Windows receiver](https://github.com/laizitengwanggededaozei/CodexMacro/releases/tag/v0.3.0-beta.1).
2. Open Codex Macro on Android, grant Bluetooth permission, and pair it in Windows Bluetooth settings.
3. Start the receiver. If VB-CABLE is missing, follow its link to the [official driver](https://vb-audio.com/Cable/).
4. In ChatGPT's microphone settings, choose **CABLE Output**. Hold the mic key on your phone, speak when it shows recording, and release.

Uses Android 10+ for phone audio (Opus encoder and BLE peripheral support required), a Windows PC with Bluetooth LE, and ChatGPT Desktop with Codex Micro support. VB-CABLE and the receiver are still required for phone audio. The APK is a debug-signed public test build; future upgrades may require reinstalling.

## Beta, with room to grow

Native agent keys and continuous BLE notifications have been tested on a Redmi K70 Ultra with Windows. Android and Windows builds and automated tests passed. **Real phone-microphone transcription on this build still needs device testing.** Compatibility varies with the phone and Bluetooth adapter.

Found a rough edge? An [issue](https://github.com/laizitengwanggededaozei/CodexMacro/issues/new) with your Android version, phone model, Windows version and what happened is plenty. Please don't include private recordings, API keys or conversation contents.

For source and build instructions, see the [0.3.0 beta source](https://github.com/laizitengwanggededaozei/CodexMacro/tree/277cb521cdb66f7898d717709f53590262208b93) and its [audio integration notes](https://github.com/laizitengwanggededaozei/CodexMacro/blob/277cb521cdb66f7898d717709f53590262208b93/docs/audio-integration.md). For the original macOS controller and complete control guide, see [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro).

Developer build, verification and release workflow: [Development and delivery](docs/development.md).

## Credits

Built on [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro) and the reference protocol [imliubo/codex-micro-4-core2](https://github.com/imliubo/codex-micro-4-core2). Thank you to the original authors.

Unofficial and experimental. Not affiliated with or endorsed by OpenAI, Work Louder, Google, or Apple. Desktop updates may affect compatibility. [LGPL-3.0-only](LICENSE).
