<div align="center">
  <img src="docs/assets/codex-macro-mark.svg" width="88" alt="Codex Macro"/>
  <h1>Codex Macro</h1>
  <p><b>让手机成为你的 Codex 小键盘。</b></p>
  <p>切换会话 · 本地语音 · 继续创造。</p>
  <p><a href="README.md">English</a> · 简体中文</p>
  <p><a href="https://github.com/laizitengwanggededaozei/CodexMacro/releases"><b>↓ 下载 Android 测试版</b></a> &nbsp;·&nbsp; <a href="https://github.com/Patchself/CodexMacro">原始项目</a></p>
</div>

## 小小的控制器，大大的工作流

将 Android 手机变成 ChatGPT 桌面版 **Codex Micro** 的无线控制器。

- **六个智能体键**：一键切换会话，一眼看到状态。
- **快捷操作**：确认、拒绝、分叉、独立发送，保留熟悉的四列键阵、旋钮、摇杆和自定义层。
- **采纳预测**：独立 Tab 键，可选择先用 Alt+L 聚焦 Codex 输入框，不自动发送消息。
- **清空当前焦点**：主动点击后向 Windows 当前焦点发送 Ctrl+A、Backspace。点击前确认焦点；并非仅作用于 Codex。
- **本地语音输入**：手机端 X-ASR 识别中英文；按住说话时手机显示识别预览，并通过 Windows HexNumpad 蓝牙键盘将稳定识别前缀逐步输入电脑当前焦点；松手完成识别，仍需独立发送，不自动提交。
- **一次开启 Windows 内置输入并配对**：本地语音模式无需 PC 接收器、虚拟声卡、额外 Codex Macro 账号或远程服务。

## 试试看

1. 从[测试版下载页](https://github.com/laizitengwanggededaozei/CodexMacro/releases)下载 Android APK，并安装到手机。
2. 授予蓝牙与麦克风权限，启动 Codex Macro，在 Windows 蓝牙设置中配对。打开支持 Codex Micro 的 ChatGPT 桌面版，查看控制、键盘与语音就绪状态。
3. 首次使用语音时，确认同意后按提示下载约 134 MB 的 X-ASR 模型，建议预留约 400 MB 空间。APK 不包含模型；下载后在手机端离线识别。
4. Windows 需一次启用内置 Unicode HexNumpad：为当前登录用户执行 `reg add "HKCU\Control Panel\Input Method" -v EnableHexNumpad -t REG_SZ -d 1`。若未生效则重启 Windows（QMK 建议重启）；应用通过标准 HID 键盘 LED 读取 Num Lock 状态；初始关闭时先请求并确认开启，再输入文字，完成后请求恢复并确认。状态无法确认时按手机提示操作，不猜测数字键锁状态。参考 [QMK 官方配置](https://docs.qmk.fm/features/unicode)。先聚焦目标编辑框，再按住语音键说话，松手完成识别；完成前保持焦点，核对文字后再按独立发送键。

## 使用边界

- 开发期受控验证：在一组 Redmi 与 Windows 实机上，以实时节奏注入约20秒的公开语音 PCM 样本（非实际声学麦克风、非 Codex 提交测试）。Num Lock 初始关闭，电脑收到的108个识别字符全部一致，松手前已显示106字，最后一字在松手后274毫秒出现；确认恢复原关闭状态。初始开启时，同样108字完全一致，末字在松手后253毫秒出现、应用234毫秒恢复就绪，过程中应用未切换数字键锁。这是该测试条件下的证据，不是对所有录音、设备的延迟承诺。

- 说话期间仅追加稳定识别前缀，不传音频、不回改既有文字、不自动发送。支持非控制 BMP 字符；单次采音最多 120 秒，每次新提交的后缀最多512字符、待发 HID 队列最多6145份报告，并非整段累计字数上限。遇到不支持的字符、超限或传输中断时停止本次输入，不静默截断或自动重试；已输入的前缀可能保留，不自动撤回或发送 Enter。最终传输等待最多4分钟，手机传输完成不代表电脑实际显示正确；请保持目标编辑框焦点。
- 原生键盘传输和 Windows HexNumpad 输入需分别进行物理设备验收。其他手机、蓝牙适配器、Windows 配置和 macOS 尚未实测；HexNumpad 的应用兼容性存在差异。Codex Micro 依赖桌面客户端；如升级后 Windows 缓存旧 HID 描述符导致无法识别，可手动取消配对后重新配对。
- 正式 APK 使用长期签名；beta.3 起同签名的兼容更新可覆盖安装，beta.1 或 beta.2 需一次性卸载重装，可能丢失设置。此前独立实验 APK 不属于正式应用。
- 本版不提供 Windows 麦克风音频端点。旧接收器和 VB-CABLE 仅保留在历史兼容版本中，不是本地语音的安装前提。

遇到问题，欢迎[提交 Issue](https://github.com/laizitengwanggededaozei/CodexMacro/issues/new)，附上手机型号、Android / Windows 版本、应用版本及简短现象即可。请勿附私人录音、聊天内容或密钥。

[开发与交付](docs/development.md) · [旧音频集成说明](docs/audio-integration.md) · [第三方许可](THIRD_PARTY_NOTICES.md)

## 致谢

基于 [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro) 与 [imliubo/codex-micro-4-core2](https://github.com/imliubo/codex-micro-4-core2)，使用 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 和 [X-ASR](https://github.com/Gilgamesh-J/X-ASR)，感谢原作者。

本项目非官方，与 OpenAI、Work Louder、Google 或 Apple 无隶属或背书关系。桌面客户端更新可能影响兼容性。[LGPL-3.0-only](LICENSE)。
