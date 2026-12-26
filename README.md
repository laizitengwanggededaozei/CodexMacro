<div align="center">
  <img src="docs/assets/codex-macro-mark.svg" width="88" alt="Codex Macro"/>
  <h1>Codex Macro</h1>
  <p><b>Your phone. Your Codex controls.</b></p>
  <p>Switch agents · Speak locally · Keep building.</p>
  <p>English · <a href="README.zh-CN.md">简体中文</a></p>
  <p><a href="https://github.com/laizitengwanggededaozei/CodexMacro/releases"><b>↓ Android beta downloads</b></a> &nbsp;·&nbsp; <a href="https://github.com/Patchself/CodexMacro">Original project</a></p>
</div>

## A little controller for a big workflow

Turn an Android phone into a wireless companion for the **Codex Micro** integration in ChatGPT Desktop.

- **Six agent keys:** switch sessions and see their status at a glance.
- **Quick actions:** approve, decline, fork and explicitly send, with the familiar four-column controller, dial, joystick and custom layers.
- **Accept prediction:** use the independent Tab key, optionally focusing the Codex composer with Alt+L first. No automatic submission.
- **Clear focused input:** explicitly sends Ctrl+A and Backspace to the current Windows focus. Check the focus before tapping; it is not restricted to Codex.
- **Local voice input:** X-ASR recognizes Chinese and English on the phone. When the utterance ends, the final recognized text is typed over Bluetooth HID into the current focused input, without sending the message.
- **One Bluetooth pairing:** no PC receiver, virtual sound card, additional Codex Macro account or remote service for local voice input.

## Try it

1. Download the Android APK from the [beta releases](https://github.com/laizitengwanggededaozei/CodexMacro/releases); install it on your phone.
2. Grant Bluetooth and microphone permissions. Start Codex Macro, then pair in Windows Bluetooth settings. Open ChatGPT Desktop with Codex Micro support. Check the controller and keyboard/voice readiness indicators.
3. On first use, download the approximately 134 MB X-ASR model when prompted and after agreeing to the download; allow around 400 MB of free storage. The model is not bundled in the APK; after installation, recognition runs on the phone without internet access.
4. Focus an editable input on Windows. Record with the microphone control; finish the utterance to type its final text. Check the result before using the separate Send action.

## What to know

- Only final text is transferred, not live incremental corrections or audio. Unicode HID accepts up to 512 non-control BMP characters per utterance. An utterance containing unsupported characters (including many emoji) or exceeding the limit is rejected as a whole, not truncated. Reports have a bounded 90-second delivery window. A disconnect can leave a typed prefix; no automatic resend, deletion or Enter occurs. Transport completion does not confirm the visible text. Keep the intended input focused.
- The no-receiver path was tested on Redmi K70 Ultra and Windows during development. Other phones, Bluetooth adapters, Windows configurations and macOS are not verified. Native Codex Micro compatibility depends on the desktop app, and Windows may cache HID descriptors: if the controller or Unicode keyboard is not recognized after an update, forget and re-pair it manually.
- The original application is persistently signed. Beta.3 and later compatible signed versions can update in place; beta.1 and beta.2 require a one-time uninstall/reinstall and can lose local settings. The separate experiment app, if installed, is not the production package.
- This Android-only path does not expose a Windows microphone endpoint. Prior receiver and VB-CABLE builds remain historical compatibility releases, not installation requirements for the new local mode.

Found a rough edge? [Open an issue](https://github.com/laizitengwanggededaozei/CodexMacro/issues/new) with the phone model, Android/Windows versions, release version and a short description. Please do not include private recordings, conversation content or credentials.

[Development and delivery](docs/development.md) · [Legacy audio integration](docs/audio-integration.md) · [Third-party notices](THIRD_PARTY_NOTICES.md)

## Credits

Built on [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro) and [imliubo/codex-micro-4-core2](https://github.com/imliubo/codex-micro-4-core2), using [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) and [X-ASR](https://github.com/Gilgamesh-J/X-ASR). Thank you to the original authors.

Unofficial and experimental. Not affiliated with or endorsed by OpenAI, Work Louder, Google or Apple. Desktop updates may affect compatibility. [LGPL-3.0-only](LICENSE).
