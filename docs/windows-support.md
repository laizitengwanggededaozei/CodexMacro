# Windows native Codex Micro compatibility

Status: **historical diagnostic checklist**. The current Android-only product is documented in the [README](../README.md); compatibility depends on the connected desktop application and Bluetooth configuration.

Baseline: upstream v0.1.1 commit `18b9b2d`. Retain Layer 1 Codex actions, custom keyboard layers and existing UI. A Windows Bluetooth pairing alone is not acceptance.

## First test (original APK or diagnostic build)

Use a test chat, not a real pending approval or a production coding session.

1. On Android grant Nearby devices. Start the controller and look for the phone’s existing Bluetooth name (older builds may advertise as Codex Micro).
2. On Windows use Settings > Bluetooth & devices > Add device > Bluetooth. If previously paired with this controller, forget only that stale pairing first; do not reset other devices.
3. Open a current ChatGPT Desktop build with Micro support. Look for Settings > Codex Micro. Verify it detects the device and the Android controller reaches CONTROLS READY (called CONNECTED in older builds) on layer 1.
4. Verify two-way task status for two test chats and manual task switching. Use an explicitly reviewed harmless approval prompt to test Approve and Decline separately. Test Send only with a harmless draft, and verify one press does not submit twice.
5. Disconnect/reconnect and restart the desktop app once. Verify the status and commands recover without re-pairing. If the test fails, stop at the first failed stage and collect the metadata below.

For a debug APK and an authorized debugging connection to the Android device:

```powershell
adb logcat -v time -s CodexMicroService:I '*:S'
```

Filter the output to `BLE link:` and relevant notification failures; leave optional raw Bluetooth data logging off to avoid collecting RPC payloads. No company chat contents, device names, or addresses are needed.

| Last observed event | Next investigation |
|---|---|
| Service added / advertising started | Windows sees the LE HID peripheral |
| Connection status / bond | Windows enumerates HID, encryption and GATT discovery |
| PnP ID / report map read | Check HID report enumeration, not just Bluetooth pairing |
| MTU | 63-byte report body requires ATT MTU >=66 for a single notification; no callback alone is not proof of failure |
| Subscription vendor enabled | Host opened the vendor input report |
| First valid JSON RPC | Check handshake order and reply/notification failures |
| ChatGPT detection + Android CONNECTED | Test actual task switching, status and commands |

The original diagnostic phase investigated fixed-delay vendor notifications and subscription ordering. The later BLE audio integration introduces a callback-paced notification dispatcher; recheck specific current behavior in code and logs rather than assuming these initial hypotheses still apply. Reconnect clears incomplete prepared GATT writes so a new connection cannot inherit fragments from the previous one.

Reference: [OpenCodexMicro](https://github.com/sheacoding/OpenCodexMicro), vendor report ID 6 and VID/PID match; its Windows hardware validation does not prove Android's app-owned GATT service interoperates. [Android BluetoothGattServerCallback](https://developer.android.com/reference/android/bluetooth/BluetoothGattServerCallback) documents remote MTU changes and notification completion callbacks.

The later phone-microphone phase is documented in [audio-integration.md](audio-integration.md). Current development and acceptance are documented in [development.md](development.md).
