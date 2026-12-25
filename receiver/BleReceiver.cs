using System.Buffers.Binary;
using System.Threading.Channels;
using Concentus;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.GenericAttributeProfile;
using Windows.Devices.Enumeration;
using Windows.Foundation;
using Windows.Storage.Streams;

namespace CodexMacro.Receiver;

internal sealed record AudioPacket(byte Type, int Id, int Sequence, List<byte[]> Frames)
{
    internal static AudioPacket Parse(byte[] data)
    {
        if (data.Length is < 9 or > 512 || data[0] is < 1 or > 4) throw new InvalidDataException("BLE audio header");
        var type = data[0];
        var id = BinaryPrimitives.ReadInt32LittleEndian(data.AsSpan(1));
        var sequence = BinaryPrimitives.ReadInt32LittleEndian(data.AsSpan(5));
        if (sequence < 0) throw new InvalidDataException("BLE audio sequence");
        var frames = new List<byte[]>();
        for (int pos = 9; pos < data.Length;) {
            if (type != 2 || frames.Count >= 4 || pos + 2 > data.Length) throw new InvalidDataException("BLE audio frame count");
            int length = BinaryPrimitives.ReadUInt16LittleEndian(data.AsSpan(pos));
            pos += 2;
            if (length < 1 || pos + length > data.Length) throw new InvalidDataException("BLE audio frame length");
            frames.Add(data.AsSpan(pos, length).ToArray());
            pos += length;
        }
        if ((type == 2) != (frames.Count > 0)) throw new InvalidDataException("BLE audio frame type");
        return new AudioPacket(type, id, sequence, frames);
    }

    internal static byte[] Ack(byte type, int id)
    {
        var bytes = new byte[5];
        bytes[0] = type;
        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(1), id);
        return bytes;
    }

    internal static byte[] Decode(IOpusDecoder decoder, byte[] frame)
    {
        var samples = new short[5760];
        int count = decoder.Decode(frame, samples, samples.Length, false);
        if (count <= 0 || count > samples.Length) throw new InvalidDataException("Opus decode");
        var pcm = new byte[count * 2];
        System.Buffer.BlockCopy(samples, 0, pcm, 0, pcm.Length);
        return pcm;
    }
}

internal sealed class BleReceiver(Action<string> status)
{
    private int composerWorkerActive;
    internal bool ComposerWorkerRunning => Volatile.Read(ref composerWorkerActive) != 0;
    private static readonly Guid AudioService = new("9e6d01b0-b42b-47f4-b688-214b513a1000");
    private static readonly Guid AudioNotify = new("9e6d01b0-b42b-47f4-b688-214b513a1001");
    private static readonly Guid AudioCommand = new("9e6d01b0-b42b-47f4-b688-214b513a1002");

    private static async Task<T> GattOperation<T>(IAsyncOperation<T> operation, CancellationToken stop)
    {
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(stop);
        deadline.CancelAfter(TimeSpan.FromSeconds(10));
        return await operation.AsTask(deadline.Token);
    }

    public async Task Run(CancellationToken stop)
    {
        while (!stop.IsCancellationRequested) {
            try {
                status("等待已配对的 CodexMacro 手机");
                var devices = await GattOperation(DeviceInformation.FindAllAsync(BluetoothLEDevice.GetDeviceSelectorFromPairingState(true)), stop);
                var matches = new List<(BluetoothLEDevice Device, GattDeviceService Service)>();
                try {
                    foreach (var info in devices) {
                        if (stop.IsCancellationRequested) break;
                        var device = await GattOperation(BluetoothLEDevice.FromIdAsync(info.Id), stop);
                        if (device == null) continue;
                        bool keep = false;
                        try {
                            if (device.ConnectionStatus != BluetoothConnectionStatus.Connected) continue;
                            var services = await GattOperation(device.GetGattServicesForUuidAsync(AudioService, BluetoothCacheMode.Uncached), stop);
                            if (services.Status != GattCommunicationStatus.Success || services.Services.Count == 0) continue;
                            matches.Add((device, services.Services[0]));
                            foreach (var extra in services.Services.Skip(1)) extra.Dispose();
                            keep = true;
                        } catch (OperationCanceledException) when (stop.IsCancellationRequested) { throw; }
                        catch { /* another connected BLE device is not necessarily CodexMacro */ }
                        finally { if (!keep) device.Dispose(); }
                    }
                    if (matches.Count == 1) {
                        var match = matches[0];
                        await Receive(match.Device, match.Service, stop);
                    } else if (matches.Count > 1) {
                        status("检测到多个 CodexMacro 手机，请只保留当前要使用的手机连接");
                    }
                } finally {
                    foreach (var match in matches) { match.Service.Dispose(); match.Device.Dispose(); }
                }
                await Task.Delay(1500, stop);
            } catch (OperationCanceledException) when (stop.IsCancellationRequested) { return; }
            catch (Exception ex) {
                status("蓝牙音频连接中断，正在恢复 (" + ex.GetType().Name + ")");
                try { await Task.Delay(2000, stop); } catch (OperationCanceledException) { return; }
            }
        }
    }

