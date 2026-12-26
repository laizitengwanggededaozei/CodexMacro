# Windows distribution, privacy and code signing / Windows 分发、隐私与代码签名

> **Historical compatibility only.** The Android-only local X-ASR/HID release does not stream raw audio to Windows and does not require an EXE or VB-CABLE. This document preserves the previous audio path for maintenance, not current installation instructions.

[English](#english) · [简体中文](#简体中文)

## English

### Code signing policy

Codex Macro is an unofficial LGPL-3.0-only fork of [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro). Only the independently implemented [Windows receiver](../receiver/) is in scope for a future Windows signing arrangement. The [published Windows beta](https://github.com/laizitengwanggededaozei/CodexMacro/releases) is unsigned; a matching SHA-256 checks the file's integrity, not a trusted publisher's identity. Do not disable SmartScreen or other Windows protections to install it.

We are evaluating [SignPath Foundation](https://signpath.org/terms) as an option for open-source signing. We have not been approved, enrolled or issued a signing certificate. There is no signed Windows release or signing service wired into the release workflow. If approved, the project will document its signing authority, reviewer/approver roles and manual approval procedure before enabling signing. We will sign only our receiver from a reviewed, identifiable build, not upstream binaries or third-party drivers.

The receiver's PE product name, description and version describe the software; they are not a publisher identity or a trust claim. The product version follows the Android application's product-series version. For a specific beta, use its release tag, source commit and actual artifact hash.

### Privacy and external software

- The phone requests Bluetooth and microphone permissions. During phone voice use, audio is sent over paired Bluetooth; the Windows receiver decodes it in memory and routes audio to the local VB-CABLE playback endpoint. It does not save recordings or upload them to a remote service. See [receiver source](../receiver/) and [Android manifest](../app/src/main/AndroidManifest.xml).
- Microphone input selected in ChatGPT, or another recording application, is processed by that separate application under its own privacy policy. Codex Macro is not affiliated with or endorsed by OpenAI or VB-Audio.
- When the user explicitly requests the driver download, the receiver contacts VB-Audio's official HTTPS server. The original [VB-CABLE](https://vb-audio.com/Cable/) package is not bundled, modified or signed by Codex Macro. It is donationware; see [VB-Audio licensing](https://vb-audio.com/Services/licensing.htm). The receiver checks the pinned package and installer hashes and the installer's Windows Authenticode signature and opens the vendor's installer via normal Windows UAC. It does not install silently, force a reboot, or change default audio device selections.
- GitHub, VB-Audio and Windows may process network/diagnostic data independently of the receiver. Please do not include private audio, conversations or keys in public issue reports.

### Removing the receiver

1. Exit Codex Macro Audio Receiver using its tray menu, then delete the portable receiver EXE. If desired, remove the phone's Bluetooth pairing through Windows Settings.
2. VB-CABLE is a separate driver and other applications may depend on it. Leave it in place if still useful. To remove it, use the original official VB-Audio setup and its remove/uninstall option, then follow the vendor's reboot instructions. The receiver does not uninstall drivers or adjust your system audio automatically.

## 简体中文

### 代码签名政策

Codex Macro 是 [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro) 的非官方开源分支，采用 LGPL-3.0-only 许可证。未来 Windows 代码签名只考虑我们独立实现的 [Windows 接收器](../receiver/)。目前 [Windows 测试版](https://github.com/laizitengwanggededaozei/CodexMacro/releases) 未签名，SHA-256 一致只说明文件完整性，不证明发布者身份可信。请不要关闭 SmartScreen 或其他 Windows 安全保护。

我们正在评估 [SignPath Foundation](https://signpath.org/terms) 开源签名方案，目前尚未获批、注册或取得签名证书，发布流程也尚未接入签名服务。获批后会先明确签名权限、审查及审批人员、逐次人工审批方式，只签来自经审查且可追溯构建的本项目接收器，不代签上游二进制或第三方驱动。

EXE 的产品名、描述和产品版本仅用于标识软件，不代表可信发布者身份。产品版本遵循 Android 应用的产品版本号；具体测试版以发布标签、源码提交及文件哈希为准。

### 隐私和外部软件

- 手机需要蓝牙和麦克风权限。使用手机语音时，音频通过已配对的蓝牙设备传输；Windows 接收器在内存中解码并送至本机 VB-CABLE 播放端，不保存录音，也不上传语音到远程服务。参见[接收器源码](../receiver/)与 [Android 权限声明](../app/src/main/AndroidManifest.xml)。
- 如果用户在 ChatGPT 或其他录音软件中选用该输入设备，后续处理由该软件及其隐私政策决定。本项目不代表 OpenAI 或 VB-Audio。
- 仅在用户主动点击下载时，接收器才向 VB-Audio 官方 HTTPS 服务器请求驱动。原版 [VB-CABLE](https://vb-audio.com/Cable/) 不由我们打包、修改或签名，属于 donationware；参见[厂商许可](https://vb-audio.com/Services/licensing.htm)。接收器校验驱动包及安装程序的固定哈希与安装程序的 Windows Authenticode 签名，并通过 Windows 正常 UAC 打开原厂安装界面。不会静默安装、强制重启或修改默认音频设备。
- GitHub、VB-Audio、Windows 等可能独立处理其网络或诊断数据。请勿在公开 Issue 中上传私人录音、会话或密钥。

### 移除接收器

1. 通过系统托盘菜单退出接收器，删除便携 EXE 即可；如不再使用，可在 Windows 蓝牙设置中移除手机配对。
2. VB-CABLE 是单独安装的驱动，其他软件可能也在使用。无需时可通过 VB-Audio 原厂安装程序的卸载选项移除，按厂商提示重启；接收器不会自动卸载驱动或修改系统音频。
