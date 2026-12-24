using NAudio.Wave;

namespace CodexMacro.Receiver;

internal static class Program
{
    [STAThread]
    static int Main(string[] args)
    {
        if (args.Contains("--self-test")) { ReceiverSelfTest.Run().GetAwaiter().GetResult(); return 0; }
        using var mutex = new Mutex(true, @"Local\CodexMacroAudioReceiver", out bool first);
        if (!first) { MessageBox.Show("CodexMacro audio receiver is already running."); return 0; }
        ApplicationConfiguration.Initialize();
        Application.Run(new ReceiverForm());
        return 0;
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
        var install = new Button { Text = "获取官方驱动", AutoSize = true };
        install.Click += (_, _) => {
            try {
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("https://vb-audio.com/Cable/") { UseShellExecute = true });
                MessageBox.Show("在官网下载 Windows VB-CABLE，解压全部文件，以管理员身份运行 Setup。按安装程序要求重启；本程序会自动复查驱动。", "安装虚拟麦克风");
            } catch { MessageBox.Show("无法打开浏览器，请访问 https://vb-audio.com/Cable/"); }
        };
        setup.Controls.Add(install);
        driverSetup.Controls.Add(setup);
        panel.Controls.Add(driverSetup);
        server = new BleReceiver(SetStatus);
        var menu = new ContextMenuStrip();
        menu.Items.Add("打开", null, (_, _) => { Show(); WindowState = FormWindowState.Normal; Activate(); });
        menu.Items.Add("退出", null, (_, _) => Close());
        tray = new NotifyIcon { Icon = SystemIcons.Application, Text = "CodexMacro 音频接收器", Visible = true, ContextMenuStrip = menu };
        tray.DoubleClick += (_, _) => { Show(); WindowState = FormWindowState.Normal; Activate(); };
        Resize += (_, _) => { if (WindowState == FormWindowState.Minimized) Hide(); };
        FormClosed += (_, _) => { driverCheck.Stop(); driverCheck.Dispose(); shutdown.Cancel(); tray.Dispose(); };
        driverCheck.Tick += (_, _) => CheckDriver();
        Shown += (_, _) => {
            CheckDriver();
            driverCheck.Start();
            _ = Task.Run(() => server.Run(shutdown.Token));
        };
    }

    private void CheckDriver()
    {
        bool present;
        try { present = WaveSink.CableAvailable(); } catch { present = false; }
        bool missing = !present;
        if (driverSetup.Visible == missing) return;
        driverSetup.Visible = missing;
        ClientSize = new Size(420, missing ? 250 : 164);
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
