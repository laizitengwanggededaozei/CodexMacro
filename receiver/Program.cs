using NAudio.Wave;

namespace CodexMacro.Receiver;

internal static class Program
{
    [STAThread]
    static int Main(string[] args)
    {
        if (args.Contains("--self-test")) { ReceiverSelfTest.Run().GetAwaiter().GetResult(); return 0; }
        if (args.Contains("--verify-driver-package")) return VerifyDriverPackage().GetAwaiter().GetResult();
        using var mutex = new Mutex(true, @"Local\CodexMacroAudioReceiver", out bool first);
        if (!first) { MessageBox.Show("CodexMacro audio receiver is already running."); return 0; }
        ApplicationConfiguration.Initialize();
        Application.Run(new ReceiverForm());
        return 0;
    }

    private static async Task<int> VerifyDriverPackage()
    {
        string? directory = null;
        try
        {
            directory = Directory.CreateTempSubdirectory("CodexMacro-VBCABLE-Verify-").FullName;
            await CableInstaller.PrepareAsync(directory, new Progress<int>(), CancellationToken.None);
            Console.WriteLine($"Verified official Pack46 {CableInstaller.PackageSize} bytes, SHA256 {CableInstaller.PackageSha256}");
            Console.WriteLine($"Extracted {Directory.GetFiles(directory).Length} files; verified {CableInstaller.SetupName} hash and valid VB-Audio Authenticode signature.");
            Console.WriteLine("Installer NOT launched.");
            return 0;
        }
        catch (Exception ex) { Console.Error.WriteLine(ex); return 1; }
        finally { if (directory != null) Directory.Delete(directory, true); }
    }
}

internal sealed class ReceiverForm : Form
{
    private readonly Label status = new() { AutoSize = true, Text = "Starting..." };
    private readonly CancellationTokenSource shutdown = new();
    private readonly NotifyIcon tray;
    private readonly BleReceiver server;
    private readonly System.Windows.Forms.Timer driverCheck = new() { Interval = 5000 };
    private readonly Panel driverSetup = new() { AutoSize = true, Visible = false };
    private readonly Label driverResult = new() { AutoSize = true, MaximumSize = new Size(386, 0), Visible = false };
    private readonly Button install = new() { Text = "下载并安装 VB-CABLE", AutoSize = true };
    private readonly Button cancelDownload = new() { Text = "取消下载", AutoSize = true, Visible = false };
    private readonly ProgressBar downloadProgress = new() { Width = 360, Height = 16, Visible = false };
    private CancellationTokenSource? downloadCancellation;
    private bool setupRunning;

