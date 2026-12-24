using System.Buffers.Binary;
using System.Net;
using System.Net.NetworkInformation;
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
    private readonly TextBox code = new() { ReadOnly = true, Multiline = true, UseSystemPasswordChar = false, Width = 480, Height = 75 };
    private readonly Label status = new() { AutoSize = true, Text = "Starting..." };
    private readonly ComboBox addresses = new() { DropDownStyle = ComboBoxStyle.DropDownList, Width = 240 };
    private readonly CancellationTokenSource shutdown = new();
    private readonly NotifyIcon tray;
    private readonly Receiver server;

    public ReceiverForm()
    {
        Text = "CodexMacro Audio Receiver";
        ClientSize = new Size(540, 300);
        var panel = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, Padding = new Padding(20) };
        Controls.Add(panel);
        panel.Controls.Add(new Label { AutoSize = true, Text = "Phone and PC must be on the same trusted network." });
        panel.Controls.Add(new Label { AutoSize = true, Text = "Select PC network address / 选择电脑局域网地址" });
        panel.Controls.Add(addresses);
        panel.Controls.Add(new Label { AutoSize = true, Text = "Private pairing code / 私密配对码（不要公开分享）" });
        panel.Controls.Add(code);
        var buttons = new FlowLayoutPanel { AutoSize = true };
        var copy = new Button { Text = "Copy / 复制", AutoSize = true };
        copy.Click += (_, _) => { if (code.Text.Length > 0) Clipboard.SetText(code.Text); };
        var refresh = new Button { Text = "Refresh IP / 刷新", AutoSize = true };
        refresh.Click += (_, _) => RefreshAddresses();
        buttons.Controls.Add(copy); buttons.Controls.Add(refresh); panel.Controls.Add(buttons);
        panel.Controls.Add(status);
        panel.Controls.Add(new Label { AutoSize = true, Text = "Windows input: CABLE Output (VB-Audio Virtual Cable)." });
        server = new Receiver(SetStatus);
        addresses.SelectedIndexChanged += (_, _) => {
            code.Text = addresses.SelectedItem is string addr ? server.PairingCode(addr) : "";
        };
        RefreshAddresses();
        var menu = new ContextMenuStrip();
        menu.Items.Add("Open / 打开", null, (_, _) => { Show(); WindowState = FormWindowState.Normal; Activate(); });
        menu.Items.Add("Exit / 退出", null, (_, _) => Close());
        tray = new NotifyIcon { Icon = SystemIcons.Application, Text = "CodexMacro audio receiver", Visible = true, ContextMenuStrip = menu };
        tray.DoubleClick += (_, _) => { Show(); WindowState = FormWindowState.Normal; Activate(); };
        Resize += (_, _) => { if (WindowState == FormWindowState.Minimized) Hide(); };
        FormClosed += (_, _) => { shutdown.Cancel(); tray.Dispose(); };
        Shown += (_, _) => _ = Task.Run(() => server.Run(shutdown.Token));
    }

    private void RefreshAddresses()
    {
        addresses.Items.Clear();
        foreach (var addr in NetworkInterface.GetAllNetworkInterfaces()
          .Where(n => n.OperationalStatus == OperationalStatus.Up && n.NetworkInterfaceType != NetworkInterfaceType.Loopback)
          .SelectMany(n => n.GetIPProperties().UnicastAddresses)
          .Select(a => a.Address).Where(a => a.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(a)).Distinct())
            addresses.Items.Add(addr.ToString());
        if (addresses.Items.Count > 0) addresses.SelectedIndex = 0;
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
    private const int Port = 58328;
    private static readonly byte[] Magic = Encoding.ASCII.GetBytes("CM2 AUDIO\n");

    public Receiver(Action<string> status, string? directory = null, Func<IAudioSink?>? factory = null)
    {
        sinkFactory = factory ?? WaveSink.Open;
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

    public string PairingCode(string host) => $"CM2|{host}|{Convert.ToHexString(SHA256.HashData(cert.RawData)).ToLowerInvariant()}|{token}";

    public async Task Run(CancellationToken stop)
    {
        var listener = new TcpListener(IPAddress.Any, Port);
        try {
            listener.Start();
            status("Ready / 等待手机按住麦克风");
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
    public static IAudioSink? Open()
    {
        // Never output to physical speakers or alter system defaults.
        for (int i = 0; i < WaveOut.DeviceCount; i++)
            if (WaveOut.GetCapabilities(i).ProductName.StartsWith("CABLE Input", StringComparison.OrdinalIgnoreCase))
                return new WaveSink(i);
        return null;
    }
    public void Write(byte[] data, int count) => buffer.AddSamples(data, 0, count);
    public async Task Drain(CancellationToken stop)
    {
        await Task.Delay(TimeSpan.FromMilliseconds(buffer.BufferedDuration.TotalMilliseconds + 180), stop);
        wave.Stop();
    }
    public void Dispose() => wave.Dispose();
}
