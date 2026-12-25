# Virtual microphone E2E

Run **Virtual microphone E2E** on a pull request targeting `main`. It also runs
on pushes to `main` and supports manual dispatch once the workflow is on the
default branch. Check **Build and verify** on the same commit for JVM tests
and the packaged Windows receiver self-test.

## What passes

* On a fresh Android 15 x86_64 emulator, Compose presses the actual Mic key
  on the controller board. The test connects that key to PhoneMic with a
  connected test transport. AudioRecord reads virtual input from a muted
  virtual source. MediaCodec encodes Opus. The test waits for multiple DATA packets
  before releasing, checks the key transitions and recording states, and
  saves the board image and the packets.
* Each trace line is a direction (`TX` from Android or `RX` for the test
  transport's reply), a space and a Base64 packet. The Android test provides
  immediate START and END acknowledgements so the device need not wait for
  another VM. The Windows job downloads this run's trace and must produce
  those same responses using the receiver's own session loop.
* The Windows probe replaces the GATT input and the output device only. It
  checks the number and size of decoded PCM frames, drain before END ACK,
  disposal, rejection of middle and final packet loss, and cleanup on a closed
  channel. Decoded duration is media time, not transport latency.

## Inspect or reproduce

Download `emulator-evidence` and `windows-replay` from the same Actions run
within seven days. Inspect the instrumentation transcripts, `mic.png`, logcat,
and `replay.txt`. The Android `receipt.txt` records the actual checkout SHA,
APK/test APK, trace and screenshot SHA-256; the Windows step refuses a different
checkout or trace digest. On PRs the receipt uses the prospective merge SHA,
not the head commit. To repeat the receiver checks on Windows with the .NET 8 SDK,
run this from the tested checkout with the extracted trace:

```powershell
dotnet run --project tests/VirtualReceiver -c Release -- capture/mic.trace
```

The Android script refuses local and self-hosted runners: use the workflow's
disposable GitHub-hosted Linux runner. Its script
sets up a fresh AVD and grants permissions to the debug app. Do not use real
recordings or upload private device logs. The opt-in virtual microphone test
is skipped on ordinary device runs.

## Device acceptance

This offline handoff does not exercise Android's real permission prompt,
pairing, radio timing, the physical microphone, VB-CABLE, or desktop speech
recognition. Verify those separately on an actual phone and Windows host.
The independent BLE smoke test needs a suitable device and is outside this
virtual suite.
