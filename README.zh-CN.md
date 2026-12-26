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
- **本地语音输入**：手机端 X-ASR 识别中英文；按住说话时手机显示识别预览，松手后通过 Windows HexNumpad 蓝牙键盘 将本次最终文字输入电脑当前焦点，不自动发送消息。
- **一次开启 Windows 内置输入并配对**：本地语音模式无需 PC 接收器、虚拟声卡、额外 Codex Macro 账号或远程服务。

## 试试看

1. 从[测试版下载页](https://github.com/laizitengwanggededaozei/CodexMacro/releases)下载 Android APK，并安装到手机。
2. 授予蓝牙与麦克风权限，启动 Codex Macro，在 Windows 蓝牙设置中配对。打开支持 Codex Micro 的 ChatGPT 桌面版，查看控制、键盘与语音就绪状态。
3. 首次使用语音时，确认同意后按提示下载约 134 MB 的 X-ASR 模型，建议预留约 400 MB 空间。APK 不包含模型；下载后在手机端离线识别。
4. Windows 需一次启用内置 Unicode HexNumpad：为当前登录用户执行 `reg add "HKCU\Control Panel\Input Method" -v EnableHexNumpad -t REG_SZ -d 1`。若未生效则重启 Windows（QMK 建议重启）；必要时开启 Num Lock。参考 [QMK 官方配置](https://docs.qmk.fm/features/unicode)。聚焦目标编辑框，按住语音键说话，松手输入；完成前保持焦点，核对文字后再按独立发送键。

## 使用边界

- 仅发送最终文字，不同步实时修订、不传输音频。Windows HexNumpad 每次最多支持 512 个非控制 BMP 字符；超限或含不支持字符（例如很多 emoji）的整段拒绝，不截断。键盘报告按节奏发送，等待最多4分钟，长文本输入耗时较长；中断时可能已输入前缀，不自动重试、撤回或发送 Enter。传输完成不代表电脑实际显示正确；请保持目标编辑框的焦点。
- 原生键盘传输和 Windows HexNumpad 输入需分别进行物理设备验收。其他手机、蓝牙适配器、Windows 配置和 macOS 尚未实测；HexNumpad 的应用兼容性存在差异。Codex Micro 依赖桌面客户端；如升级后 Windows 缓存旧 HID 描述符导致无法识别，可手动取消配对后重新配对。
- 正式 APK 使用长期签名；beta.3 起同签名的兼容更新可覆盖安装，beta.1 或 beta.2 需一次性卸载重装，可能丢失设置。此前独立实验 APK 不属于正式应用。
- 本版不提供 Windows 麦克风音频端点。旧接收器和 VB-CABLE 仅保留在历史兼容版本中，不是本地语音的安装前提。

遇到问题，欢迎[提交 Issue](https://github.com/laizitengwanggededaozei/CodexMacro/issues/new)，附上手机型号、Android / Windows 版本、应用版本及简短现象即可。请勿附私人录音、聊天内容或密钥。

[开发与交付](docs/development.md) · [旧音频集成说明](docs/audio-integration.md) · [第三方许可](THIRD_PARTY_NOTICES.md)

## 致谢

基于 [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro) 与 [imliubo/codex-micro-4-core2](https://github.com/imliubo/codex-micro-4-core2)，使用 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 和 [X-ASR](https://github.com/Gilgamesh-J/X-ASR)，感谢原作者。

本项目非官方，与 OpenAI、Work Louder、Google 或 Apple 无隶属或背书关系。桌面客户端更新可能影响兼容性。[LGPL-3.0-only](LICENSE)。
