using System.Buffers.Binary;
using System.Threading.Channels;
using CodexMacro.Receiver;

if (!OperatingSystem.IsWindows()) throw new PlatformNotSupportedException();
// The real receiver handshake is driven with a deliberately lossy/duplicating return channel.
async Task VerifyHandshake()
{
    var replies = Channel.CreateUnbounded<byte[]>();
    var emitted = new List<byte[]>();
    var h = new AudioHandshake(123, 244);
    var hellos = 0;
    using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(10));
    Task Write(byte[] bytes, CancellationToken token) {
        token.ThrowIfCancellationRequested();
        emitted.Add(bytes.ToArray());
        if (bytes[0] == 0) {
            var probe = BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(5));
            var ack = bytes[..9];
            if (++hellos == 1) return Task.CompletedTask; // first READY reply lost
            var stale = ack.ToArray(); BinaryPrimitives.WriteInt32LittleEndian(stale.AsSpan(5), probe - 1);
            replies.Writer.TryWrite(stale); replies.Writer.TryWrite(ack); replies.Writer.TryWrite(ack.ToArray());
        }
        return Task.CompletedTask;
    }
    await h.NegotiateAsync(replies.Reader, Write, TimeSpan.FromMilliseconds(100), stop.Token);
    if (hellos != 2 || emitted.Count != 3 || emitted[^1][0] != 5 ||
        BinaryPrimitives.ReadInt32LittleEndian(emitted[^1].AsSpan(5)) != 1)
        throw new InvalidDataException("Dropped READY reply did not recover exactly once");
    Console.WriteLine("PASS dropped READY and duplicate/stale ACK: exactly one matching COMMIT");
    emitted.Clear();
    await h.NegotiateAsync(replies.Reader, Write, TimeSpan.FromMilliseconds(100), stop.Token);
    if (emitted.Count != 2 || emitted[^1][0] != 5 || BinaryPrimitives.ReadInt32LittleEndian(emitted[^1].AsSpan(5)) != 2)
        throw new InvalidDataException("Renewal accepted stale acknowledgement");
    Console.WriteLine("PASS renewal rejects previous ACK");
    var missing = Channel.CreateUnbounded<byte[]>();
    var sent = new List<byte[]>();
    bool refused = false;
    try { await new AudioHandshake(456, 244).NegotiateAsync(missing.Reader, (b, _) => { sent.Add(b); return Task.CompletedTask; }, TimeSpan.FromMilliseconds(100), stop.Token); }
    catch (IOException) { refused = true; }
    if (!refused || sent.Count != 2 || sent.Any(b => b[0] != 0)) throw new InvalidDataException("Receiver committed without phone ACK");
    Console.WriteLine("PASS absent ACK: no ready/COMMIT");
    var commitFail = Channel.CreateUnbounded<byte[]>();
    int attempted = 0; bool commitFailure = false;
    try {
        await new AudioHandshake(789, 244).NegotiateAsync(commitFail.Reader, (b, _) => {
            attempted++;
            if (b[0] == 5) throw new OperationCanceledException("injected COMMIT failure");
            commitFail.Writer.TryWrite(b[..9]); return Task.CompletedTask;
        }, TimeSpan.FromMilliseconds(100), stop.Token);
    } catch (OperationCanceledException) { commitFailure = true; }
    if (!commitFailure || attempted != 2) throw new InvalidDataException("COMMIT failure retried as ACK loss");
    Console.WriteLine("PASS COMMIT failure: no misleading HELLO retry");
}
await VerifyHandshake();
var trace = File.ReadAllLines(args.Single());
var tx = trace.Where(line => line.StartsWith("TX ")).Select(line => Convert.FromBase64String(line[3..])).ToList();
var packets = tx.Select(AudioPacket.Parse).ToArray();
if (packets.Length < 5 || packets[0].Type != 1 || packets[^1].Type != 3 ||
    packets.Any(p => p.Id != packets[0].Id) || packets[1..^1].Any(p => p.Type != 2))
    throw new InvalidDataException("Expected one complete Android session with at least three DATA packets");
int frames = packets.Sum(p => p.Frames.Count);
var id = packets[0].Id;
var epoch = packets[0].Sequence;
if (epoch <= 0) throw new InvalidDataException("START does not bind negotiated receiver epoch");
string Ack(byte type) => "RX " + Convert.ToBase64String(AudioPacket.Ack(type, id));
if (trace.Length != packets.Length + 2 || trace[1] != Ack(1) || trace[^1] != Ack(3))
    throw new InvalidDataException("Unexpected Android handshake");

