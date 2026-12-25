using System.Buffers.Binary;
using System.Threading.Channels;
using Concentus;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.GenericAttributeProfile;
using Windows.Devices.Enumeration;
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
    private static readonly Guid AudioService = new("9e6d01b0-b42b-47f4-b688-214b513a1000");
    private static readonly Guid AudioNotify = new("9e6d01b0-b42b-47f4-b688-214b513a1001");
    private static readonly Guid AudioCommand = new("9e6d01b0-b42b-47f4-b688-214b513a1002");

    public async Task Run(CancellationToken stop)
    {
        while (!stop.IsCancellationRequested) {
            try {
                if (!WaveSink.CableAvailable()) {
                    status("等待安装虚拟麦克风");
                    await Task.Delay(2500, stop);
                    continue;
                }
                status("等待已配对的 CodexMacro 手机");
                var devices = await DeviceInformation.FindAllAsync(BluetoothLEDevice.GetDeviceSelectorFromPairingState(true));
                var matches = new List<(BluetoothLEDevice Device, GattDeviceService Service)>();
                try {
                    foreach (var info in devices) {
                        if (stop.IsCancellationRequested) break;
                        var device = await BluetoothLEDevice.FromIdAsync(info.Id);
                        if (device == null) continue;
                        bool keep = false;
                        try {
                            if (device.ConnectionStatus != BluetoothConnectionStatus.Connected) continue;
                            var services = await device.GetGattServicesForUuidAsync(AudioService, BluetoothCacheMode.Uncached);
                            if (services.Status != GattCommunicationStatus.Success || services.Services.Count == 0) continue;
                            matches.Add((device, services.Services[0]));
                            foreach (var extra in services.Services.Skip(1)) extra.Dispose();
                            keep = true;
                        } catch { /* another connected BLE device is not necessarily CodexMacro */ }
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

    private async Task Receive(BluetoothLEDevice device, GattDeviceService service, CancellationToken stop)
    {
        var notify = await service.GetCharacteristicsForUuidAsync(AudioNotify, BluetoothCacheMode.Uncached);
        var command = await service.GetCharacteristicsForUuidAsync(AudioCommand, BluetoothCacheMode.Uncached);
        if (notify.Status != GattCommunicationStatus.Success || notify.Characteristics.Count != 1 ||
            command.Status != GattCommunicationStatus.Success || command.Characteristics.Count != 1) throw new IOException("Audio characteristic unavailable");
        var data = notify.Characteristics[0];
        var ack = command.Characteristics[0];
        var queue = Channel.CreateBounded<byte[]>(new BoundedChannelOptions(64) { SingleReader = true, FullMode = BoundedChannelFullMode.Wait });

        void OnValue(GattCharacteristic _, GattValueChangedEventArgs args)
        {
            try {
                using var reader = DataReader.FromBuffer(args.CharacteristicValue);
                if (reader.UnconsumedBufferLength is < 9 or > 512) throw new InvalidDataException("Unexpected BLE audio packet");
                var bytes = new byte[(int)reader.UnconsumedBufferLength];
                reader.ReadBytes(bytes);
                if (!queue.Writer.TryWrite(bytes)) queue.Writer.TryComplete(new IOException("Receiver queue full"));
            } catch (Exception ex) { queue.Writer.TryComplete(ex); }
        }

        void OnDisconnect(BluetoothLEDevice sender, object args)
        {
            if (sender.ConnectionStatus != BluetoothConnectionStatus.Connected) queue.Writer.TryComplete();
        }

        async Task Reply(byte[] value)
        {
            using var writer = new DataWriter();
            writer.WriteBytes(value);
            var result = await ack.WriteValueAsync(writer.DetachBuffer(), GattWriteOption.WriteWithResponse);
            if (result != GattCommunicationStatus.Success) throw new IOException("Bluetooth acknowledgement failed");
        }

        data.ValueChanged += OnValue;
        device.ConnectionStatusChanged += OnDisconnect;
        try {
            var subscribed = await data.WriteClientCharacteristicConfigurationDescriptorAsync(GattClientCharacteristicConfigurationDescriptorValue.Notify);
            if (subscribed != GattCommunicationStatus.Success) throw new IOException("Cannot subscribe");
            int payload = Math.Min(512, Math.Max(0, service.Session.MaxPduSize - 3));
            if (payload < 120) { status("蓝牙协商包长不足，暂不启用手机麦克风"); return; }
            var ready = new byte[7];
            BinaryPrimitives.WriteUInt16LittleEndian(ready.AsSpan(5), (ushort)payload);
            await Reply(ready);
            status("已连接 " + device.Name + " · 长按手机麦克风说话");
            await ProcessAudio(queue.Reader, () => device.ConnectionStatus == BluetoothConnectionStatus.Connected,
                WaveSink.Open, Reply, stop);
        } finally {
            data.ValueChanged -= OnValue;
            device.ConnectionStatusChanged -= OnDisconnect;
            try { await data.WriteClientCharacteristicConfigurationDescriptorAsync(GattClientCharacteristicConfigurationDescriptorValue.None); } catch { }
        }
    }

    internal async Task ProcessAudio(ChannelReader<byte[]> reader, Func<bool> connected,
        Func<IAudioSink?> openSink, Func<byte[], Task> Reply, CancellationToken stop)
    {
        IAudioSink? sink = null;
        IOpusDecoder? decoder = null;
        int id = 0, nextSequence = 0, frames = 0;
        void Cleanup()
        {
            sink?.Dispose();
            decoder?.Dispose();
            sink = null;
            decoder = null;
        }

        try {
            while (!stop.IsCancellationRequested && connected()) {
                byte[] raw;
                using (var timeout = CancellationTokenSource.CreateLinkedTokenSource(stop)) {
                    timeout.CancelAfter(TimeSpan.FromSeconds(3));
                    try { raw = await reader.ReadAsync(timeout.Token); }
                    catch (OperationCanceledException) when (!stop.IsCancellationRequested) {
                        if (sink != null) { Cleanup(); await Reply(AudioPacket.Ack(4, id)); status("语音传输超时，请松开重试"); }
                        continue;
                    }
                    catch (ChannelClosedException) { break; }
                }
                AudioPacket p = AudioPacket.Parse(raw);
                if (p.Type == 1) {
                    if (sink != null) { await Reply(AudioPacket.Ack(4, p.Id)); continue; }
                    id = p.Id; nextSequence = 0; frames = 0;
                    try {
                        sink = openSink();
                        if (sink == null) { await Reply(AudioPacket.Ack(4, id)); status("请先安装 VB-CABLE"); continue; }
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
                    status("音频传输失败，请松开重试");
                }
            }
        } finally {
            Cleanup();
        }
    }
}
