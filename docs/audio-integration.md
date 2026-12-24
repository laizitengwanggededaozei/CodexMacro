# Phone microphone over the existing Bluetooth connection

Android 10+ with an Opus encoder, Windows 10/11 with a compatible BLE adapter and VB-CABLE. Pair the Android controller in Windows Bluetooth settings as usual. Start the single Windows receiver; it discovers the already paired, connected controller automatically (no LAN, IP or extra pairing code). Choose **CABLE Output** as Codex's microphone and configure the Desktop Micro action for hold-to-talk dictation (not a toggle or hands-free voice mode). Hold the mic button, speak when the recording status appears, release to finish native dictation. No automatic submission.

Audio stays on the encrypted, bonded BLE connection. The receiver waits until the mic key is held; it forwards decoded PCM to CABLE Input and does not save recordings. The existing vendor HID/key messages have priority. Opus at 16 kbps, up to four 20ms frames per notification, with a bounded queue and explicit start/end acknowledgements. The receiver drains queued PCM before the native microphone key is released. Link failure cancels the session, does not submit text, and reports an error.

The PC receiver currently requires VB-CABLE because ordinary Android applications cannot expose a verified system-standard Bluetooth microphone on the tested Redmi. The app can still choose the computer's own microphone in Settings.

Acceptance: real microphone speech recognition in Codex; release includes the last word; repeated native key presses and agent switches work; no audio capture when idle; disconnect/reconnect recovers. The codec/framing CI is not a substitute for physical-device acceptance. See [development.md](development.md) for exact-build evidence and release checks.