async Task Replay(string scenario, IEnumerable<byte[]> input, string[] replies, int expectedFrames, bool drain, bool checkPrefix = false)
{
    var sink = new ProbeSink();
    var actual = new List<string>();
    var queue = Channel.CreateUnbounded<byte[]>();
    foreach (var bytes in input) await queue.Writer.WriteAsync(bytes);
    queue.Writer.Complete();
    using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
    await new BleReceiver(Console.WriteLine).ProcessAudio(queue.Reader, () => true, () => sink, value => {
        if (value[0] == 3 && !sink.Drained) throw new InvalidDataException("Early END acknowledgement");
        actual.Add("RX " + Convert.ToBase64String(value));
        return Task.CompletedTask;
    }, timeout.Token, epoch);
    if (!actual.SequenceEqual(replies) || sink.Frames != expectedFrames || sink.Drained != drain || !sink.Disposed)
        throw new InvalidDataException($"{scenario}: ACKs={string.Join(",", actual)}, frames={sink.Frames}, drain={sink.Drained}, disposed={sink.Disposed}");
    if (checkPrefix && (sink.PrefixMean < 2000 || sink.TailFrames < 4 || sink.PrefixMean < 4 * Math.Max(1, sink.TailMean)))
        throw new InvalidDataException($"Startup marker missing: prefix mean={sink.PrefixMean:F0}, tail mean={sink.TailMean:F0}, tail frames={sink.TailFrames}");
    if (checkPrefix) Console.WriteLine($"PASS leading PCM marker survives delayed START acknowledgement: prefix={sink.PrefixMean:F0}, tail={sink.TailMean:F0}");
    Console.WriteLine($"PASS {scenario}: {sink.Frames} PCM frames, {sink.Frames * 20} ms decoded, drained={sink.Drained}");
}

await Replay("complete", tx, [trace[1], trace[^1]], frames, true, checkPrefix: true);
await Replay("drop second DATA", tx.Where((_, i) => i != 2), [trace[1], Ack(4)], packets[1].Frames.Count, false);
await Replay("drop last DATA", tx.Where((_, i) => i != tx.Count - 2), [trace[1], Ack(4)], frames - packets[^2].Frames.Count, false);
await Replay("disconnect before END", tx.SkipLast(1), [trace[1]], frames, false);
var staleStart = tx[0].ToArray(); BinaryPrimitives.WriteInt32LittleEndian(staleStart.AsSpan(5), epoch + 1);
await Replay("stale epoch START ignored", new [] { staleStart }.Concat(tx), [trace[1], trace[^1]], frames, true);

sealed class ProbeSink : IAudioSink
{
    public int Frames { get; private set; }
    public bool Drained { get; private set; }
    public bool Disposed { get; private set; }
    private long prefixEnergy, tailEnergy;
    private int prefixSamples, tailSamples;
    public int TailFrames => tailSamples / 960;
    public double PrefixMean => prefixSamples == 0 ? 0 : (double)prefixEnergy / prefixSamples;
    public double TailMean => tailSamples == 0 ? 0 : (double)tailEnergy / tailSamples;
    public void Write(byte[] data, int count)
    {
        if (count != 1920 || data.Length != count || Drained || Disposed)
            throw new InvalidDataException("Expected 20 ms of 48 kHz mono PCM16 per Opus frame");
        // Prefix marker is the first 8 input frames; decoder look-ahead is
        // allowed, but the first 4 decoded frames must carry real energy.
        if (Frames < 4 || Frames >= 12) {
            for (int i = 0; i < count; i += 2) {
                int sample = BinaryPrimitives.ReadInt16LittleEndian(data.AsSpan(i, 2));
                if (Frames < 4) { prefixEnergy += Math.Abs(sample); prefixSamples++; }
                else { tailEnergy += Math.Abs(sample); tailSamples++; }
            }
        }
        Frames++;
    }
    public Task Drain(CancellationToken stop)
    {
        stop.ThrowIfCancellationRequested();
        if (Disposed || Drained) throw new InvalidOperationException();
        Drained = true;
        return Task.CompletedTask;
    }
    public void Dispose() => Disposed = true;
}
