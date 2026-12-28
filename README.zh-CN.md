<div align="center">
  <img src="docs/assets/codex-macro-mark.svg" width="88" alt="Codex Macro"/>
  <h1>Codex Macro</h1>
  <p><b>让手机成为你的 Codex 小键盘。</b></p>
  <p>切换会话 · 本地语音 · 继续创造。</p>
  <p><a href="README.md">English</a> · 简体中文</p>
  <p><a href="https://github.com/laizitengwanggededaozei/CodexMacro/releases/download/v0.3.0-beta.6/CodexMacro-0.3.0-beta.6-Android.apk"><b>↓ 下载 Android APK</b></a> &nbsp;·&nbsp; <a href="https://github.com/laizitengwanggededaozei/CodexMacro/releases/tag/v0.3.0-beta.6">v0.3.0-beta.6 · 公开预览版</a></p>
</div>

把 Android 手机变成 ChatGPT 桌面版 Codex Micro 的无线控制器。语音在手机端离线识别，文字通过蓝牙输入 Windows；无需安装电脑端 EXE、虚拟声卡或额外远程服务。

> [!IMPORTANT]
> **v0.3.0-beta.6：vivo / iQOO 暂不适用。** 目前不推荐安装。受影响设备的 Windows BLE HID 连接约 30 秒反复断开：非本应用的 GATT 属性读取超时，键盘无法完成初始化。已向 vivo 反馈，暂无已验证的解决方案。[已知问题及进展](https://github.com/laizitengwanggededaozei/CodexMacro/issues/17)。
>
> **鸿蒙原生暂不支持。**

## 核心功能

- **控制 Codex**：六个智能体／会话键、状态指示、四列键阵、旋钮、摇杆、自定义层，以及确认、拒绝和分叉操作。
- **本地语音**：按住麦克风键说话；X-ASR 支持中英混合识别。手机显示实际识别的文字，稳定文字同时输入 Windows 当前焦点。
- **停止或直接发送**：松手完成草稿；也可在录音期间主动按 Codex 键，结束听写并在文字传输完成后请求发送。普通松手不会自动发送消息。
- **快捷编辑**：独立预测采纳／Tab 和清空键。清空向当前焦点发送 Ctrl+A、Backspace。

## 安装与使用

1. 下载 [Android APK](https://github.com/laizitengwanggededaozei/CodexMacro/releases/download/v0.3.0-beta.6/CodexMacro-0.3.0-beta.6-Android.apk)（Android 9 及以上），按需授予蓝牙与麦克风权限。
2. 启动 Codex Macro，在 Windows 蓝牙设置中按手机原有蓝牙名称配对。打开支持 Codex Micro 的 ChatGPT 桌面版，查看控制与键盘就绪状态。
3. 首次使用语音时，按提示同意下载约 134 MB 的 X-ASR 模型，建议预留约 400 MB 空间；模型不是 APK 的一部分。下载完成后即可离线识别。
4. Windows 需为当前登录用户一次启用内置 Unicode HexNumpad。在命令提示符或 PowerShell 执行：
   ```cmd
   reg add "HKCU\Control Panel\Input Method" -v EnableHexNumpad -t REG_SZ -d 1
   ```
   重启 Windows 使设置生效。参考 [QMK Unicode 配置指南](https://docs.qmk.fm/features/unicode)。
5. 聚焦目标编辑框，按住麦克风键说话，松手完成草稿；核对后再发送。

## 使用说明

- 传输结束前保持目标编辑框的焦点。清空和语音文字输入作用于 Windows 当前焦点，不是受保护的 Codex 专属输入框；手机无法确认电脑实际输入内容或焦点。
- 语音在手机端识别，只追加稳定文字，不传输录音，也不回改已输入前缀。中断时部分文字可能保留，请核对后再操作；失败后不会自动发送或重试。
- 应用通过标准键盘 LED 状态识别 Num Lock，必要时请求恢复；无法确认时请按提示操作。语音支持非控制 BMP 字符，每次采音最多 120 秒。
- Windows HexNumpad 的兼容性因应用与键盘配置而异。原生按键需桌面版支持 Codex Micro；若更新后无法配对，可在 Windows 中忘记本手机并重新配对。本版输出文字而非 Windows 麦克风音频。
- beta.3 起使用兼容的长期签名，可覆盖安装；beta.1／beta.2 需一次性卸载重装，可能丢失本地设置。

本项目为非官方公开预览版，不代表稳定版或通用设备兼容承诺。

[反馈问题](https://github.com/laizitengwanggededaozei/CodexMacro/issues/new/choose) · [更新说明](docs/release-notes/v0.3.0-beta.6.md) · [开发文档](docs/development.md) · [第三方许可](THIRD_PARTY_NOTICES.md)

请选择问题反馈或功能建议。同类 vivo / iQOO 现象请在 [#17](https://github.com/laizitengwanggededaozei/CodexMacro/issues/17) 补充。勿提交私人设备标识、对话、录音、本地路径或凭据。

## 致谢与许可

基于 [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro) 和 [imliubo/codex-micro-4-core2](https://github.com/imliubo/codex-micro-4-core2)，语音识别使用 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 与 [X-ASR](https://github.com/Gilgamesh-J/X-ASR)。感谢原作者。

本项目非官方，与 OpenAI、Work Louder、Google 或 Apple 无隶属或背书关系。[LGPL-3.0-only](LICENSE)。

**Maintainer's personal statement (not a license restriction):**

<img src="docs/assets/maintainer-statement.svg" width="640" alt="Anthropic, fuck you!" />
