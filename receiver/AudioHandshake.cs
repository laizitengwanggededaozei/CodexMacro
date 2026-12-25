using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Threading.Channels;

namespace CodexMacro.Receiver;

/// Same HELLO/ACK/COMMIT encoding as Android, with a fresh process/session identity.
/// A successful ATT write alone is not audio readiness. One writer serializes GATT operations.
internal sealed class AudioHandshake(int epoch, int payload, bool nativeAudio = true)
{
    private int sequence;
    internal int Epoch => epoch;
    internal bool NativeAudio => nativeAudio;
    internal const ushort TextOnlyFlag = 0x8000;
    internal static int NewEpoch() => RandomNumberGenerator.GetInt32(1, int.MaxValue);
    internal async Task NegotiateAsync(ChannelReader<byte[]> acknowledgements, Func<byte[], CancellationToken, Task> write,
        TimeSpan timeout, CancellationToken stop)
    {
        if (epoch <= 0 || payload is < 120 or > 512) throw new InvalidDataException("Audio handshake parameters");
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(stop);
        deadline.CancelAfter(TimeSpan.FromSeconds(8));
        var token = deadline.Token;
        int probe = checked(++sequence);
        var hello = new byte[11];
        BinaryPrimitives.WriteInt32LittleEndian(hello.AsSpan(1), epoch);
        BinaryPrimitives.WriteInt32LittleEndian(hello.AsSpan(5), probe);
        // Legacy Android rejects a payload above 512, thus a text-only\n        // HELLO cannot commit a misleading native-audio lease on old clients.\n        BinaryPrimitives.WriteUInt16LittleEndian(hello.AsSpan(9), (ushort)(payload | (nativeAudio ? 0 : TextOnlyFlag)));
        // One retry of the same probe tolerates a dropped ACK; stale replies never advance a new probe.
        for (var attempt = 0; attempt < 2; attempt++) {
            token.ThrowIfCancellationRequested();
            await write(hello, token);
            using var wait = CancellationTokenSource.CreateLinkedTokenSource(token);
            wait.CancelAfter(timeout);
            bool matched = false;
            try {
                while (!matched) {
                    var reply = await acknowledgements.ReadAsync(wait.Token);
                    matched = Matches(reply, epoch, probe);
                }
            } catch (OperationCanceledException) when (!token.IsCancellationRequested) { }
            if (matched) {
                // COMMIT write failure is not an ACK timeout. Abort this GATT session, never advance on ambiguity.
                var commit = new byte[9]; commit[0] = 5;
                BinaryPrimitives.WriteInt32LittleEndian(commit.AsSpan(1), epoch);
                BinaryPrimitives.WriteInt32LittleEndian(commit.AsSpan(5), probe);
                await write(commit, token);
                return;
            }
        }
        throw new IOException("Audio READY acknowledgement was not received");
    }
    internal static bool Matches(byte[] value, int epoch, int probe) => value.Length == 9 && value[0] == 0 &&
        BinaryPrimitives.ReadInt32LittleEndian(value.AsSpan(1)) == epoch &&
        BinaryPrimitives.ReadInt32LittleEndian(value.AsSpan(5)) == probe;
}
