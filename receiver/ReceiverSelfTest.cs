using System.Buffers.Binary;
using Concentus;

namespace CodexMacro.Receiver;

internal static class ReceiverSelfTest
{
    internal static Task Run()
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
        return Task.CompletedTask;
    }
}
