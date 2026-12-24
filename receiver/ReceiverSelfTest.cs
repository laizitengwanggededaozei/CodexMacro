using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using System.Net.Security;
using System.Security.Cryptography;
using System.Text;

namespace CodexMacro.Receiver;

internal static class ReceiverSelfTest
{
    private sealed class Sink : IAudioSink
    {
        internal readonly MemoryStream Captured = new();
        internal bool Drained, Disposed;
        public void Write(byte[] data, int count) => Captured.Write(data, 0, count);
        public Task Drain(CancellationToken stop) { Drained = true; return Task.CompletedTask; }
        public void Dispose() { Disposed = true; }
    }
    internal static async Task Run()
    {
        var directory = Path.Combine(Path.GetTempPath(), "codexmacro-test-" + Guid.NewGuid());
        try {
            var sink = new Sink();
            int opens = 0;
            var nonce = new string('a', 64);
            var allowed = false;
            var receiver = new Receiver(_ => {}, directory, () => { opens++; return sink; },
                (code, _) => Task.FromResult(allowed && code.Length == 8));
            var discovery = receiver.DiscoveryResponse(Encoding.ASCII.GetBytes("CM2 DISCOVER|" + nonce));
            if (discovery == null || !Encoding.UTF8.GetString(discovery).StartsWith("CM2 PC|" + nonce + "|")
                || receiver.DiscoveryResponse(Encoding.ASCII.GetBytes("bad")) != null)
                throw new Exception("Discovery validation failed");
            var pairing = receiver.PairingCode("127.0.0.1").Split('|');
            using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(15));
            var listener = new TcpListener(IPAddress.Loopback, 0);
            listener.Start();
            try {
                var port = ((IPEndPoint)listener.LocalEndpoint).Port;
                async Task Serve() {
                    using var client = await listener.AcceptTcpClientAsync(stop.Token);
                    await receiver.Handle(client, stop.Token);
                }
                async Task Pair(bool accept) {
                    allowed = accept;
                    var serving = Serve();
                    using var client = new TcpClient();
                    await client.ConnectAsync(IPAddress.Loopback, port, stop.Token);
                    using var ssl = new SslStream(client.GetStream(), false, (_, certificate, _, _) =>
                        certificate != null && Convert.ToHexString(SHA256.HashData(certificate.GetRawCertData())).Equals(pairing[2], StringComparison.OrdinalIgnoreCase));
                    await ssl.AuthenticateAsClientAsync(new SslClientAuthenticationOptions { TargetHost = "localhost" }, stop.Token);
                    await ssl.WriteAsync(Encoding.ASCII.GetBytes("CM2 PAIR!\n" + nonce), stop.Token);
                    var ack = new byte[1];
                    await ssl.ReadExactlyAsync(ack, stop.Token);
                    if (ack[0] != (accept ? 3 : 0)) throw new Exception("Pair approval result mismatch");
                    if (accept) {
                        var secret = new byte[64];
                        await ssl.ReadExactlyAsync(secret, stop.Token);
                        if (Encoding.ASCII.GetString(secret) != pairing[3]) throw new Exception("Pair credential mismatch");
                    }
                    await serving;
                }
                async Task Exchange(string token, bool valid) {
                    var serving = Serve();
                    using var client = new TcpClient();
                    await client.ConnectAsync(IPAddress.Loopback, port, stop.Token);
                    using var ssl = new SslStream(client.GetStream(), false, (_, certificate, _, _) =>
                        certificate != null && Convert.ToHexString(SHA256.HashData(certificate.GetRawCertData())).Equals(pairing[2], StringComparison.OrdinalIgnoreCase));
                    await ssl.AuthenticateAsClientAsync(new SslClientAuthenticationOptions { TargetHost = "localhost" }, stop.Token);
                    await ssl.WriteAsync(Encoding.ASCII.GetBytes("CM2 AUDIO\n" + token), stop.Token);
                    var ack = new byte[1];
                    await ssl.ReadExactlyAsync(ack, stop.Token);
                    if (ack[0] != (valid ? 1 : 0)) throw new Exception("Authentication result mismatch");
                    if (valid) {
                        byte[] length = new byte[4];
                        BinaryPrimitives.WriteInt32BigEndian(length, 4);
                        await ssl.WriteAsync(length, stop.Token);
                        await ssl.WriteAsync(new byte[]{1, 2, 3, 4}, stop.Token);
                        await ssl.WriteAsync(new byte[4], stop.Token);
                        await ssl.ReadExactlyAsync(ack, stop.Token);
                        if (ack[0] != 2) throw new Exception("Missing end acknowledgement");
                    }
                    await serving;
                }
                await Pair(false);
                await Pair(true);
                await Exchange(new string('0', 64), false);
                if (opens != 0) throw new Exception("Unauthenticated client opened audio sink");
                await Exchange(pairing[3], true);
                if (opens != 1 || !sink.Captured.ToArray().SequenceEqual(new byte[]{1,2,3,4}) || !sink.Drained || !sink.Disposed)
                    throw new Exception("Audio stream or cleanup failed");
                // A second session with a reused receiver still authenticates with the same pairing.
            } finally { listener.Stop(); }
        } finally { Directory.Delete(directory, true); }
    }
}
