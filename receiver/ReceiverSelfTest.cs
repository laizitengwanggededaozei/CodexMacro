using System.Buffers.Binary;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Threading.Channels;
using Concentus;

namespace CodexMacro.Receiver;

internal static class ReceiverSelfTest
{
    internal static async Task Run()
    {
        var packet = new byte[] { 2, 7, 0, 0, 0, 3, 0, 0, 0, 3, 0, 0xf8, 0xff, 0xfe };
        var parsed = AudioPacket.Parse(packet);
        if (parsed.Type != 2 || parsed.Id != 7 || parsed.Sequence != 3 || parsed.Frames.Count != 1) throw new Exception("Packet framing");
        using var decoder = OpusCodecFactory.CreateDecoder(48000, 1);
        // Known Opus silence packet: decode only, no tones or device access.
        if (AudioPacket.Decode(decoder, parsed.Frames[0]).Length != 1920) throw new Exception("Opus decode");
        var ack = AudioPacket.Ack(3, -17);
        if (ack[0] != 3 || BinaryPrimitives.ReadInt32LittleEndian(ack.AsSpan(1)) != -17) throw new Exception("Acknowledgement");
        try { AudioPacket.Parse(packet[..^1]); throw new Exception("Truncated packet accepted"); }
        catch (InvalidDataException) { }
        CheckCablePackage();
        ComposerTargetSelfTest.Run();
        await CheckComposerProtocol();
    }

    private static async Task CheckComposerProtocol() {
        long now = 0;
        bool current = true;
        int writes = 0;
        string value = "sentinel";
        var session = new ComposerClearSession<string>(18, () => value, string.IsNullOrEmpty,
            (sample, active, deadline) => {
                if (!active() || now >= deadline || value != sample) return 5;
                writes++; value = ""; return 4;
            }, () => now);
        byte[] P(int serial, byte stage, int epoch = 18) => ComposerClearSession<string>.Packet(epoch, serial, stage);
        void Need(bool condition, string reason) { if (!condition) throw new Exception("Clear protocol: " + reason); }
        Need(session.Receive(P(1,3), () => current) == null, "commit before request");
        Need(session.Receive(P(1,1,17), () => current) == null, "stale epoch");
        Need(session.Receive(P(1,1), () => current)?[9] == 2, "fresh ready");
        Need(session.Receive(P(1,1), () => current) == null, "duplicate request");
        value = "edited";
        Need(session.Receive(P(1,3), () => current)?[9] == 5 && writes == 0, "changed draft");
        Need(session.Receive(P(1,3), () => current) == null, "duplicate commit");
        Need(session.Receive(P(2,1), () => current)?[9] == 2, "ready for timeout");
        now = 1501;
        Need(session.Receive(P(2,3), () => current)?[9] == 5 && writes == 0, "expiry");
        Need(session.Receive(P(3,1), () => current)?[9] == 2, "ready for disconnect");
        current = false;
        Need(session.Receive(P(3,3), () => current) == null && writes == 0, "disconnect");
        current = true;
        Need(session.Receive(P(3,3), () => current) == null, "disconnected work cannot resume");
        Need(session.Receive(P(4,1), () => current)?[9] == 2, "ready for competing action");
        session.Cancel();
        Need(session.Receive(P(4,3), () => current) == null, "cancel");
        // Exercise the exact production receiver dispatch loop; no real desktop/driver.
        var queue = Channel.CreateUnbounded<byte[]>();
        var replies = Channel.CreateUnbounded<byte>();
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var receiver = new BleReceiver(_ => {});
        Task running = receiver.ProcessAudio(queue.Reader, () => current, () => throw new Exception("No audio side effect"),
            _ => throw new Exception("No audio acknowledgement"), timeout.Token, 18, session,
            packet => { replies.Writer.TryWrite(packet[9]); return Task.CompletedTask; });
        queue.Writer.TryWrite(P(5,1));
        Need(await replies.Reader.ReadAsync(timeout.Token) == 2, "production ready");
        queue.Writer.TryWrite(P(5,3));
        Need(await replies.Reader.ReadAsync(timeout.Token) == 4 && writes == 1 && value == "", "production once");
        queue.Writer.TryWrite(P(5,3));
        queue.Writer.TryWrite(P(6,1));
        Need(await replies.Reader.ReadAsync(timeout.Token) == 6 && writes == 1, "duplicate denied and empty");
        queue.Writer.Complete();
        await running;
        await CheckComposerAudioIsolation();
        await CheckComposerWorkerCancellation();
    }

