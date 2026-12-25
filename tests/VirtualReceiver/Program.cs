using System.Threading.Channels;
using CodexMacro.Receiver;

if (!OperatingSystem.IsWindows()) throw new PlatformNotSupportedException();
var trace = File.ReadAllLines(args.Single());
var tx = trace.Where(line => line.StartsWith("TX ")).Select(line => Convert.FromBase64String(line[3..])).ToList();
var packets = tx.Select(AudioPacket.Parse).ToArray();
if (packets.Length < 5 || packets[0].Type != 1 || packets[^1].Type != 3 ||
    packets.Any(p => p.Id != packets[0].Id) || packets[1..^1].Any(p => p.Type != 2))
    throw new InvalidDataException("Expected one complete Android session with at least three DATA packets");
int frames = packets.Sum(p => p.Frames.Count);
var id = packets[0].Id;
string Ack(byte type) => "RX " + Convert.ToBase64String(AudioPacket.Ack(type, id));
if (trace.Length != packets.Length + 2 || trace[1] != Ack(1) || trace[^1] != Ack(3))
    throw new InvalidDataException("Unexpected Android handshake");

async Task Replay(string scenario, IEnumerable<byte[]> input, string[] replies, int expectedFrames, bool drain)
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
    }, timeout.Token);
    if (!actual.SequenceEqual(replies) || sink.Frames != expectedFrames || sink.Drained != drain || !sink.Disposed)
        throw new InvalidDataException($"{scenario}: ACKs={string.Join(",", actual)}, frames={sink.Frames}, drain={sink.Drained}, disposed={sink.Disposed}");
    Console.WriteLine($"PASS {scenario}: {sink.Frames} PCM frames, {sink.Frames * 20} ms decoded, drained={sink.Drained}");
}

await Replay("complete", tx, [trace[1], trace[^1]], frames, true);
await Replay("drop second DATA", tx.Where((_, i) => i != 2), [trace[1], Ack(4)], packets[1].Frames.Count, false);
await Replay("drop last DATA", tx.Where((_, i) => i != tx.Count - 2), [trace[1], Ack(4)], frames - packets[^2].Frames.Count, false);
await Replay("disconnect before END", tx.SkipLast(1), [trace[1]], frames, false);

sealed class ProbeSink : IAudioSink
{
    public int Frames { get; private set; }
    public bool Drained { get; private set; }
    public bool Disposed { get; private set; }
    public void Write(byte[] data, int count)
    {
        if (count != 1920 || data.Length != count || Drained || Disposed)
            throw new InvalidDataException("Expected 20 ms of 48 kHz mono PCM16 per Opus frame");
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