    private static bool NativeAudioAvailable() {
        try { return WaveSink.CableAvailable(); } catch { return false; }
    }

    private async Task Receive(BluetoothLEDevice device, GattDeviceService service, CancellationToken stop)
    {
        var notify = await GattOperation(service.GetCharacteristicsForUuidAsync(AudioNotify, BluetoothCacheMode.Uncached), stop);
        var command = await GattOperation(service.GetCharacteristicsForUuidAsync(AudioCommand, BluetoothCacheMode.Uncached), stop);
        if (notify.Status != GattCommunicationStatus.Success || notify.Characteristics.Count != 1 ||
            command.Status != GattCommunicationStatus.Success || command.Characteristics.Count != 1) throw new IOException("Audio characteristic unavailable");
        var data = notify.Characteristics[0];
        var ack = command.Characteristics[0];
        var queue = Channel.CreateBounded<byte[]>(new BoundedChannelOptions(64) { SingleReader = true, FullMode = BoundedChannelFullMode.Wait });
        var readyReplies = Channel.CreateBounded<byte[]>(new BoundedChannelOptions(8) { SingleReader = true, FullMode = BoundedChannelFullMode.DropOldest });
        using var sessionStop = CancellationTokenSource.CreateLinkedTokenSource(stop);
        using var writerGate = new SemaphoreSlim(1);
        var session = service.Session;
        var sessionToken = sessionStop.Token;
        int audioAdmission = 0;
        void Invalidate() {
            Volatile.Write(ref audioAdmission, 0);
            queue.Writer.TryComplete();
            readyReplies.Writer.TryComplete();
            try { sessionStop.Cancel(); } catch (ObjectDisposedException) { }
        }

        void OnValue(GattCharacteristic _, GattValueChangedEventArgs args)
        {
            try {
                using var reader = DataReader.FromBuffer(args.CharacteristicValue);
                if (reader.UnconsumedBufferLength is < 9 or > 512) throw new InvalidDataException("Unexpected BLE audio packet");
                var bytes = new byte[(int)reader.UnconsumedBufferLength];
                reader.ReadBytes(bytes);
                if (bytes[0] == 0) {
                    if (bytes.Length != 9) throw new InvalidDataException("Invalid audio READY reply");
                    readyReplies.Writer.TryWrite(bytes);
                } else if (Volatile.Read(ref audioAdmission) != 0 && !queue.Writer.TryWrite(bytes)) Invalidate();
            } catch (Exception) { Invalidate(); }
        }

        void OnDisconnect(BluetoothLEDevice sender, object args)
        {
            if (sender.ConnectionStatus != BluetoothConnectionStatus.Connected) Invalidate();
        }

        void OnSessionChanged(GattSession sender, GattSessionStatusChangedEventArgs _) {
            if (sender.SessionStatus != GattSessionStatus.Active) Invalidate();
        }
        void OnPduChanged(GattSession sender, object _) => Invalidate();

        async Task<bool> WriteCommand(byte[] value, CancellationToken token, bool optional = false)
        {
            using var bounded = CancellationTokenSource.CreateLinkedTokenSource(sessionToken, token);
            bounded.CancelAfter(TimeSpan.FromSeconds(4));
            await writerGate.WaitAsync(bounded.Token);
            try {
                using var writer = new DataWriter();
                writer.WriteBytes(value);
                // Only matching ACK can reach COMMIT. Accept subsequent START frames with matching epoch;
                // an immediate post-commit notification is not dropped while ATT response is in flight.
                if (value[0] == 5) Volatile.Write(ref audioAdmission, 1);
                var result = await ack.WriteValueAsync(writer.DetachBuffer(), GattWriteOption.WriteWithResponse).AsTask(bounded.Token);
                if (result == GattCommunicationStatus.ProtocolError && optional) return false; // old Android or an expired optional action
                if (result != GattCommunicationStatus.Success) throw new IOException("Bluetooth acknowledgement failed: " + result);
                return true;
            } finally { writerGate.Release(); }
        }
        Task Reply(byte[] value) => WriteCommand(value, sessionToken);

        data.ValueChanged += OnValue;
        device.ConnectionStatusChanged += OnDisconnect;
        session.SessionStatusChanged += OnSessionChanged;
        session.MaxPduSizeChanged += OnPduChanged;
        Task? keepAlive = null;
        try {
            status("正在重新建立音频会话 · 等待手机确认");
            // Refresh this audio subscription only; never reset the system bond or HID subscription.
            using var subscriptionTimeout = CancellationTokenSource.CreateLinkedTokenSource(sessionToken);
            subscriptionTimeout.CancelAfter(TimeSpan.FromSeconds(8));
            var unsubscribed = await data.WriteClientCharacteristicConfigurationDescriptorAsync(GattClientCharacteristicConfigurationDescriptorValue.None).AsTask(subscriptionTimeout.Token);
            if (unsubscribed != GattCommunicationStatus.Success) throw new IOException("Cannot reset audio subscription");
            var subscribed = await data.WriteClientCharacteristicConfigurationDescriptorAsync(GattClientCharacteristicConfigurationDescriptorValue.Notify).AsTask(subscriptionTimeout.Token);
            if (subscribed != GattCommunicationStatus.Success) throw new IOException("Cannot subscribe");
            int payload = Math.Min(512, Math.Max(0, session.MaxPduSize - 3));
            if (payload < 120) { status("蓝牙协商包长不足，暂不启用手机麦克风"); return; }
            bool nativeAudio = NativeAudioAvailable();
            var handshake = new AudioHandshake(AudioHandshake.NewEpoch(), payload, nativeAudio);
            try {
                await handshake.NegotiateAsync(readyReplies.Reader, (bytes, token) => WriteCommand(bytes, token), TimeSpan.FromSeconds(2), sessionToken);
            } catch (IOException) when (!nativeAudio) {
                status("未建立仅文本连接，请确认手机支持本地转写；原生音频需 VB-CABLE");
                await Task.Delay(2500, sessionToken);
                return;
            }
            // Older Android rejects the optional capability without disturbing audio.
            // A previous session's stuck UIA provider must not spawn another worker.
            IComposerClearSession? composer = null;
            if (!ComposerWorkerRunning) {
                var clear = new ComposerClearSession<ComposerTarget>(handshake.Epoch, ComposerTarget.Capture,
                    target => target.IsEmpty, (target, current, deadline) => target.Clear(current, deadline),
                    () => Environment.TickCount64);
                var text = new ComposerTextSession<ComposerTarget>(handshake.Epoch, payload, ComposerTarget.Capture,
                    target => target.SnapshotText, (target, expected, replacement, current, deadline) =>
                        target.ReplaceExact(expected, replacement, current, deadline) switch {
                            ComposerTarget.Cleared => ComposerMutationResult.Verified,
                            ComposerTarget.Blocked => ComposerMutationResult.Blocked,
                            _ => ComposerMutationResult.Unconfirmed
                        }, () => Environment.TickCount64);
                composer = new ComposerActionSession(handshake.Epoch, clear, text);
            }
            bool textCapabilityRejected = false;
            async Task AdvertiseComposerCapabilities() {
                if (composer == null) return;
                await WriteCommand(ComposerClearSession<ComposerTarget>.Capability(handshake.Epoch), sessionToken, optional: true);
                if (!textCapabilityRejected)
                    textCapabilityRejected = !await WriteCommand(ComposerTextWire.Capability(handshake.Epoch), sessionToken, optional: true);
            }
            // Capability means protocol support, not permission to inspect a
            // draft before the user's explicit Begin/clear intent.
            await AdvertiseComposerCapabilities();
            status(nativeAudio ? "蓝牙通道已就绪 · 原生音频可用 · 点击开始，再次点击停止" :
                composer != null && !textCapabilityRejected ? "文本通道已连通 · 原生音频未启用" : "文本操作暂不可用 · 原生音频未启用");
            async Task Renew() {
                try {
                    while (!sessionToken.IsCancellationRequested) {
                        await Task.Delay(TimeSpan.FromSeconds(5), sessionToken);
                        // Native availability is immutable for a committed epoch.
                        // Installing/removing the optional driver reconnects and negotiates anew.
                        if (NativeAudioAvailable() != nativeAudio) throw new IOException("Native audio capability changed");
                        await handshake.NegotiateAsync(readyReplies.Reader, (bytes, token) => WriteCommand(bytes, token), TimeSpan.FromSeconds(2), sessionToken);
                        await AdvertiseComposerCapabilities();
                    }
                } catch (OperationCanceledException) when (sessionToken.IsCancellationRequested) { }
                catch (Exception ex) {
                    status("音频会话已失效，正在恢复 (" + ex.GetType().Name + ")");
                    Invalidate();
                }
            }
            keepAlive = Renew();
            Func<IAudioSink?> openSink = nativeAudio ? WaveSink.Open : () => null;
            await ProcessAudio(queue.Reader, () => device.ConnectionStatus == BluetoothConnectionStatus.Connected &&
                session.SessionStatus == GattSessionStatus.Active, openSink, Reply, sessionToken, handshake.Epoch,
                composer, bytes => WriteCommand(bytes, sessionToken, optional: true));
        } catch (OperationCanceledException) when (sessionToken.IsCancellationRequested && !stop.IsCancellationRequested) {
            status("音频会话已断开，正在重新协商");
        } finally {
            sessionStop.Cancel();
            if (keepAlive != null) await keepAlive;
            data.ValueChanged -= OnValue;
            device.ConnectionStatusChanged -= OnDisconnect;
            session.SessionStatusChanged -= OnSessionChanged;
            session.MaxPduSizeChanged -= OnPduChanged;
            try {
                using var cleanup = new CancellationTokenSource(TimeSpan.FromSeconds(3));
                await data.WriteClientCharacteristicConfigurationDescriptorAsync(GattClientCharacteristicConfigurationDescriptorValue.None).AsTask(cleanup.Token);
            } catch { }
        }
    }