    private static async Task CheckComposerAudioIsolation() {
        using var release = new ManualResetEventSlim(false);
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var completed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        int mutations = 0;
        // Deliberately block capture, just as a stuck cross-process UIA provider could.
        var slow = new ComposerClearSession<string>(18, () => {
            entered.TrySetResult();
            try { release.Wait(8000); return "plain"; } finally { completed.TrySetResult(); }
        }, string.IsNullOrEmpty, (_, _, _) => { Interlocked.Increment(ref mutations); return 4; },
            () => Environment.TickCount64);
        var input = Channel.CreateUnbounded<byte[]>();
        var audioAcks = Channel.CreateUnbounded<byte>();
        var composerAcks = Channel.CreateUnbounded<byte>();
        // Only audio ACK should occur while UIA is blocked, even on teardown/reconnect.
        var receiver = new BleReceiver(_ => {});
        var sink = new SelfTestSink();
        var running = receiver.ProcessAudio(input.Reader, () => true, () => sink,
            packet => { audioAcks.Writer.TryWrite(packet[0]); return Task.CompletedTask; }, deadline.Token, 18, slow,
            packet => { composerAcks.Writer.TryWrite(packet[9]); return Task.CompletedTask; });
        try {
            input.Writer.TryWrite(ComposerClearSession<string>.Packet(18,1,1));
            await entered.Task.WaitAsync(deadline.Token);
            var start = new byte[9]; start[0] = 1;
            BinaryPrimitives.WriteInt32LittleEndian(start.AsSpan(1), 11);
            BinaryPrimitives.WriteInt32LittleEndian(start.AsSpan(5), 18);
            input.Writer.TryWrite(start);
            if (await audioAcks.Reader.ReadAsync(deadline.Token) != 1 || completed.Task.IsCompleted)
                throw new Exception("Audio START queued behind UIA");
            var end = new byte[9]; end[0] = 3;
            BinaryPrimitives.WriteInt32LittleEndian(end.AsSpan(1), 11);
            input.Writer.TryWrite(end);
            if (await audioAcks.Reader.ReadAsync(deadline.Token) != 3 || !sink.Drained || completed.Task.IsCompleted)
                throw new Exception("Audio END queued behind UIA");
            input.Writer.Complete();
            await running.WaitAsync(deadline.Token);
            if (completed.Task.IsCompleted) throw new Exception("Audio teardown waited behind UIA");
            // A reconnect cannot start another worker while the old provider is stuck.
            var second = Channel.CreateUnbounded<byte[]>();
            second.Writer.TryWrite(ComposerClearSession<string>.Packet(18,2,1));
            second.Writer.Complete();
            int secondCaptures = 0;
            var another = new ComposerClearSession<string>(18, () => { secondCaptures++; return "plain"; },
                string.IsNullOrEmpty, (_, _, _) => 4, () => Environment.TickCount64);
            await receiver.ProcessAudio(second.Reader, () => true, () => throw new Exception("No audio"),
                _ => throw new Exception("No ack"), deadline.Token, 18, another,
                _ => throw new Exception("Unexpected composer reply"));
            if (secondCaptures != 0) throw new Exception("Second UIA worker started");
        } finally {
            release.Set();
            await completed.Task.WaitAsync(deadline.Token);
            while (receiver.ComposerWorkerRunning) await Task.Delay(10, deadline.Token);
        }
        if (mutations != 0 || composerAcks.Reader.TryRead(out _)) throw new Exception("Canceled UIA mutated or acknowledged");
    }

