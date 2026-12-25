<div align="center">
  <img src="docs/assets/codex-macro-mark.svg" width="88" alt="Codex Macro"/>
  <h1>Codex Macro</h1>
  <p><b>Your phone. Your Codex controls.</b></p>
  <p>Tap to switch agents · Tap to talk · Keep building.</p>
  <p>English · <a href="README.zh-CN.md">简体中文</a></p>
  <p><a href="https://github.com/laizitengwanggededaozei/CodexMacro/releases/tag/v0.3.0-beta.3"><b>↓ Download Windows Beta</b></a> &nbsp;·&nbsp; <a href="https://github.com/Patchself/CodexMacro">Original project</a></p>
</div>

## A little controller for a big workflow

Turn an Android phone into a companion for the **Codex Micro** integration in ChatGPT Desktop. No extra keypad needed.

- **Six agent keys:** switch between sessions and see their status at a glance.
- **Quick actions:** approve, decline, fork, and send from the familiar controller layout.
- **Accept prediction (next version):** with Codex Desktop foreground and a visible prediction, the default Accept key sends Alt+L then Tab. It does not send a message. Disable “Focus composer before Tab (Alt+L)” in Settings for plain Tab if your host uses another binding; macOS is not verified.
- **Clear draft (next version, Windows):** one tap targets only the focused main ChatGPT/Codex text editor through the updated paired receiver. Requires the existing receiver and VB-CABLE. Unrecognized, embedded or changed targets are refused; rich/attachment layouts are not verified. No message is sent.
- **Tap to talk:** use your phone's built-in microphone over the same Bluetooth connection (Windows beta).
- **One pairing:** no separate Wi-Fi connection, IP address, or audio pairing code.

## Try it

1. Download the [Android APK and Windows receiver](https://github.com/laizitengwanggededaozei/CodexMacro/releases/tag/v0.3.0-beta.3).
2. Open Codex Macro on Android, grant Bluetooth permission, and pair it in Windows Bluetooth settings.
3. Start the receiver. If VB-CABLE is missing, click **Download and install VB-CABLE** and follow the original installer. Existing drivers are reused. The [official site](https://vb-audio.com/Cable/) remains a manual fallback.
4. In Windows and ChatGPT's microphone settings, choose **CABLE Output**. Tap the mic key on your phone to start; tap again to finish. Speak after the recording indication if a Bluetooth headset is still connecting.

Uses Android 10+ for phone audio (Opus encoder and BLE peripheral support required), a Windows PC with Bluetooth LE, and ChatGPT Desktop with Codex Micro support. VB-CABLE and the receiver are still required for phone audio. The Android APK now uses a persistent release signing identity. Upgrading from beta.1 or beta.2 requires a one-time uninstall and reinstall; local settings may be lost. Future updates should use the same signing identity and increasing version codes. The Windows EXE remains unsigned while trusted signing is under review.

## Beta, with room to grow

Native agent keys and continuous BLE notifications have been tested on a Redmi K70 Ultra with Windows. Android and Windows builds and automated tests passed. The official driver download, integrity and Windows signature checks passed; **the initial installer UI/UAC and real phone-microphone transcription still need device testing.** Compatibility varies with the phone and Bluetooth adapter.

Found a rough edge? An [issue](https://github.com/laizitengwanggededaozei/CodexMacro/issues/new) with your Android version, phone model, Windows version and what happened is plenty. Please don't include private recordings, API keys or conversation contents.

For source and build instructions, see the [0.3.0 beta source](https://github.com/laizitengwanggededaozei/CodexMacro/tree/v0.3.0-beta.3) and its [audio integration notes](https://github.com/laizitengwanggededaozei/CodexMacro/blob/v0.3.0-beta.3/docs/audio-integration.md). For the original macOS controller and complete control guide, see [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro).

Developer build, verification and release workflow: [Development and delivery](docs/development.md) · [Windows distribution](docs/windows-distribution.md).

## Credits

Built on [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro) and the reference protocol [imliubo/codex-micro-4-core2](https://github.com/imliubo/codex-micro-4-core2). Thank you to the original authors.

Unofficial and experimental. Not affiliated with or endorsed by OpenAI, Work Louder, Google, or Apple. Desktop updates may affect compatibility. [LGPL-3.0-only](LICENSE).
