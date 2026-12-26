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
        ComposerTextSessionSelfTest.Run();
        await CheckComposerTextRouting();
        await CheckComposerTextWorkerTimeout();
        await CheckComposerTextSupersession();
        await CheckTextOnlyLeaseInterop();
        await CheckTextOnlyReceiverRouting();
        await CheckMatchedUnicodeTextOnlySample();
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

    private static async Task CheckComposerTextRouting() {
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        const int epoch = 18;
        string draft = "base ";
        int mutations = 0;
        var text = new ComposerTextSession<string>(epoch, 120, () => draft, s => s,
            (_, expected, replacement, active, until) => {
                if (!active() || Environment.TickCount64 >= until || draft != expected)
                    return ComposerMutationResult.Blocked;
                if (draft != replacement) { draft = replacement; mutations++; }
                return ComposerMutationResult.Verified;
            }, () => Environment.TickCount64);
        var clear = new ComposerClearSession<string>(epoch, () => draft, string.IsNullOrEmpty,
            (_, _, _) => throw new Exception("Unexpected clear mutation"), () => Environment.TickCount64);
        var input = Channel.CreateUnbounded<byte[]>();
        var audioReply = Channel.CreateUnbounded<byte>();
        var textReply = Channel.CreateUnbounded<byte[]>();
        var receiver = new BleReceiver(_ => {});
        var sink = new SelfTestSink();
        byte[] T(byte op, int serial, int revision = 0, byte[]? suffix = null) =>
            ComposerTextWire.Packet(epoch, serial, revision, op, payload: suffix);
        var running = receiver.ProcessAudio(input.Reader, () => true, () => sink,
            packet => { audioReply.Writer.TryWrite(packet[0]); return Task.CompletedTask; }, deadline.Token, epoch,
            new ComposerActionSession(epoch, clear, text),
            packet => { textReply.Writer.TryWrite(packet); return Task.CompletedTask; });
        try {
            input.Writer.TryWrite(T(ComposerTextWire.Begin, 1));
            if (ComposerTextSessionSelfTest.Reply(await textReply.Reader.ReadAsync(deadline.Token)) != ComposerTextWire.Ready)
                throw new Exception("Text BEGIN did not reach shared worker");
            input.Writer.TryWrite(T(ComposerTextWire.Update, 1, 1, System.Text.Encoding.UTF8.GetBytes("speech")));
            if (ComposerTextSessionSelfTest.Reply(await textReply.Reader.ReadAsync(deadline.Token)) != ComposerTextWire.Applied ||
                draft != "base speech" || mutations != 1)
                throw new Exception("Text UPDATE did not reach shared worker exactly once");

            var start = new byte[9]; start[0] = 1;
            BinaryPrimitives.WriteInt32LittleEndian(start.AsSpan(1), 11);
            BinaryPrimitives.WriteInt32LittleEndian(start.AsSpan(5), epoch);
            input.Writer.TryWrite(start);
            if (await audioReply.Reader.ReadAsync(deadline.Token) != 1) throw new Exception("Native START unavailable");
            input.Writer.TryWrite(T(ComposerTextWire.Update, 1, 2, [65]));
            var end = new byte[9]; end[0] = 3;
            BinaryPrimitives.WriteInt32LittleEndian(end.AsSpan(1), 11);
            input.Writer.TryWrite(end);
            if (await audioReply.Reader.ReadAsync(deadline.Token) != 3 || !sink.Drained)
                throw new Exception("Native END unavailable");

            // Old owner was invalidated by native START. Its late packet cannot
            // replace a current draft; a fresh explicit begin can acquire it.
            input.Writer.TryWrite(T(ComposerTextWire.Update, 1, 2, [66]));
            input.Writer.TryWrite(T(ComposerTextWire.Begin, 2));
            if (ComposerTextSessionSelfTest.Reply(await textReply.Reader.ReadAsync(deadline.Token)) != ComposerTextWire.Ready ||
                draft != "base speech" || mutations != 1)
                throw new Exception("Native audio did not invalidate stale text authority");
            input.Writer.TryWrite(T(ComposerTextWire.Finish, 2));
            if (ComposerTextSessionSelfTest.Reply(await textReply.Reader.ReadAsync(deadline.Token)) != ComposerTextWire.Finished ||
                mutations != 1) throw new Exception("Fresh text finish attempted a mutation");
        } finally {
            input.Writer.TryComplete();
            await running.WaitAsync(deadline.Token);
            while (receiver.ComposerWorkerRunning) await Task.Delay(10, deadline.Token);
        }
        Console.WriteLine("PASS streaming text shared worker/native audio isolation");
    }

    private static async Task CheckComposerTextWorkerTimeout() {
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        const int epoch = 18;
        var replies = Channel.CreateUnbounded<byte[]>();
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var expired = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var done = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        int writes = 0;
        var text = new ComposerTextSession<string>(epoch, 120, () => "base", s => s,
            (_, _, _, current, until) => {
                entered.TrySetResult();
                // An external provider that takes longer than the worker deadline.
                // The production current/deadline guard must block its unissued write.
                while (current() && Environment.TickCount64 < until) Thread.Sleep(10);
                if (current() && Environment.TickCount64 < until) writes++;
                expired.TrySetResult();
                return ComposerMutationResult.Blocked;
            }, () => Environment.TickCount64);
        using var worker = new ComposerClearWorker(text, packet => {
            replies.Writer.TryWrite(packet); return Task.CompletedTask;
        }, () => true, () => done.TrySetResult());
        byte[] P(byte op, int session, int revision = 0, byte[]? value = null) =>
            ComposerTextWire.Packet(epoch, session, revision, op, payload: value);
        worker.Enqueue(P(ComposerTextWire.Begin, 1));
        if (ComposerTextSessionSelfTest.Reply(await replies.Reader.ReadAsync(deadline.Token)) != ComposerTextWire.Ready)
            throw new Exception("Expected text Ready");
        worker.Enqueue(P(ComposerTextWire.Update, 1, 1, [65]));
        await entered.Task.WaitAsync(deadline.Token);
        await expired.Task.WaitAsync(deadline.Token);
        // No acknowledgement for the expired update. A new explicit session can
        // acquire the editor; the worker must neither replay the old write nor
        // send an optimistic Applied response.
        worker.Enqueue(P(ComposerTextWire.Begin, 2));
        var reply = await replies.Reader.ReadAsync(deadline.Token);
        if (ComposerTextSessionSelfTest.Reply(reply) != ComposerTextWire.Ready ||
            BinaryPrimitives.ReadInt32LittleEndian(reply.AsSpan(7)) != 2 || writes != 0)
            throw new Exception("Expired text mutation survived or replied");
        worker.Dispose();
        await done.Task.WaitAsync(deadline.Token);
        Console.WriteLine("PASS streaming text worker deadline blocks unissued mutation and suppresses stale reply");
    }

    private static async Task CheckComposerTextSupersession() {
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        const int epoch = 23;
        var replies = Channel.CreateUnbounded<byte[]>();
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var done = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        string draft = "base ";
        int writes = 0;
        var text = new ComposerTextSession<string>(epoch, 120, () => draft, s => s,
            (_, expected, replacement, current, until) => {
                if (replacement.EndsWith("stale")) {
                    entered.TrySetResult();
                    while (current() && Environment.TickCount64 < until) Thread.Sleep(5);
                }
                if (!current() || Environment.TickCount64 >= until || draft != expected)
                    return ComposerMutationResult.Blocked;
                if (draft != replacement) { draft = replacement; writes++; }
                return ComposerMutationResult.Verified;
            }, () => Environment.TickCount64);
        using var worker = new ComposerClearWorker(text, packet => {
            replies.Writer.TryWrite(packet); return Task.CompletedTask;
        }, () => true, () => done.TrySetResult(), epoch);
        byte[] P(byte op, int serial, int rev = 0, string? suffix = null) =>
            ComposerTextWire.Packet(epoch, serial, rev, op, payload: suffix == null ? null : System.Text.Encoding.UTF8.GetBytes(suffix));
        async Task Expect(byte op, int serial) {
            var reply = await replies.Reader.ReadAsync(deadline.Token);
            if (ComposerTextSessionSelfTest.Reply(reply) != op || BinaryPrimitives.ReadInt32LittleEndian(reply.AsSpan(7)) != serial)
                throw new Exception("Unexpected supersession receipt");
        }
        worker.Enqueue(P(ComposerTextWire.Begin, 1)); await Expect(ComposerTextWire.Ready, 1);
        worker.Enqueue(P(ComposerTextWire.Update, 1, 1, "owned ")); await Expect(ComposerTextWire.Applied, 1);
        worker.Enqueue(P(ComposerTextWire.Update, 1, 2, "stale"));
        await entered.Task.WaitAsync(deadline.Token);
        worker.Enqueue(P(ComposerTextWire.Update, 1, 3, "queued stale"));
        worker.Enqueue(P(ComposerTextWire.Begin, 2)); // actual ingress revokes unissued queued and in-flight work
        worker.Enqueue(P(ComposerTextWire.Begin, 1)); // old replay cannot revoke new generation
        worker.Enqueue(P(ComposerTextWire.Update, 1, 4, "late stale"));
        await Expect(ComposerTextWire.Ready, 2);
        worker.Enqueue(P(ComposerTextWire.Update, 2, 1, "new")); await Expect(ComposerTextWire.Applied, 2);
        worker.Enqueue(P(ComposerTextWire.Cancel, 2, 1)); await Expect(ComposerTextWire.Cancelled, 2);
        if (draft != "base owned " || writes != 3) throw new Exception("Old owner or its queued work changed the fresh base");
        worker.Dispose();
        await done.Task.WaitAsync(deadline.Token);
        Console.WriteLine("PASS fresh text Begin revokes queued stale owner and preserves acknowledged draft");
    }

    private static async Task CheckTextOnlyLeaseInterop() {
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        const int epoch = 42, payload = 244;
        async Task<byte[]> Drive(bool nativeAudio, bool legacyPeer) {
            var replies = Channel.CreateUnbounded<byte[]>();
            var observed = new List<byte>();
            var handshake = new AudioHandshake(epoch, payload, nativeAudio);
            bool committed = false;
            try {
                await handshake.NegotiateAsync(replies.Reader, (bytes, token) => {
                    token.ThrowIfCancellationRequested();
                    observed.Add(bytes[0]);
                    if (bytes[0] == 0) {
                        int raw = BinaryPrimitives.ReadUInt16LittleEndian(bytes.AsSpan(9));
                        if (nativeAudio && raw != payload || !nativeAudio && raw != (payload | AudioHandshake.TextOnlyFlag))
                            throw new Exception("HELLO flag changed its wire encoding");
                        // This is the legacy Android 120..512 predicate, applied
                        // to the actual transmitted HELLO bytes. No ACK, no COMMIT.
                        bool valid = legacyPeer ? (raw is >= 120 and <= 512) :
                            ((raw & 0x7fff) is >= 120 and <= 512);
                        if (valid) replies.Writer.TryWrite(bytes[..9]);
                    }
                    return Task.CompletedTask;
                }, TimeSpan.FromMilliseconds(100), deadline.Token);
                committed = true;
            } catch (IOException) when (legacyPeer && !nativeAudio) {}
            if (committed == (legacyPeer && !nativeAudio))
                throw new Exception("Incompatible text-only lease committed or compatible lease rejected");
            return observed.ToArray();
        }
        if (!(await Drive(true, true)).SequenceEqual(new byte[] { 0, 5 }))
            throw new Exception("Legacy native audio changed");
        if (!(await Drive(true, false)).SequenceEqual(new byte[] { 0, 5 }))
            throw new Exception("New peer did not accept unflagged old-native encoding");
        if (!(await Drive(false, true)).SequenceEqual(new byte[] { 0, 0 }))
            throw new Exception("Legacy peer accepted text-only HELLO");
        if (!(await Drive(false, false)).SequenceEqual(new byte[] { 0, 5 }))
            throw new Exception("Text-only peer did not commit matching epoch");
        Console.WriteLine("PASS text-only HELLO wire interop: old peer never commits flagged lease; native unchanged");
    }

    private static async Task CheckTextOnlyReceiverRouting() {
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        const int epoch = 44;
        string draft = "base ";
        var text = new ComposerTextSession<string>(epoch, 120, () => draft, s => s,
            (_, expected, replacement, active, until) => {
                if (!active() || Environment.TickCount64 >= until || draft != expected) return ComposerMutationResult.Blocked;
                draft = replacement;
                return ComposerMutationResult.Verified;
            }, () => Environment.TickCount64);
        var clear = new ComposerClearSession<string>(epoch, () => draft, string.IsNullOrEmpty,
            (_, _, _) => throw new Exception("Unexpected clear"), () => Environment.TickCount64);
        var input = Channel.CreateUnbounded<byte[]>();
        var reply = Channel.CreateUnbounded<byte>();
        var textReply = Channel.CreateUnbounded<byte[]>();
        var receiver = new BleReceiver(_ => {});
        // Same routing with the text-only epoch's intentionally unavailable native sink.
        var running = receiver.ProcessAudio(input.Reader, () => true, () => null,
            packet => { reply.Writer.TryWrite(packet[0]); return Task.CompletedTask; }, deadline.Token, epoch,
            new ComposerActionSession(epoch, clear, text),
            packet => { textReply.Writer.TryWrite(packet); return Task.CompletedTask; });
        byte[] T(byte op, int serial, int revision = 0, byte[]? bytes = null) =>
            ComposerTextWire.Packet(epoch, serial, revision, op, payload: bytes);
        try {
            input.Writer.TryWrite(T(ComposerTextWire.Begin, 1));
            if (ComposerTextSessionSelfTest.Reply(await textReply.Reader.ReadAsync(deadline.Token)) != ComposerTextWire.Ready)
                throw new Exception("Text-only Begin blocked by absent sink");
            input.Writer.TryWrite(T(ComposerTextWire.Update, 1, 1, [65]));
            if (ComposerTextSessionSelfTest.Reply(await textReply.Reader.ReadAsync(deadline.Token)) != ComposerTextWire.Applied ||
                draft != "base A") throw new Exception("Text-only Update failed");
            input.Writer.TryWrite(T(ComposerTextWire.Cancel, 1, 1));
            if (ComposerTextSessionSelfTest.Reply(await textReply.Reader.ReadAsync(deadline.Token)) != ComposerTextWire.Cancelled ||
                draft != "base ") throw new Exception("Text-only cancel failed");
            // Even a spurious native START never receives READY when no audio
            // sink is available. It must not affect the text already in editor.
            var start = new byte[9]; start[0] = 1;
            BinaryPrimitives.WriteInt32LittleEndian(start.AsSpan(1), 11);
            BinaryPrimitives.WriteInt32LittleEndian(start.AsSpan(5), epoch);
            input.Writer.TryWrite(start);
            if (await reply.Reader.ReadAsync(deadline.Token) != 4 || draft != "base ")
                throw new Exception("Text-only lease gave native READY");
        } finally {
            input.Writer.TryComplete();
            await running.WaitAsync(deadline.Token);
            while (receiver.ComposerWorkerRunning) await Task.Delay(10, deadline.Token);
        }
        Console.WriteLine("PASS text-only receiver routes/cancels text without a virtual audio sink; rejects native START");
    }


    // Identical fixed transcript for the transport comparison. This exercises the
    // production ProcessAudio dispatch and ComposerTextSession, not the actual
    // Bluetooth link, ASR, or Windows UIA provider. An in-memory editor is used.
    private static async Task CheckMatchedUnicodeTextOnlySample() {
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(30));
        const int epoch = 45, rounds = 30;
        const string basis = "protected draft: ";
        const string sample = "你好，Codex Macro, Git 123。";
        string draft = basis;
        int writes = 0, audioAttempts = 0;
        var latencies = new List<double>();
        var text = new ComposerTextSession<string>(epoch, 120, () => draft, s => s,
            (_, expected, replacement, active, until) => {
                if (!active() || Environment.TickCount64 >= until || draft != expected)
                    return ComposerMutationResult.Blocked;
                if (draft != replacement) { draft = replacement; writes++; }
                return ComposerMutationResult.Verified;
            }, () => Environment.TickCount64);
        var clear = new ComposerClearSession<string>(epoch, () => draft, string.IsNullOrEmpty,
            (_, _, _) => throw new Exception("Unexpected clear"), () => Environment.TickCount64);
        var input = Channel.CreateUnbounded<byte[]>();
        var replies = Channel.CreateUnbounded<byte[]>();
        var receiver = new BleReceiver(_ => {});
        var running = receiver.ProcessAudio(input.Reader, () => true, () => { audioAttempts++; return null; },
            _ => throw new Exception("Unexpected audio acknowledgement"), deadline.Token, epoch,
            new ComposerActionSession(epoch, clear, text),
            p => { replies.Writer.TryWrite(p); return Task.CompletedTask; });
        byte[] Packet(byte op, int serial, int rev = 0, byte[]? payload = null, int index = 0, int count = 1) =>
            ComposerTextWire.Packet(epoch, serial, rev, op, index, count, payload);
        async Task Expect(byte op, int serial) {
            var p = await replies.Reader.ReadAsync(deadline.Token);
            if (ComposerTextSessionSelfTest.Reply(p) != op ||
                BinaryPrimitives.ReadInt32LittleEndian(p.AsSpan(7)) != serial)
                throw new Exception("Matched sample: unexpected acknowledgement");
        }
        void Need(bool ok, string what) { if (!ok) throw new Exception("Matched sample: " + what); }
        async Task Update(int serial, int rev, string suffix, bool fragmented = false) {
            var bytes = System.Text.Encoding.UTF8.GetBytes(suffix);
            var started = System.Diagnostics.Stopwatch.GetTimestamp();
            if (fragmented) {
                input.Writer.TryWrite(Packet(ComposerTextWire.Update, serial, rev, bytes[..2], 0, 2));
                input.Writer.TryWrite(Packet(ComposerTextWire.Update, serial, rev, bytes[2..], 1, 2));
            } else input.Writer.TryWrite(Packet(ComposerTextWire.Update, serial, rev, bytes));
            await Expect(ComposerTextWire.Applied, serial);
            latencies.Add(System.Diagnostics.Stopwatch.GetElapsedTime(started).TotalMilliseconds);
            Need(draft == basis + suffix, "exact Unicode suffix");
        }

        try {
            for (int i = 1; i <= rounds; ++i) {
                draft = basis; // explicit fixture reset between independent sessions
                int before = writes;
                input.Writer.TryWrite(Packet(ComposerTextWire.Begin, i));
                await Expect(ComposerTextWire.Ready, i);
                await Update(i, 1, "你好，Codex", true);
                await Update(i, 2, "你好，Codex Maker, Git 12");
                await Update(i, 3, sample);
                await Update(i, 4, sample); // duplicate content, new revision, no provider write
                Need(writes == before + 3, "identical revision mutated editor");
                if (i % 3 == 0) {
                    draft += " user edit";
                    input.Writer.TryWrite(Packet(ComposerTextWire.Cancel, i, 4));
                    await Expect(ComposerTextWire.Blocked, i);
                    Need(draft == basis + sample + " user edit" && writes == before + 3, "user edit preservation");
                } else if (i % 3 == 1) {
                    input.Writer.TryWrite(Packet(ComposerTextWire.Finish, i, 4));
                    await Expect(ComposerTextWire.Finished, i);
                    Need(draft == basis + sample && writes == before + 3, "Finish must not mutate");
                } else {
                    input.Writer.TryWrite(Packet(ComposerTextWire.Cancel, i, 4));
                    await Expect(ComposerTextWire.Cancelled, i);
                    Need(draft == basis && writes == before + 4, "Cancel must restore protected draft");
                }
                input.Writer.TryWrite(Packet(ComposerTextWire.Update, i, 5, [65]));
                // Late updates must not acquire authority after session termination;
                // the next explicit BEGIN is the synchronization point.
            }
            input.Writer.TryWrite(Packet(ComposerTextWire.Begin, rounds + 1));
            await Expect(ComposerTextWire.Ready, rounds + 1);
            Need(draft == basis + sample + " user edit", "stale update after termination");
            input.Writer.TryWrite(Packet(ComposerTextWire.Finish, rounds + 1));
            await Expect(ComposerTextWire.Finished, rounds + 1);
            Need(audioAttempts == 0 && writes == 100, "no virtual audio or unexpected writes");
        } finally {
            input.Writer.TryComplete();
            await running.WaitAsync(deadline.Token);
            while (receiver.ComposerWorkerRunning) await Task.Delay(10, deadline.Token);
        }
        latencies.Sort();
        double P(double fraction) => latencies[(int)Math.Ceiling(latencies.Count * fraction) - 1];
        Console.WriteLine(FormattableString.Invariant($"PASS matched Unicode text-only receiver: rounds={rounds} updates={latencies.Count} verified_writes={writes} finish=10 cancel=10 protected_edit=10 audio_attempts={audioAttempts} in_process_ack_p50_ms={P(.50):F3} p95_ms={P(.95):F3} max_ms={latencies[^1]:F3}; synthetic transport/editor only"));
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