    private static async Task CheckComposerWorkerCancellation() {
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var replies = Channel.CreateUnbounded<byte[]>();
        var done = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        int mutations = 0;
        var session = new ComposerClearSession<string>(18, () => "plain", string.IsNullOrEmpty,
            (_, _, _) => { mutations++; return 4; }, () => Environment.TickCount64);
        byte[] P(int serial, byte stage) => ComposerClearSession<string>.Packet(18, serial, stage);
        using var worker = new ComposerClearWorker(session,
            reply => { replies.Writer.TryWrite(reply); return Task.CompletedTask; }, () => true, () => done.TrySetResult());
        worker.Enqueue(P(1,1));
        if ((await replies.Reader.ReadAsync(deadline.Token))[9] != 2) throw new Exception("Expected Ready");
        worker.Cancel(); // competing PTT after Ready, no queued work at time of cancellation
        worker.Enqueue(P(1,3)); // stale commit must not use old captured target
        worker.Enqueue(P(2,1));
        if (!(await replies.Reader.ReadAsync(deadline.Token)).SequenceEqual(P(2,2)) || mutations != 0)
            throw new Exception("Canceled snapshot survived competing action");
        worker.Enqueue(P(2,3));
        if (!(await replies.Reader.ReadAsync(deadline.Token)).SequenceEqual(P(2,4)) || mutations != 1)
            throw new Exception("Fresh action did not commit once");
        worker.Dispose();
        await done.Task.WaitAsync(deadline.Token);
    }

    private sealed class SelfTestSink : IAudioSink {
        internal bool Drained;
        public void Write(byte[] bytes, int count) { }
        public Task Drain(CancellationToken stop) { Drained = true; return Task.CompletedTask; }
        public void Dispose() { }
    }

    private static void CheckCablePackage()
    {
        var bytes = new byte[] { 1, 2, 3 };
        CableInstaller.VerifyHash(bytes, Convert.ToHexString(SHA256.HashData(bytes)));
        Reject(() => CableInstaller.VerifyHash(new byte[] { 1, 2, 4 }, Convert.ToHexString(SHA256.HashData(bytes))));

        var directory = Directory.CreateTempSubdirectory("CodexMacro-CableSelfTest-").FullName;
        try
        {
            // No network, elevation, drivers, or executable code.
            CableInstaller.Extract(MakeZip(CableInstaller.SetupName, "readme.txt"), directory);
            if (!File.Exists(Path.Combine(directory, CableInstaller.SetupName)) ||
                !File.Exists(Path.Combine(directory, "readme.txt"))) throw new Exception("Flat package extraction");
            foreach (string path in new[] { "../evil", "sub/evil", @"sub\evil", "C:evil", "readme.txt:stream", "readme.txt.", "/root", "README.TXT" })
                Reject(() => CableInstaller.Extract(MakeZip(CableInstaller.SetupName, "readme.txt", path), directory));
            Reject(() => CableInstaller.Extract(MakeZip("readme.txt"), directory));
        }
        finally { Directory.Delete(directory, true); }
    }

    private static byte[] MakeZip(params string[] names)
    {
        using var stream = new MemoryStream();
        using (var archive = new ZipArchive(stream, ZipArchiveMode.Create, leaveOpen: true)) {
            foreach (string name in names) {
                var entry = archive.CreateEntry(name);
                using var output = entry.Open();
                output.WriteByte(42);
            }
        }
        return stream.ToArray();
    }

    private static void Reject(Action action)
    {
        try { action(); throw new Exception("Untrusted package accepted"); }
        catch (InvalidDataException) { }
    }
}
