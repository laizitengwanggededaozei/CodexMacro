using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using System.Net.Security;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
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
    private readonly Receiver server;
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
        panel.Controls.Add(new Label { AutoSize = true, Text = "手机与电脑处于同一局域网。在手机按麦克风键连接。" });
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
        server = new Receiver(SetStatus, approval: ApprovePairing);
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

    private Task<bool> ApprovePairing(string code, CancellationToken stop)
    {
        var result = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        if (IsDisposed || !IsHandleCreated) return Task.FromResult(false);
        try {
            BeginInvoke((Action)(() => {
                if (stop.IsCancellationRequested) { result.TrySetResult(false); return; }
                using var prompt = new Form { Text = "CodexMacro · 确认手机连接", ClientSize = new Size(340, 150), StartPosition = FormStartPosition.CenterScreen, TopMost = true, FormBorderStyle = FormBorderStyle.FixedDialog, MaximizeBox = false, MinimizeBox = false };
                var flow = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, Padding = new Padding(12), WrapContents = false };
                flow.Controls.Add(new Label { AutoSize = true, Text = "请确认手机上显示的编号一致，再连接。" });
                flow.Controls.Add(new Label { AutoSize = true, Font = new Font(FontFamily.GenericSansSerif, 18, FontStyle.Bold), Text = code });
                var buttons = new FlowLayoutPanel { AutoSize = true };
                var yes = new Button { Text = "确认连接", DialogResult = DialogResult.Yes, AutoSize = true };
                var no = new Button { Text = "拒绝", DialogResult = DialogResult.No, AutoSize = true };
                buttons.Controls.Add(yes); buttons.Controls.Add(no); flow.Controls.Add(buttons); prompt.Controls.Add(flow);
                prompt.CancelButton = no;
                using var timer = new System.Windows.Forms.Timer { Interval = 500 };
                timer.Tick += (_, _) => { if (stop.IsCancellationRequested) prompt.Close(); };
                timer.Start();
                result.TrySetResult(prompt.ShowDialog() == DialogResult.Yes && !stop.IsCancellationRequested);
            }));
        } catch (InvalidOperationException) { result.TrySetResult(false); }
        return result.Task.WaitAsync(stop);
    }

    private void SetStatus(string message)
    {
        if (IsDisposed || !IsHandleCreated) return;
        try { BeginInvoke((Action)(() => status.Text = message)); } catch (InvalidOperationException) { }
    }
}

internal sealed class Receiver
{
    private readonly Action<string> status;
    private readonly X509Certificate2 cert;
    private readonly string token;
    private readonly Func<IAudioSink?> sinkFactory;
    private readonly Func<string, CancellationToken, Task<bool>> approve;
    private const int Port = 58328;
    private static readonly byte[] Magic = Encoding.ASCII.GetBytes("CM2 AUDIO\n");
    private static readonly byte[] PairMagic = Encoding.ASCII.GetBytes("CM2 PAIR!\n");

