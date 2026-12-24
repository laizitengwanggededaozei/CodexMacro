# Android phone microphone + Windows audio receiver (v2)
 
- Keep the original BLE Codex Micro connection, state feedback, and control keys.
- Install VB-CABLE from its vendor and select its CABLE Output recording device in Windows.
- Run the Windows receiver. Select the LAN address reachable by the phone and copy the private pairing code to the phone using a trusted local transfer or manually. Do not post it online. Allow the receiver on the trusted private network only. Stop PhoneInput to avoid competing for the audio device.
- Open CodexMacro Settings → Microphone source → Pair audio receiver; paste the code. Grant microphone and local-network permissions if prompted. Choose Phone microphone. The host's ACT10 key must be configured as native push-to-talk, not another command or voice chat.
- Hold the microphone key until the phone shows recording, speak, and release. The phone stops collecting audio, waits for the receiver to drain audio then sends the original BLE release. The resulting draft is never automatically sent. Tap Codex only when ready.
- Computer microphone mode preserves the existing control-only behavior. If the connection fails, release and retry; if the IP changed, refresh the receiver and pair again. No cloud service or audio file is used. Pairing uses TLS, exact SHA-256 server certificate pin and a random token (stored on the two devices). 
- Minimize the receiver to the tray. No auto-start is installed and no system audio default is changed. 
- This is an independent implementation, not a copy of PhoneInput. NAudio is used as the Windows audio playback library. VB-CABLE is installed separately and not redistributed here.
 
## Validation
Android unit tests and Android/Windows CI packaging must pass. Real phone/PC: compare the existing first-version BLE actions; verify a test chat receives speech from the phone while PC mic is unavailable; repeat long and short phrases, release/re-touch, receiver exit, invalid pairing, network drop and app backgrounding; ensure recording stops and draft is not submitted. Test actual device and audio routing before considering a public release.
