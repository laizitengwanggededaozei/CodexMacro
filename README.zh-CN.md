<div align="center">
  <img src="docs/assets/codex-macro-mark.svg" width="88" alt="Codex Macro"/>
  <h1>Codex Macro</h1>
  <p><b>让手机成为你的 Codex 小键盘。</b></p>
  <p>轻点切换会话 · 轻点说话 · 继续创造。</p>
  <p><a href="README.md">English</a> · 简体中文</p>
  <p><a href="https://github.com/laizitengwanggededaozei/CodexMacro/releases/tag/v0.3.0-beta.3#中文"><b>↓ 下载 Windows 测试版</b></a> &nbsp;·&nbsp; <a href="https://github.com/Patchself/CodexMacro">原始项目</a></p>
</div>

## 小小的控制器，大大的工作流

将 Android 手机变成 ChatGPT 桌面版 **Codex Micro** 的无线控制器。不用再买一个小键盘。

- **六个智能体键**：一键切换会话，一眼看到工作状态。
- **快捷操作**：确认、拒绝、分叉、发送，触手可及。
- **采纳预测（下一版）**：Codex 桌面端位于前台且有可见预测时，默认采纳键依次发出 Alt+L、Tab，不自动发送消息。主机使用其他快捷键时，可在设置关闭「Tab 前聚焦聊天输入框（Alt+L）」恢复普通 Tab；macOS 未验证。
- **清空草稿（下一版，Windows）：** 仅清空当前获得焦点的 ChatGPT/Codex 主输入框纯文本，需新版已配对接收器及 VB-CABLE。无法识别、含可见嵌入对象或已变化的目标直接拒绝；富文本及附件场景尚未验证。不会发送消息。
- **点击说话**：使用手机内置麦克风，同一蓝牙连接传输语音（Windows 测试版）。
- **只配对一次**：无需额外 Wi-Fi、IP 地址或音频配对码。

## 试试看

1. [下载手机 APK 和 Windows 接收器](https://github.com/laizitengwanggededaozei/CodexMacro/releases/tag/v0.3.0-beta.3#中文)。
2. 打开手机上的 Codex Macro，授予蓝牙权限，在 Windows 蓝牙设置里配对。
3. 启动接收器。缺少 VB-CABLE 时，点击「下载并安装 VB-CABLE」，按照原厂安装程序提示操作。已安装无需重复安装，也可从[官网](https://vb-audio.com/Cable/)手动安装。
4. 在 Windows 和 ChatGPT 的麦克风设置中选择 **CABLE Output**，点击手机语音键开始，再点结束。如果耳机仍在连接，等出现收音提示后说话。

手机语音需要 Android 10 或以上、支持 Opus 编码与 BLE 外设，以及具备蓝牙 LE 和 Codex Micro 功能的 Windows 电脑。手机语音仍需接收器与 VB-CABLE。Android APK 现使用长期正式签名。从 beta.1 或 beta.2 升级需一次性卸载重装，旧设置可能丢失；后续保持相同签名和递增版本号即可覆盖升级。Windows EXE 仍未签名，可信签名审核中。

## 一起把它变得更好

已在 Redmi K70 至尊版与 Windows 上验证原生智能体按键和连续 BLE 数据传输，双端构建与自动测试已通过。官方下载、文件完整性和 Windows 驱动签名验证已通过；**首次安装界面、权限提示和真实语音转写仍需实机验收。** 不同手机和蓝牙适配器的兼容性可能不同。

遇到问题，欢迎[提交 Issue](https://github.com/laizitengwanggededaozei/CodexMacro/issues/new)。告诉我们手机型号、Android 版本、Windows 版本和遇到的现象就好。请勿附上私人录音、密钥或聊天内容。

源码及构建参见 [0.3.0 测试版源码](https://github.com/laizitengwanggededaozei/CodexMacro/tree/v0.3.0-beta.3) 和[音频集成说明](https://github.com/laizitengwanggededaozei/CodexMacro/blob/v0.3.0-beta.3/docs/audio-integration.md)。原版 macOS 用法及完整控制说明参见 [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro)。

开发、验证与发布流程：[开发维护说明](docs/development.md) · [Windows 分发说明](docs/windows-distribution.md)（英文）。

## 致谢

基于 [Patchself/CodexMacro](https://github.com/Patchself/CodexMacro) 与参考协议 [imliubo/codex-micro-4-core2](https://github.com/imliubo/codex-micro-4-core2)，感谢原作者。

本项目非官方，与 OpenAI、Work Louder、Google 或 Apple 无隶属或背书关系。桌面客户端更新可能影响兼容性。[LGPL-3.0-only](LICENSE)。
