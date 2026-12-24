using System.Buffers.Binary;
using System.IO.Compression;
using System.Security.Cryptography;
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
        CheckCablePackage();
        return Task.CompletedTask;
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