    public Receiver(Action<string> status, string? directory = null, Func<IAudioSink?>? factory = null, Func<string, CancellationToken, Task<bool>>? approval = null)
    {
        sinkFactory = factory ?? WaveSink.Open;
        approve = approval ?? ((_, _) => Task.FromResult(false));
        this.status = status;
        var dir = directory ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "CodexMacroReceiver");
        Directory.CreateDirectory(dir);
        var certificatePath = Path.Combine(dir, "receiver.pfx");
        var tokenPath = Path.Combine(dir, "pairing.key");
        if (!File.Exists(certificatePath)) {
            using var rsa = RSA.Create(2048);
            var request = new CertificateRequest("CN=CodexMacro Audio Receiver", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
            using var created = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddYears(5));
            File.WriteAllBytes(certificatePath, created.Export(X509ContentType.Pfx));
        }
        cert = new X509Certificate2(certificatePath, (string?)null, X509KeyStorageFlags.UserKeySet | X509KeyStorageFlags.PersistKeySet);
        if (!File.Exists(tokenPath)) File.WriteAllText(tokenPath, Convert.ToHexString(RandomNumberGenerator.GetBytes(32)).ToLowerInvariant());
        token = File.ReadAllText(tokenPath).Trim();
    }

    internal string Fingerprint => Convert.ToHexString(SHA256.HashData(cert.RawData)).ToLowerInvariant();
    internal string PairingCode(string host) => $"CM2|{host}|{Fingerprint}|{token}";
    internal static string MatchCode(string fingerprint, string nonce) =>
        Convert.ToHexString(SHA256.HashData(Encoding.ASCII.GetBytes(fingerprint + nonce)))[..8];

    internal byte[]? DiscoveryResponse(byte[] packet)
    {
        var query = Encoding.ASCII.GetString(packet).Split('|');
        if (query.Length != 2 || query[0] != "CM2 DISCOVER" || !ValidHex(query[1])) return null;
        var name = Environment.MachineName.Replace("|", "");
        return Encoding.UTF8.GetBytes($"CM2 PC|{query[1]}|{name}|{Fingerprint}");
    }

    private static bool ValidHex(string text) => text.Length == 64 && text.All(c => c is >= '0' and <= '9' or >= 'a' and <= 'f');

    private async Task Discover(CancellationToken stop)
    {
        try {
            using var udp = new UdpClient(58329);
            while (!stop.IsCancellationRequested) {
                var request = await udp.ReceiveAsync(stop);
                var reply = DiscoveryResponse(request.Buffer);
                if (reply != null) await udp.SendAsync(reply, request.RemoteEndPoint, stop);
            }
        } catch (OperationCanceledException) { }
        catch (SocketException) { status("无法启动局域网发现 / 请检查防火墙或重复进程"); }
    }

    public async Task Run(CancellationToken stop)
    {
        var listener = new TcpListener(IPAddress.Any, Port);
        try {
            listener.Start();
            _ = Discover(stop);
            status("等待手机连接");
            while (!stop.IsCancellationRequested) {
                using var client = await listener.AcceptTcpClientAsync(stop);
                client.NoDelay = true;
                try { await Handle(client, stop); }
                catch (Exception) when (!stop.IsCancellationRequested) { status("Audio disconnected / 连接中断，松开重试"); }
            }
        } catch (OperationCanceledException) { }
        catch (Exception) { status("Cannot listen on port 58328 / 无法启动音频接收器"); }
        finally { listener.Stop(); }
    }

    internal async Task Handle(TcpClient client, CancellationToken stop)
    {
        using var ssl = new SslStream(client.GetStream());
        using var handshake = CancellationTokenSource.CreateLinkedTokenSource(stop);
        handshake.CancelAfter(TimeSpan.FromSeconds(4));
        await ssl.AuthenticateAsServerAsync(new SslServerAuthenticationOptions {
            ServerCertificate = cert,
            EnabledSslProtocols = SslProtocols.Tls12 | SslProtocols.Tls13,
            ClientCertificateRequired = false
        }, handshake.Token);
        var credentials = new byte[Magic.Length + 64];
        await ssl.ReadExactlyAsync(credentials, handshake.Token);
        if (credentials.AsSpan(0, PairMagic.Length).SequenceEqual(PairMagic)) {
            var nonce = Encoding.ASCII.GetString(credentials, PairMagic.Length, 64);
            if (!ValidHex(nonce)) { await ssl.WriteAsync(new byte[]{0}, stop); return; }
            using var decision = CancellationTokenSource.CreateLinkedTokenSource(stop);
            decision.CancelAfter(TimeSpan.FromSeconds(35));
            if (!await approve(MatchCode(Fingerprint, nonce), decision.Token)) {
                await ssl.WriteAsync(new byte[]{0}, stop);
                return;
            }
            await ssl.WriteAsync(new byte[]{3}, stop);
            await ssl.WriteAsync(Encoding.ASCII.GetBytes(token), stop);
            status("手机已配对，等待收音");
            return;
        }
        if (!credentials.AsSpan(0, Magic.Length).SequenceEqual(Magic) ||
            !CryptographicOperations.FixedTimeEquals(credentials.AsSpan(Magic.Length), Encoding.ASCII.GetBytes(token))) {
            await ssl.WriteAsync(new byte[]{0}, stop);
            return;
        }
        using var sink = sinkFactory();
        if (sink == null) {
            status("VB-CABLE not found / 请先安装 VB-CABLE");
            await ssl.WriteAsync(new byte[]{0}, stop);
            return;
        }
        await ssl.WriteAsync(new byte[]{1}, stop);
        status("Receiving phone audio / 手机正在收音");
        var length = new byte[4];
        var frame = new byte[3840];
        using var duration = CancellationTokenSource.CreateLinkedTokenSource(stop);
        duration.CancelAfter(TimeSpan.FromSeconds(125));
        while (true) {
            using var packet = CancellationTokenSource.CreateLinkedTokenSource(duration.Token);
            packet.CancelAfter(TimeSpan.FromSeconds(3));
            await ssl.ReadExactlyAsync(length, packet.Token);
            var count = BinaryPrimitives.ReadInt32BigEndian(length);
            if (count == 0) break;
            if (count < 0 || count > frame.Length || count % 2 != 0) throw new InvalidDataException("Invalid PCM frame");
            await ssl.ReadExactlyAsync(frame.AsMemory(0, count), packet.Token);
            sink.Write(frame, count);
        }
        // Let the last queued audio reach the virtual input before acknowledging release.
        await sink.Drain(stop);
        await ssl.WriteAsync(new byte[]{2}, stop);
        status("Ready / 等待手机按住麦克风");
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
    private WaveSink(int device)
    {
        wave = new WaveOutEvent { DeviceNumber = device, DesiredLatency = 80, NumberOfBuffers = 3 };
        buffer = new BufferedWaveProvider(new WaveFormat(48000, 16, 1)) {
            BufferDuration = TimeSpan.FromMilliseconds(500), DiscardOnBufferOverflow = false, ReadFully = true
        };
        try { wave.Init(buffer); wave.Play(); }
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
    public void Write(byte[] data, int count) => buffer.AddSamples(data, 0, count);
    public async Task Drain(CancellationToken stop)
    {
        await Task.Delay(TimeSpan.FromMilliseconds(buffer.BufferedDuration.TotalMilliseconds + 180), stop);
        wave.Stop();
    }
    public void Dispose() => wave.Dispose();
}
