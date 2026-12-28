<div align="center">
  <img src="docs/assets/codex-macro-mark.svg" width="88" alt="Codex Macro"/>
  <h1>Codex Macro</h1>
  <p><b>Your phone. Your Codex controls.</b></p>
  <p>Switch agents · Speak locally · Keep building.</p>
  <p>English · <a href="README.zh-CN.md">简体中文</a></p>
  <p><a href="https://github.com/laizitengwanggededaozei/CodexMacro/releases/download/v0.3.0-beta.6/CodexMacro-0.3.0-beta.6-Android.apk"><b>↓ Download Android APK</b></a> &nbsp;·&nbsp; <a href="https://github.com/laizitengwanggededaozei/CodexMacro/releases/tag/v0.3.0-beta.6">v0.3.0-beta.6 · Public prerelease</a></p>
</div>

Turn your Android phone into a wireless controller for the Codex Micro integration in ChatGPT Desktop. Dictate locally on the phone and type into Windows over Bluetooth, without installing a companion EXE, virtual audio cable or extra remote service.

> [!IMPORTANT]
> **v0.3.0-beta.6: vivo / iQOO compatibility is unresolved.** Installation is not recommended on these devices for now. On affected devices, Windows BLE HID repeatedly disconnects after about 30 seconds: a non-app GATT attribute read times out before keyboard setup completes. Reported to vivo; no verified workaround yet. [Known issue and updates](https://github.com/laizitengwanggededaozei/CodexMacro/issues/17).
>
> **Native HarmonyOS is not currently supported.**

## What it does

- **Control Codex:** six agent/session keys, status indicators, four-column keyboard, dial, joystick, custom layers, approve, decline and fork.
- **Speak:** hold the microphone key. X-ASR recognizes Chinese and English offline after the initial model download. See the actual recognized text on the phone while stable text is typed into the focused Windows input.
- **Stop or send:** release the microphone to complete the draft, or deliberately press Codex while recording to finish dictation and request Send after text delivery. Normal release never sends a message automatically.
- **Edit quickly:** dedicated prediction/Tab and Clear keys. Clear sends Ctrl+A and Backspace to the current focus.

## Get started

1. Install the [Android APK](https://github.com/laizitengwanggededaozei/CodexMacro/releases/download/v0.3.0-beta.6/CodexMacro-0.3.0-beta.6-Android.apk) (Android 9 or later). Grant Bluetooth and microphone permissions when requested.
2. Start Codex Macro. Pair its original phone Bluetooth name in Windows Bluetooth settings; open ChatGPT Desktop with Codex Micro support. Check the app's control and keyboard readiness.
3. For local dictation, download the approximately 134 MB X-ASR model when prompted. Allow about 400 MB of free storage; the model is not bundled in the APK. Recognition then runs offline.
4. Enable Windows' built-in Unicode HexNumpad for the current signed-in user. In Command Prompt or PowerShell, run:
   ```cmd
   reg add "HKCU\Control Panel\Input Method" -v EnableHexNumpad -t REG_SZ -d 1
   ```
   Restart Windows to apply the setting. See [QMK's Unicode setup guide](https://docs.qmk.fm/features/unicode).
5. Focus the intended editable input. Hold the microphone to speak, release to finish the draft, then verify the text before sending.

## Usage notes

- Keep the intended input focused until delivery completes. Clear and keyboard text act on the current Windows focus, not a protected Codex-only text field. Keyboard delivery cannot confirm the actual contents or focus of the desktop application.
- The controller appends stable text, not audio. It does not rewrite a previously typed prefix. If a transfer is interrupted, some text may remain; check the draft and do not blindly retry. There is no automatic send or retry after a failed transfer.
- The app reads Num Lock through the standard keyboard LED state. It requests restoration when necessary; if the state cannot be confirmed, follow the app's instructions. Supported voice input uses non-control BMP text; each capture is limited to 120 seconds.
- Windows HexNumpad support varies by application and keyboard configuration. Native controls require desktop Codex Micro support, and other host configurations may behave differently. If pairing fails after an update, forget this phone in Windows Bluetooth settings and pair again. Voice output is text, not a Windows microphone endpoint.
- Compatible persistently signed releases from beta.3 can update in place. Upgrading from beta.1 or beta.2 requires a one-time uninstall and reinstall, which may remove local settings.

This is an unofficial public prerelease, not a stable compatibility guarantee.

[Report an issue](https://github.com/laizitengwanggededaozei/CodexMacro/issues/new/choose) · [Release notes](docs/release-notes/v0.3.0-beta.6.md) · [Developer documentation](docs/development.md) · [License and notices](THIRD_PARTY_NOTICES.md)

Use the bug or feature request form. For the same vivo / iQOO symptoms, comment on [#17](https://github.com/laizitengwanggededaozei/CodexMacro/issues/17). Never share private identifiers, conversations, recordings, local paths or credentials.

## Credits and license

Based on [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro) and [imliubo/codex-micro-4-core2](https://github.com/imliubo/codex-micro-4-core2). Local recognition uses [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) and [X-ASR](https://github.com/Gilgamesh-J/X-ASR). Thanks to the original authors.

Unofficial; not affiliated with or endorsed by OpenAI, Work Louder, Google or Apple. [LGPL-3.0-only](LICENSE).

**Maintainer's personal statement (not a license restriction):**

<img src="docs/assets/maintainer-statement.svg" width="640" alt="Anthropic, fuck you!" />