    public ReceiverForm()
    {
        Text = "CodexMacro 音频接收器";
        ClientSize = new Size(420, 164);
        var panel = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, Padding = new Padding(18) };
        Controls.Add(panel);
        panel.Controls.Add(new Label { AutoSize = true, Font = new Font(FontFamily.GenericSansSerif, 13, FontStyle.Bold), Text = Environment.MachineName });
        panel.Controls.Add(status);
        panel.Controls.Add(new Label { AutoSize = true, Text = "已配对蓝牙手机自动连接。无需网络或配对码。" });
        panel.Controls.Add(new Label { AutoSize = true, Text = "Windows 输入：CABLE Output (VB-Audio Virtual Cable)" });
        var setup = new FlowLayoutPanel { AutoSize = true, FlowDirection = FlowDirection.TopDown, WrapContents = false };
        setup.Controls.Add(new Label { AutoSize = true, Text = "未检测到 VB-CABLE。请先安装官方虚拟声卡。" });
        setup.Controls.Add(new Label { AutoSize = true, Text = "VB-CABLE 来源：VB-Audio · Donationware（捐赠软件）" });
        var official = new LinkLabel { AutoSize = true, Text = "官网 / 手动安装 / 支持作者" };
        official.LinkClicked += (_, _) => {
            try {
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(CableInstaller.Website) { UseShellExecute = true });
            } catch { MessageBox.Show("无法打开浏览器，请访问 " + CableInstaller.Website); }
        };
        setup.Controls.Add(official);
        install.Enabled = CableInstaller.Supported;
        install.Click += async (_, _) => await InstallDriverAsync();
        cancelDownload.Click += (_, _) => downloadCancellation?.Cancel();
        setup.Controls.Add(install);
        setup.Controls.Add(cancelDownload);
        setup.Controls.Add(downloadProgress);
        driverSetup.Controls.Add(setup);
        panel.Controls.Add(driverResult);
        panel.Controls.Add(driverSetup);
        server = new BleReceiver(SetStatus);
        var menu = new ContextMenuStrip();
        menu.Items.Add("打开", null, (_, _) => { Show(); WindowState = FormWindowState.Normal; Activate(); });
        menu.Items.Add("退出", null, (_, _) => Close());
        tray = new NotifyIcon { Icon = SystemIcons.Application, Text = "CodexMacro 音频接收器", Visible = true, ContextMenuStrip = menu };
        tray.DoubleClick += (_, _) => { Show(); WindowState = FormWindowState.Normal; Activate(); };
        Resize += (_, _) => { if (WindowState == FormWindowState.Minimized) Hide(); };
        FormClosing += (_, e) => {
            if (setupRunning && e.CloseReason == CloseReason.UserClosing) {
                e.Cancel = true;
                MessageBox.Show("请先完成或关闭 VB-Audio 自带的安装程序。");
            }
            else if (downloadCancellation != null && e.CloseReason == CloseReason.UserClosing) {
                e.Cancel = true;
                downloadCancellation.Cancel();
            }
            else downloadCancellation?.Cancel();
        };
        FormClosed += (_, _) => { driverCheck.Stop(); driverCheck.Dispose(); shutdown.Cancel(); tray.Dispose(); };
        driverCheck.Tick += (_, _) => CheckDriver();
        Shown += (_, _) => {
            CheckDriver();
            driverCheck.Start();
            _ = Task.Run(() => server.Run(shutdown.Token));
        };
    }

    private bool DriverPresent()
    {
        try { return WaveSink.CableAvailable(); } catch { return false; }
    }

    private void ShowDriverResult(string message)
    {
        if (IsDisposed || Disposing) return;
        driverResult.Text = message;
        driverResult.Visible = message.Length != 0;
    }

    private void CheckDriver()
    {
        if (IsDisposed || Disposing) return;
        bool missing = !DriverPresent();
        bool showSetup = missing || downloadCancellation != null || setupRunning;
        driverSetup.Visible = showSetup;
        install.Enabled = CableInstaller.Supported && missing && downloadCancellation == null && !setupRunning;
        var size = new Size(420, showSetup ? 350 : driverResult.Visible ? 215 : 164);
        if (ClientSize != size) ClientSize = size;
    }

    private async Task InstallDriverAsync()
    {
        // Also recheck on click: the user may have installed it since the last timer tick.
        if (!CableInstaller.Supported || downloadCancellation != null || setupRunning || DriverPresent()) {
            CheckDriver();
            return;
        }
        using var cancellation = new CancellationTokenSource();
        downloadCancellation = cancellation;
        string? directory = null;
        try
        {
            ShowDriverResult("从 VB-Audio 官方下载 Pack46…");
            install.Enabled = false;
            cancelDownload.Visible = true;
            downloadProgress.Value = 0;
            downloadProgress.Visible = true;
            directory = Directory.CreateTempSubdirectory("CodexMacro-VBCABLE-").FullName;
            var progress = new Progress<int>(value => {
                if (!IsDisposed && !Disposing && downloadCancellation == cancellation && !setupRunning) {
                    downloadProgress.Value = value;
                    if (value == 100) ShowDriverResult("下载完成，校验文件和安装程序签名…");
                }
            });
            await CableInstaller.PrepareAsync(directory, progress, cancellation.Token);
            cancellation.Token.ThrowIfCancellationRequested();
            if (IsDisposed || Disposing) return;
            if (DriverPresent()) {
                ShowDriverResult("已检测到 VB-CABLE，无需重复安装。");
                return;
            }
            setupRunning = true;
            cancelDownload.Visible = false;
            downloadProgress.Visible = false;
            ShowDriverResult("请在 Windows 权限提示和 VB-Audio 安装窗口中确认安装。");
            await CableInstaller.LaunchSetupAsync(directory);
            ShowDriverResult("安装窗口已关闭。若已完成安装，请重启 Windows，然后在 Windows 和 Codex 的麦克风设置中选择 CABLE Output。");
        }
        catch (OperationCanceledException) { ShowDriverResult("已取消下载，可以重试。"); }
        catch (System.ComponentModel.Win32Exception ex) when (ex.NativeErrorCode == 1223)
        { ShowDriverResult("已取消安装，可以重试。"); }
        catch (Exception ex) { ShowDriverResult("未完成安装：" + ex.Message.Split(new[] { '\r', '\n' }, 2)[0]); }
        finally
        {
            // Do not delete the extracted files until the vendor's setup has exited.
            if (directory != null) try { Directory.Delete(directory, true); } catch { }
            setupRunning = false;
            downloadCancellation = null;
            if (!IsDisposed && !Disposing) {
                cancelDownload.Visible = false;
                downloadProgress.Visible = false;
                CheckDriver();
            }
        }
    }

    private void SetStatus(string message)
    {
        if (IsDisposed || !IsHandleCreated) return;
        try { BeginInvoke((Action)(() => status.Text = message)); } catch (InvalidOperationException) { }
    }
}