    internal async Task ProcessAudio(ChannelReader<byte[]> reader, Func<bool> connected,
        Func<IAudioSink?> openSink, Func<byte[], Task> Reply, CancellationToken stop, int? expectedEpoch = null,
        IComposerClearSession? composer = null, Func<byte[],Task>? composerReply = null)
    {
        IAudioSink? sink = null;
        IOpusDecoder? decoder = null;
        int id = 0, nextSequence = 0, frames = 0;
        int audioBusy = 0;
        using var composerWorker = composer != null && composerReply != null &&
            Interlocked.CompareExchange(ref composerWorkerActive, 1, 0) == 0
            ? new ComposerClearWorker(composer, composerReply,
                () => !stop.IsCancellationRequested && connected() && Volatile.Read(ref audioBusy) == 0,
                () => Volatile.Write(ref composerWorkerActive, 0), expectedEpoch)
            : null;
        void Cleanup()
        {
            sink?.Dispose();
            decoder?.Dispose();
            sink = null;
            decoder = null;
            Volatile.Write(ref audioBusy, 0);
        }

        try {
            while (!stop.IsCancellationRequested && connected()) {
                byte[] raw;
                using (var timeout = CancellationTokenSource.CreateLinkedTokenSource(stop)) {
                    timeout.CancelAfter(TimeSpan.FromSeconds(3));
                    try { raw = await reader.ReadAsync(timeout.Token); }
                    catch (OperationCanceledException) when (!stop.IsCancellationRequested) {
                        if (sink != null) { Cleanup(); await Reply(AudioPacket.Ack(4, id)); status("语音传输超时，请再次点击重试"); }
                        continue;
                    }
                    catch (ChannelClosedException) { break; }
                }
                if (raw.Length > 0 && raw[0] is 7 or ComposerTextWire.PacketType) {
                    composerWorker?.Enqueue(raw);
                    continue;
                }
                // Mic capture is an independent competing intent; discard an uncommitted snapshot.
                composerWorker?.Cancel();
                AudioPacket p = AudioPacket.Parse(raw);
                if (p.Type == 1) {
                    if (expectedEpoch.HasValue && p.Sequence != expectedEpoch.Value) continue;
                    if (sink != null) { await Reply(AudioPacket.Ack(4, p.Id)); continue; }
                    id = p.Id; nextSequence = 0; frames = 0;
                    Volatile.Write(ref audioBusy, 1);
                    try {
                        sink = openSink();
                        if (sink == null) { Cleanup(); await Reply(AudioPacket.Ack(4, id)); status("请先安装 VB-CABLE"); continue; }
                        decoder = OpusCodecFactory.CreateDecoder(48000, 1);
                    } catch { Cleanup(); await Reply(AudioPacket.Ack(4, id)); continue; }
                    await Reply(AudioPacket.Ack(1, id));
                    status("手机正在收音");
                    continue;
                }
                if (sink == null || decoder == null || p.Id != id) continue;
                try {
                    if (p.Type == 2) {
                        if (p.Sequence != nextSequence) throw new InvalidDataException("Missing audio packet");
                        foreach (var frame in p.Frames) {
                            var pcm = AudioPacket.Decode(decoder, frame);
                            sink.Write(pcm, pcm.Length);
                            frames++;
                        }
                        nextSequence++;
                    } else if (p.Type == 3) {
                        if (p.Sequence != nextSequence) throw new InvalidDataException("Missing last audio packet");
                        await sink.Drain(stop);
                        Cleanup();
                        await Reply(AudioPacket.Ack(3, id));
                        status($"语音已送达 · {frames} 帧，等待下次收音");
                    } else if (p.Type == 4) {
                        Cleanup();
                        status("本次收音已取消");
                    }
                } catch (Exception) when (!stop.IsCancellationRequested) {
                    Cleanup();
                    await Reply(AudioPacket.Ack(4, id));
                    status("音频传输失败，请再次点击重试");
                }
            }
        } finally {
            composerWorker?.Dispose();
            Cleanup();
        }
    }
}
