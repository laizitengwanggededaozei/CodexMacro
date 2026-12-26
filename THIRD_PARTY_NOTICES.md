# Third-Party Notices

The Codex Micro BLE identity, HID report descriptor, report framing, and compatibility behavior in this project are based on:

`imliubo/codex-micro-4-core2`

Copyright (c) 2026 imliubo

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

Codex, Codex Micro, ChatGPT, Work Louder, Android, and macOS are trademarks of their respective owners. Compatibility identifiers are used solely for interoperability and do not imply endorsement.

### Local X-ASR backend

The [full third-party license and attribution texts](app/src/main/assets/licenses/THIRD-PARTY-NOTICES.txt) are packaged in the Android APK and copied unchanged alongside release files. Source-pinned upstream and conservative dependency notices do not certify a complete stripped-binary component inventory.

- [sherpa-onnx v2.0.3](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.3), Apache-2.0,
  with ONNX Runtime under MIT. Pinned static-ORT Android AAR; the build verifies the actual packaged native inventory and hashes.
- [X-ASR](https://github.com/Gilgamesh-J/X-ASR), Apache-2.0, upstream
  [480 ms bilingual int8 punctuation export](https://k2-fsa.github.io/sherpa/onnx/x-asr/index.html).
  The local backend downloads only this public model after the user requests it and checks the published SHA-256.
  Model weights are not bundled in the APK and recordings are not downloaded or uploaded.
- Apache Commons Compress, Apache-2.0, for extraction of the verified model archive.
