# Development and delivery

Keep user-visible behavior, source and build receipts separate. The Android-only product uses local X-ASR and ordinary Bluetooth keyboard HID to append stable prefixes while held and finish the utterance on release. Windows HexNumpad is enabled once for the current user; standard keyboard LED reports confirm Num Lock instead of assuming it. The old raw-audio receiver is retained only for compatibility development and historical releases. Published tags and assets remain immutable.

## Source and task scope

- Use `main` for new work after the source integration PR lands. The historical `ble-throughput-probe` branch is what powered `v0.3.0-beta.1`; it is not a separate ongoing product. The earlier `audio-integration` LAN prototype (draft PR #1) is not part of the BLE release.
- Start a small branch from the current main. Read the code relevant to the requested behavior; define the smallest verifiable outcome. A PR should say what changed, what should remain unchanged, and what was actually tested (with run and/or device evidence). No unrelated feature expansion.
- Preserve Layer 1's original native Codex actions. Custom keyboard layers use standard BLE HID and need separate verification. Never silently reinterpret approve, decline, or send, or submit a prompt automatically.

## Build and verify

Android (JDK 17 and Android SDK 37; use the committed Gradle wrapper):

```sh
./gradlew -Pandroid.builder.sdkDownload=true :app:testDebugUnitTest :app:assembleDebug
```

Legacy Windows receiver verification (internal compatibility only; Windows 10/11 x64, .NET SDK 8):

```powershell
dotnet publish receiver/CodexMacro.Receiver.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true -p:DebugType=None -o publish
$result = Start-Process -FilePath (Resolve-Path publish/CodexMacro.Receiver.exe).Path -ArgumentList '--self-test' -Wait -PassThru
if ($result.ExitCode -ne 0) { throw "Receiver self-test failed: $($result.ExitCode)" }
```

The Build and verify GitHub Actions workflow runs both jobs for main PRs and main pushes. Debug APKs are only test artifacts; never promote them to releases. It exposes the Android unit-test XML, binary SHA-256 hashes, and the tested APK and internal compatibility EXE. The EXE is not a current public release asset. Inspect the run associated with the actual PR/commit instead of relying on a green run from another ref. A PR run tests the prospective merge; the main push run is the release source.

## Controller interaction and adaptive viewport

The original four-column board remains the same across all six layers. The native dial offers a rim rotation and a center-origin horizontal swipe (both send the existing detent reports); a completed center tap sends one press/release, and a deliberate long hold sends down until release or cancellation. A drag never starts by pressing the center. The joystick uses a relative touch-down origin and size-aware radial travel, with the existing angle/distance convention and neutral on release/cancel. The cap stays within its visual socket. Standard system haptics accompany real detents/presses rather than continuous vibration.

The board fits measured available width and height after system insets, not a model-specific resolution. Decorative padding/gaps reduce on a narrow/short board before keys shrink. Where four 48dp targets physically cannot fit, all four positions remain present at reduced size; expand or rotate the window for full-size targets. The original custom-layer bindings, landscape board, and independent keyboard Tab remain. See [Android window size classes](https://developer.android.com/develop/adaptive-apps/guides/use-window-size-classes) and [haptics guidance](https://developer.android.com/develop/ui/views/haptics/haptics-principles). Emulator pointer/viewport tests establish geometry and event dispatch, not physical haptic sensation or live host acceptance.

## Real-device acceptance

CI checks framing/decoding, unit behavior and packaging, **not** physical Bluetooth, Windows input endpoints, or native ChatGPT behavior. Record the exact commit and tested APK SHA-256, model, Android and Windows versions, and pass/fail/not-tested per relevant row. Use a harmless test chat.

| User path | Pass condition |
|---|---|
| Pair and start | Desktop detects Micro, and all six agent slots can switch between test sessions and show host status |
| Native actions | Previously supported commands still act once on the intended test chat (approve/decline/send only with explicit test content) |
| Keyboard Tab | A manual tap sends Tab press and release in a harmless input; accept a visible gray composer prediction without submitting the draft |
| Local X-ASR/HID | With no EXE or virtual audio endpoint, warm the model and enable Windows HexNumpad. In a disposable focused editor with a sentinel, hold to recognize mixed Chinese/Latin/punctuation, compare the visible stable prefix and final text exactly, sentinel intact, no auto Send. Verify a normal sustained utterance, final release-to-last-character time, bounded queue, no dropped or duplicate characters, interruptions without retry/rollback or Enter. Test initial known Num Lock on and off, ensure real LED proof before typing and same-host original restoration afterward; reject unknown lock state rather than guessing. Capture is bounded to 120 seconds, each newly offered suffix to 512 characters and the pending HID queue to 6,145 reports (not a cumulative utterance cap), final delivery to four minutes. A broken transfer may have already typed its prefix. Actual Bluetooth/host and application acceptance are separate from CI. |
| Idle/disconnect | No capture when idle; releasing or breaking the link stops capture; reconnect and repeat |
| Explicit clear | In a disposable focused input, one deliberate Clear tap emits Ctrl+A, neutral, Backspace, neutral. Check no Enter or automatic send. This targets the current foreground focus, not a scoped Codex draft API; do not test on real work. |
| Fresh install/upgrade | The persistently signed Android APK installs/updates; pairing, Unicode CCCD and permissions are clear. Check descriptor-cache behavior separately and re-pair manually if needed. Use the actual published signer and a higher versionCode. Confirm update-in-place retains settings and pairing; CI uses disposable keys and a marker, not the real user's data |

Pairing and Tab check (original controller board):

- Pair from the computer's Bluetooth settings. A BLE connection alone is displayed as **BLUETOOTH LINKED**; the active Codex layer needs its vendor handshake for **CONTROLS READY**, or a custom layer needs keyboard subscription for **KEYBOARD READY**. Local voice readiness additionally requires the verified downloaded model and actual Unicode HID subscription, not receiver readiness. A notification completion does not confirm the host text; the app cannot acknowledge foreground identity or draft revision.
- Use the ordinary Tab button next to the original Layer 1 controller board when the keyboard link is ready. A custom layer can also bind Tab without modifiers via the existing editor. First focus a harmless desktop input that reacts visibly to Tab, tap and release once and confirm only Tab behavior. Then focus the Codex composer in a test chat; when a gray prediction is actually present, tap Tab to accept it. Verify the draft is still editable and not sent. If no prediction is present or the composer is not focused, Tab may instead move focus. The controller has no reliable composer/prediction state, and never sends Enter or an approval as part of this action. Return to Layer 1 and recheck native keys and microphone.

Beta.1 evidence: [released source](https://github.com/laizitengwanggededaozei/CodexMacro/tree/277cb521cdb66f7898d717709f53590262208b93) and [CI run 51548743138](https://github.com/laizitengwanggededaozei/CodexMacro/actions/runs/51548743138). Native switch/status and BLE transport tests on one Android/Windows combination were observed earlier. Successful Bluetooth probe packets are not a successful real microphone transcription. Do not claim the final BLE mic/first-install path has been verified until the actual entry point is tested.

### Focused Windows Tab smoke check

The following development entry checks the existing controller's Tab gesture end to end to a **local, harmless focused Windows test window**, not a real Codex conversation. It never installs APKs, changes pairing/debug/audio settings, reads chat text, or sends a prompt. Build and verify runs the offline sequence/target self-test and the missing-artifact BLOCKED check on every run; that CI never touches a physical device. No new dependencies beyond Python 3.9+ with its standard Tk support and Android platform-tools on the Windows development PC.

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
3. Obtain a successful **main push** Build and verify run for the intended commit. Trigger **Prepare beta release draft** on that same main ref, entering the new beta tag and run ID. It checks the exact SHA and requires the maintainer-signed release APK (not the debug artifact), verifies its actual identity/version against the latest published beta, checks the actual signed APK hash and byte-identical embedded notices, adds LICENSE, notices and APK SHA256SUMS, and creates an unpublished prerelease draft. A failed run or missing artifact stops the draft preparation.
4. Confirm the draft still points to that SHA, hashes match the actual device-tested APK, notes state known gaps, and the human maintainer explicitly approves publication. Publish the draft once. Never overwrite an existing published version or move its tag. Verify release assets afterward.
5. Record acceptance and open issues for discovered regressions. Do not put private conversations, recordings or personal credentials in this public repository.

The old one-shot publishing workflows remain retired. The current Android-only draft workflow retains source, signed APK, prior actual signer/version, immutable tag and notice checks. No Windows asset is published. Existing beta assets and tags remain unchanged.

### Historical Windows receiver / VB-CABLE (not a local-ASR prerequisite)

The Windows receiver offers an end-user initiated download from [VB-Audio](https://vb-audio.com/Cable/) when the virtual microphone is missing. VB-CABLE is donationware; support the author if useful and pay the appropriate license for professional use. See the [vendor's licensing information](https://vb-audio.com/Services/licensing.htm). The official Pack46 archive (November 2026) is not bundled or modified. The receiver pins the actual archive SHA-256 and x64 setup SHA-256, requires a valid Windows Authenticode signature from the reviewed publisher, and opens the vendor's original setup with normal UAC. No silent installation, forced reboot or default audio device changes. For an updated package, verify its official source, content, publisher and hash before changing the pin; never accept a new file automatically. The current receiver release target is x64 Windows; use the official website for other architectures. The packaged self-test exercises hash and extraction checks without downloading or running any installer.

To verify the real external dependency without installing it, run the packaged x64 Windows receiver with `--verify-driver-package` (wait for its exit code and capture stdout). This uses the same download/hash/extraction/Windows signature path as the install button, cleans up its temporary files, and never launches the installer. Run deliberately when changing the dependency or investigating installation, not for every ordinary CI build.

### Persistent Android release signing (one-time maintainer setup)

Beta.1 and beta.2 were independently debug-signed at versionCode 4. Different certificates prevent Android replacing one installation with the other even though the applicationId is identical. A matching old private key is the only ordinary way to preserve that old installation across a new signer. If the old key cannot be recovered, a one-time reinstall is necessary; existing app data may be lost. Do not promise migration, fabricate a certificate, use a disposable CI key for a release, or uninstall a user's app automatically.

1. Recover the previous signing keystore if the maintainer actually owns it, or generate a **new long-lived** dedicated release keystore on a trusted computer using Android Studio or `keytool`. Keep an encrypted offline backup and the passwords separately. Never commit the keystore or paste private material into chat.
2. In GitHub repository **Settings → Secrets and variables → Actions**, add the repository secrets `ANDROID_RELEASE_KEYSTORE_B64` (the exact keystore file, base64-encoded), `ANDROID_RELEASE_STORE_PASSWORD`, `ANDROID_RELEASE_KEY_PASSWORD`, and `ANDROID_RELEASE_KEY_ALIAS`. Enter the values through the secure GitHub settings form, not a commit or log. For the public repository variable `ANDROID_RELEASE_CERT_SHA256`, use the 64-digit lowercase SHA-256 certificate fingerprint from that keystore (without colons). The public fingerprint is not a secret. For example, on a trusted shell `keytool -list -v -keystore release.p12 -alias YOUR_ALIAS` prompts for the password and displays the SHA256 certificate fingerprint.
3. The main push CI signs the actual release APK with those credentials, verifies the real APK applicationId, versionCode and certificate fingerprint, and produces `CodexMacro-android-release`. No configured fingerprint means ordinary CI can still run but no release artifact exists; incomplete or wrong signing configuration fails closed. The public beta workflow cannot publish a debug/test-key artifact. After configuring the key, a new main push is required for an eligible build.
4. Only the first migration from the two already-published legacy debug beta tags may be explicitly approved with `allow_legacy_android_reinstall`. The draft records that reinstall/data loss may be necessary. Every subsequent beta must match the previous published APK certificate and increase versionCode. A source version or matching tag is not a proof of update compatibility.
5. Legacy Windows CI records `Get-AuthenticodeSignature` status, publisher certificate thumbprint and exact file hash. The new Android-only beta does not accept or package an EXE. Any future separate receiver release must re-establish explicit signing policy and matching artifact receipts. There is no trusted stable Windows release workflow until the maintainer has a legitimately obtained Windows code-signing service/certificate and signs before the packaged EXE test and receipt. Never disable SmartScreen or treat a checksum or a self-signed certificate as publisher trust.

Ordinary CI uses isolated temporary keys to check wrong signer and non-increasing version rejection, actual release-candidate signing, and Android package-manager replacement with a disposable debug data marker. The real published certificate and a real device upgrade remain separate acceptance gates even though beta.3 established the persistent signer; verify the actual new package and device upgrade separately.

The beta release policy deliberately rejects repositories with a published stable release history until a separate compatibility-baseline policy is reviewed. CI tests the actual policy script with negative and positive cases; the emulator runs for signing/version/upgrade changes, manually dispatched checks and release-eligible main builds, not unrelated documentation-only changes. Static package/signing checks run on every build. The release build is compiled without signing secrets; only the subsequent signing step uses them.

### Optional focus-composer acceptance

Windows-first **Focus composer before Tab (Alt+L)** is enabled by default for Codex Desktop with the "focus main chat input" shortcut configured as Alt+L. Disable it in Settings to retain plain Tab, including keyboard-only links. Custom layers always retain their assigned bindings. The native-layer key becomes Accept and requires both native Codex and keyboard readiness. With Codex foreground and a visible prediction, tap once. The service dispatches Alt+L down, neutral, Tab down, neutral through the existing GATT notification queue. After successful Alt+L release it waits 200 ms before attempting one Tab. This is a bounded timing candidate for the observed first-tap-focus/second-tap-accept behavior, not a host-focus acknowledgement. The sequence expires within 1 s and cancels on intervening controller actions, link/layer changes, or activity pause. It never sends Enter, native Send, a second Tab, or runs on session changes. Completion confirms transport, not foreground identity or prediction acceptance. Without visible prediction the keys follow host behavior. Turn the option off on other hosts or bindings (macOS not verified). The ordered sequence, failure/cancel paths, and UI opt-in are tested; actual Codex focus and prediction timing require a physical desktop/phone test.

### BLE coexistence and host admission

A GATT connection callback is not a Codex host identity. Keep advertising for unclaimed connections; do not disconnect other Bluetooth devices. Admit a prior bonded peer only when its stored HID CCCD contains keyboard or vendor notification proof, or a current peer only after encrypted HID subscription or a supported Codex RPC on the encrypted HID output report during authorized pairing. A battery subscription, name, or audio-only subscription is not host proof. Native control still requires its actual supported RPC and vendor subscription; plain custom keyboard readiness remains independent. Per-peer frame and ATT prepared-write buffers survive promotion, not disconnection. The retained legacy receiver may retry audio subscription in its own loop; it is not used by the current local path.

Advertising is one pending/active callback generation; Stop invalidates pending callbacks and delayed retries as well as confirmed advertising. A current error 3 without verified active state gets one bounded, callback-specific cleanup/retry; a repeated or other real error remains visible. A late successful callback only stops its own old attempt. No global Bluetooth reset or unrelated device disconnect is requested.

Unit tests exercise the production state transitions, both peer arrival orders and partial RPC/prepared-write promotion. Emulator/build evidence does not reproduce a Redmi Buds connection or prove coexistence on a physical Bluetooth chipset. Validate physical Redmi K70 Ultra + REDMI Buds 5 + Windows together when available.

### Controller status and tactile refinement

The original four native rows and six agent slots remain; the independent right-side auxiliary Tab face uses the same safe focus-before-Tab path and a 48dp touch target. All six layers reserve the same chassis shelf. The deliberate independent Clear action targets Windows current focus (Ctrl+A then Backspace); it must not be claimed as a scoped composer-only deletion. Local recording cancellation before final HID text delivery does not send that local utterance. Once host input has been transferred, the app cannot retract it safely.

Status must distinguish observed BLE/native handshake, actual Unicode HID subscription and model/capture readiness. A real error-3 retry has its own transient typed state; a final issue and next available action are visible in the existing header without another tap. The link indicator is independent of capture, and transport completion never claims that Windows accepted the text. Human-readable actionable errors follow [Atlassian error-message guidance](https://atlassian.design/foundations/content/designing-messages/error-messages). Keyboard/control readiness remains unchanged.

Platform haptic requests follow system settings; the app has one optional tactile-feedback switch. Normal key and dial press cues are separate from sparse rotary detent/joystick entry cues (35/90 ms rate limits), without dropping any native encoder reports or quantizing analog input. All local feedback is quiet from microphone hold through connection/capture/drain, including other controls. Real actuator strength and audible interference with a microphone remain physical-device acceptance, not emulator proof. See [Android haptic principles](https://developer.android.com/develop/ui/views/haptics/haptics-principles) and [Apple feedback guidance](https://developer.apple.com/design/human-interface-guidelines/feedback).
