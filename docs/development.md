# Development and delivery

Keep user-visible behavior, source and build receipts separate. This fork extends the original Codex Macro controller with Windows support and experimental phone microphone streaming. The released beta remains fixed at its original tag and artifacts.

## Source and task scope

- Use `main` for new work after the source integration PR lands. The historical `ble-throughput-probe` branch is what powered `v0.3.0-beta.1`; it is not a separate ongoing product. The earlier `audio-integration` LAN prototype (draft PR #1) is not part of the BLE release.
- Start a small branch from the current main. Read the code relevant to the requested behavior; define the smallest verifiable outcome. A PR should say what changed, what should remain unchanged, and what was actually tested (with run and/or device evidence). No unrelated feature expansion.
- Preserve Layer 1's original native Codex actions. Custom keyboard layers use standard BLE HID and need separate verification. Never silently reinterpret approve, decline, or send, or submit a prompt automatically.

## Build and verify

Android (JDK 17 and Android SDK 37; use the committed Gradle wrapper):

```sh
./gradlew -Pandroid.builder.sdkDownload=true :app:testDebugUnitTest :app:assembleDebug
```

Windows (Windows 10/11 x64, .NET SDK 8):

```powershell
dotnet publish receiver/CodexMacro.Receiver.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true -p:DebugType=None -o publish
$result = Start-Process -FilePath (Resolve-Path publish/CodexMacro.Receiver.exe).Path -ArgumentList '--self-test' -Wait -PassThru
if ($result.ExitCode -ne 0) { throw "Receiver self-test failed: $($result.ExitCode)" }
```

The Build and verify GitHub Actions workflow runs both jobs for main PRs and main pushes. It exposes the Android unit-test XML, binary SHA-256 hashes, and the tested APK and self-contained EXE. Inspect the run associated with the actual PR/commit instead of relying on a green run from another ref. A PR run tests the prospective merge; the main push run is the release source.

## Real-device acceptance

CI checks framing/decoding, unit behavior and packaging, **not** physical Bluetooth, Windows input endpoints, or native ChatGPT behavior. Record the exact commit or both artifact SHA-256 hashes, model, Android and Windows versions, and pass/fail/not-tested per relevant row. Use a harmless test chat.

| User path | Pass condition |
|---|---|
| Pair and start | Desktop detects Micro, and all six agent slots can switch between test sessions and show host status |
| Native actions | Previously supported commands still act once on the intended test chat (approve/decline/send only with explicit test content) |
| Phone voice | With receiver ready, VB-CABLE selected and Desktop Mic configured for hold-to-talk dictation, say a short phrase ending in a distinct word; release, confirm the last word is present and the text is not submitted automatically |
| Idle/disconnect | No capture when idle; releasing or breaking the link stops capture; reconnect and repeat |
| Missing VB-CABLE | On x64 Windows with neither CABLE endpoint installed, click Download and install; confirm the actual progress, Windows UAC, vendor setup, and reboot as instructed. Existing endpoints must skip download. Cancel and retry; disconnect the internet to verify a retryable failure and official website fallback. Confirm Windows and Codex input is selected manually as CABLE Output. Native control remains usable without phone audio. |
| Fresh install/upgrade | Both packages start; pairing and microphone permissions are clear. Confirm whether APK signature matches existing install; do not promise update-in-place with debug APKs |

Beta.1 evidence: [released source](https://github.com/laizitengwanggededaozei/CodexMacro/tree/277cb521cdb66f7898d717709f53590262208b93) and [CI run 51548743138](https://github.com/laizitengwanggededaozei/CodexMacro/actions/runs/51548743138). Native switch/status and BLE transport tests on one Android/Windows combination were observed earlier. Successful Bluetooth probe packets are not a successful real microphone transcription. Do not claim the final BLE mic/first-install path has been verified until the actual entry point is tested.

### Focused Windows Tab smoke check

The following development entry checks the existing controller's Tab gesture end to end to a **local, harmless focused Windows test window**, not a real Codex conversation. It never installs APKs, changes pairing/debug/audio settings, reads chat text, or sends a prompt. Existing CI remains the build/unit-test path above. No new dependencies beyond Python 3.9+ with its standard Tk support and Android platform-tools on the Windows development PC.

Prepare once (human, only if needed):
- Use a test phone with the intended build already installed, Bluetooth paired, an already authorized ADB connection, and the controller started. Keep the phone on the enabled **Tab** button. If the build has no dedicated Tab, configure one unmodified Tab binding in a test custom layer; restore your setting afterward.
- From the exact CI receipt for the installed APK, copy the artifact source SHA and confirm the APK SHA-256. The receiver is not required for keyboard delivery; optionally supply its path for the receipt if relevant. Do not uninstall an existing app or enable USB debugging simply to unblock the check.
- Keep the Windows test window focused during the one controlled tap. Don't use your physical keyboard or phone meanwhile.

From the repository root in PowerShell:

```powershell
python tools/verify-device.py self-test
python tools/verify-device.py doctor --commit <40-character-source-SHA> --apk <path-to-tested.apk>
python tools/verify-device.py tab --commit <40-character-source-SHA> --apk <path-to-tested.apk> --evidence "$env:TEMP\codexmacro-tab-check.json"
```

Replace the placeholders with actual values. Use a fresh evidence filename for every run. Doctor is read-only and refuses missing/unauthorized/multiple devices and an installed APK whose hash does not match. Click **Run one safe Tab tap** in the local window: the script reads the Android UI hierarchy, finds exactly one enabled Tab on the CodexMacro screen, makes one ADB touch and observes Windows key-down/up events in the focused window. In the custom-layer controller, the exact accessibility label Tab comes from the binding's keyboard usage (KeyboardKey.Tab = 0x2B) and modifier flags, not the customizable icon; modified Tab and editor labels are not exact matches. A single down/up with no Enter or other key is PASS; missing, repeated, modified or unexpected events fail. Lost focus, unavailable tools/device or unknown/ambiguous UI is BLOCKED, not success. It checks the native foreground window before dispatch and polls focus while the tap command is in flight; a focus change invalidates the run. A touch already dispatched cannot be undone, so keep both screens stable and do not use other controls during the check. It closes its own window, captures only key categories (no typed text), and stores the report locally; no chat is opened or switched. Do not bypass a blocked precondition with guessed screen coordinates.

The JSON records UTC, operator-declared artifact source SHA, supplied/installed APK digest, optional receiver digest, OS/model versions, event sequence and result. Compare the artifact digest with CI before using the receipt as release evidence. This demonstrates Windows keyboard delivery under controlled input, not authenticated proof of BLE or device origin (these are focused Tk events, not Windows Raw Input), the actual host's prediction behavior, or any other Codex command. Afterward, manually confirm native prediction adoption does not submit in a harmless test chat, and retain that separate observation with the same build evidence. Do not report Codex acceptance from a local Tab test. A Linux runner or synthetic self-test alone cannot validate actual Windows keyboard delivery.

## Beta release (separate decision)

1. Merge reviewed work after the applicable automated tests pass. Specify unverified physical behavior. Do not treat a merge as a release.
2. Write English and optional separate Chinese release notes under `docs/release-notes/<tag>.md`; check package version/versionCode, limitations, licenses/notices and dependency changes. Stable Android signing requires separately secured maintainer-owned signing material; do not commit keys or credentials.
3. Obtain a successful **main push** Build and verify run for the intended commit. Trigger **Prepare beta release draft** on that same main ref, entering the new beta tag and run ID. It checks the exact SHA, downloads the existing APK/EXE rather than rebuilding, adds notices and SHA256SUMS, and creates an unpublished prerelease draft. A failed run or missing artifact stops the draft preparation.
4. Confirm the draft still points to that SHA, hashes match the actual device-tested binaries, notes state known gaps, and the human maintainer explicitly approves publication. Publish the draft once. Never overwrite an existing published version or move its tag. Verify release assets afterward.
5. Record acceptance and open issues for discovered regressions. Do not put private conversations, recordings or personal credentials in this public repository.

The historical APK-only tag-trigger workflow and fixed one-shot beta publishing workflow are intentionally retired on the integrated main: neither validates the new two-platform artifact pair. Existing beta assets and source tag are unaffected.

### VB-CABLE prerequisite

The Windows receiver offers an end-user initiated download from [VB-Audio](https://vb-audio.com/Cable/) when the virtual microphone is missing. VB-CABLE is donationware; support the author if useful and pay the appropriate license for professional use. See the [vendor's licensing information](https://vb-audio.com/Services/licensing.htm). The official Pack46 archive (November 2026) is not bundled or modified. The receiver pins the actual archive SHA-256 and x64 setup SHA-256, requires a valid Windows Authenticode signature from the reviewed publisher, and opens the vendor's original setup with normal UAC. No silent installation, forced reboot or default audio device changes. For an updated package, verify its official source, content, publisher and hash before changing the pin; never accept a new file automatically. The current receiver release target is x64 Windows; use the official website for other architectures. The packaged self-test exercises hash and extraction checks without downloading or running any installer.

To verify the real external dependency without installing it, run the packaged x64 Windows receiver with `--verify-driver-package` (wait for its exit code and capture stdout). This uses the same download/hash/extraction/Windows signature path as the install button, cleans up its temporary files, and never launches the installer. Run deliberately when changing the dependency or investigating installation, not for every ordinary CI build.