internal interface IAudioSink : IDisposable
{
    void Write(byte[] data, int count);
    Task Drain(CancellationToken stop);
}

internal sealed class WaveSink : IAudioSink
{
    private readonly WaveOutEvent wave;
    private readonly BufferedWaveProvider buffer;
    private bool playing;
    private WaveSink(int device)
    {
        wave = new WaveOutEvent { DeviceNumber = device, DesiredLatency = 80, NumberOfBuffers = 3 };
        buffer = new BufferedWaveProvider(new WaveFormat(48000, 16, 1)) {
            BufferDuration = TimeSpan.FromMilliseconds(1000), DiscardOnBufferOverflow = false, ReadFully = true
        };
        try { wave.Init(buffer); }
        catch { wave.Dispose(); throw; }
    }
    private static int FindCableOutputDevice()
    {
        for (int i = 0; i < WaveOut.DeviceCount; i++)
            if (WaveOut.GetCapabilities(i).ProductName.StartsWith("CABLE Input", StringComparison.OrdinalIgnoreCase))
                return i;
        return -1;
    }
    public static bool CableAvailable()
    {
        if (FindCableOutputDevice() < 0) return false;
        for (int i = 0; i < WaveIn.DeviceCount; i++)
            if (WaveIn.GetCapabilities(i).ProductName.StartsWith("CABLE Output", StringComparison.OrdinalIgnoreCase))
                return true;
        return false;
    }
    public static IAudioSink? Open()
    {
        // Never output to physical speakers or alter system defaults.
        if (!CableAvailable()) return null;
        int device = FindCableOutputDevice();
        return device >= 0 ? new WaveSink(device) : null;
    }
    public void Write(byte[] data, int count)
    {
        buffer.AddSamples(data, 0, count);
        if (!playing && buffer.BufferedDuration.TotalMilliseconds >= 120) { wave.Play(); playing = true; }
    }
    public async Task Drain(CancellationToken stop)
    {
        if (!playing && buffer.BufferedBytes > 0) { wave.Play(); playing = true; }
        await Task.Delay(TimeSpan.FromMilliseconds(buffer.BufferedDuration.TotalMilliseconds + 180), stop);
        wave.Stop();
    }
    public void Dispose() => wave.Dispose();
}
