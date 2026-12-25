using System.Buffers.Binary;
using System.Threading.Channels;

namespace CodexMacro.Receiver;

// A fixed optional action on the already bonded audio session. No arbitrary command,
// keyboard input, text payload or replay; only a fresh matching request can mutate.
internal interface IComposerClearSession { byte[]? Receive(byte[] bytes, Func<bool> current); void Cancel(); }

internal sealed class ComposerClearSession<T>(int epoch, Func<T?> capture, Func<T,bool> empty,
    Func<T,Func<bool>,long,byte> clear, Func<long> now) : IComposerClearSession where T : class
{
    private int highest;
    private (int Serial, long Deadline, T Target)? pending;
    internal static byte[] Capability(int epoch) {
        var bytes = new byte[5]; bytes[0] = 6;
        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(1), epoch);
        return bytes;
    }
    internal static byte[] Packet(int epoch, int serial, byte stage) {
        var bytes = new byte[10]; bytes[0] = 7;
        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(1), epoch);
        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(5), serial);
        bytes[9] = stage;
        return bytes;
    }
    public byte[]? Receive(byte[] bytes, Func<bool> current) {
        if (bytes.Length != 10 || bytes[0] != 7 || BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(1)) != epoch ||
            !current()) { pending = null; return null; }
        int serial = BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(5));
        if (serial <= 0) return null;
        byte[] Result(byte stage) => Packet(epoch, serial, stage);
        if (bytes[9] == 1) {
            if (serial <= highest) return null;
            // Supersede any uncommitted earlier intent, even if its UI snapshot still exists.
            highest = serial; pending = null;
            long deadline = now() + 1_500;
            T? target = capture();
            if (target == null || now() >= deadline || !current()) return Result(5);
            if (empty(target)) return Result(6);
            pending = (serial, deadline, target);
            return Result(2);
        }
        if (bytes[9] != 3 || pending is not { } item || item.Serial != serial) return null;
        pending = null; // Consume before any provider call, never retry an ambiguous mutation.
        if (now() >= item.Deadline || !current()) return Result(5);
        return Result(clear(item.Target, current, item.Deadline));
    }
    public void Cancel() => pending = null;
}

// UI Automation provider calls may block. Keep them off the audio reader and
// allow only one bounded serial worker per receiver, even across reconnection.
// Cancellation invalidates unissued work; an already-issued provider call
// cannot be forcibly interrupted or retried.
internal sealed class ComposerClearWorker : IDisposable
{
    private readonly record struct Work(byte[] Bytes, long Generation, long Deadline);
    private readonly Channel<Work> queue = Channel.CreateBounded<Work>(new BoundedChannelOptions(ComposerTextWire.MaxChunks) {
        SingleReader = true, SingleWriter = true, FullMode = BoundedChannelFullMode.Wait
    });
    private long generation;
    private int disposed;
    private int highestTextBegin; // Single ATT reader owns ingress.
    private readonly Func<bool> connected;
    private readonly int? textEpoch;

    internal ComposerClearWorker(IComposerClearSession composer, Func<byte[],Task> reply,
        Func<bool> connected, Action completed, int? textEpoch = null) {
        this.connected = connected;
        this.textEpoch = textEpoch;
        _ = Task.Run(async () => {
            long ownerGeneration = -1;
            try {
                await foreach (var item in queue.Reader.ReadAllAsync()) {
                    // A cancellation between Ready and Commit invalidates the
                    // stored target even when no queued item existed at cancellation.
                    if (item.Generation != ownerGeneration) {
                        composer.Cancel();
                        ownerGeneration = item.Generation;
                    }
                    bool Current() => Volatile.Read(ref disposed) == 0 &&
                        Volatile.Read(ref generation) == item.Generation &&
                        Environment.TickCount64 < item.Deadline && connected();
                    try {
                        if (!Current()) { composer.Cancel(); continue; }
                        var response = composer.Receive(item.Bytes, Current);
                        if (response != null && Current()) await reply(response);
                    } catch { composer.Cancel(); } // Optional action, never jeopardize or log audio/draft.
                }
            } finally { composer.Cancel(); completed(); }
        });
    }
    internal void Enqueue(byte[] bytes) {
        if (Volatile.Read(ref disposed) != 0 || !connected()) return;
        if (textEpoch is int epoch && bytes.Length > 0 && bytes[0] == ComposerTextWire.PacketType) {
            if (ComposerTextWire.ReadHeader(bytes, epoch) is not { } packet) return;
            if (packet.Op == ComposerTextWire.Begin) {
                if (!ComposerTextWire.ValidRequest(packet, bytes.Length, 120) ||
                    packet.Session <= highestTextBegin) return;
                highestTextBegin = packet.Session;
                Cancel(); // Fresh explicit Begin revokes older queued work before any new capture.
            } else if (packet.Session != highestTextBegin) return;
        }
        if (!queue.Writer.TryWrite(new Work(bytes, Volatile.Read(ref generation), Environment.TickCount64 + 1_500)))
            Cancel(); // A complete text revision may span many packets; overflow invalidates, never drops a prefix silently.
    }
    internal void Cancel() => Interlocked.Increment(ref generation);
    public void Dispose() {
        Volatile.Write(ref disposed, 1);
        Cancel();
        queue.Writer.TryComplete(); // Never wait for a stuck external UIA provider.
    }
}
