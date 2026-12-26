using System.Buffers.Binary;
using System.Text;

namespace CodexMacro.Receiver;

// Fixed v1 optional action on the existing committed, bonded BLE epoch.
// Header [9, version, op, epoch:i32, session:i32, revision:i32,
//         chunkIndex:u16, chunkCount:u16], then strict UTF8 only for UPDATE.
// Replies contain only the same header, result op, and no payload.
internal static class ComposerTextWire
{
    internal const byte CapabilityType = 8, PacketType = 9, Version = 1;
    internal const int Header = 19, MaxTextBytes = 4096, MaxChunks = 64, MaxBaseChars = 16384;
    internal const byte Begin = 1, Update = 2, Finish = 3, Cancel = 4;
    internal const byte Ready = 0x81, Applied = 0x82, Finished = 0x83, Cancelled = 0x84,
        Blocked = 0x85, Unconfirmed = 0x86;

    internal readonly record struct PacketHeader(byte Op, int Epoch, int Session, int Revision, int Index, int Count);
    internal static byte[] Capability(int epoch) {
        var bytes = new byte[6]; bytes[0] = CapabilityType;
        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(1), epoch);
        bytes[5] = Version;
        return bytes;
    }
    internal static byte[] Packet(int epoch, int session, int revision, byte op, int index = 0, int count = 1,
        byte[]? payload = null) {
        var bytes = new byte[Header + (payload?.Length ?? 0)];
        bytes[0] = PacketType; bytes[1] = Version; bytes[2] = op;
        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(3), epoch);
        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(7), session);
        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(11), revision);
        BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(15), checked((ushort)index));
        BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(17), checked((ushort)count));
        payload?.CopyTo(bytes, Header);
        return bytes;
    }
    internal static PacketHeader? ReadHeader(byte[] bytes, int epoch) {
        if (bytes.Length < Header || bytes[0] != PacketType || bytes[1] != Version ||
            BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(3)) != epoch) return null;
        int session = BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(7));
        int revision = BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(11));
        if (session <= 0 || revision < 0) return null;
        return new PacketHeader(bytes[2], epoch, session, revision, BinaryPrimitives.ReadUInt16LittleEndian(bytes.AsSpan(15)),
            BinaryPrimitives.ReadUInt16LittleEndian(bytes.AsSpan(17)));
    }
    internal static bool ValidRequest(PacketHeader p, int packetLength, int payloadLimit) {
        if (packetLength < Header || packetLength > payloadLimit || payloadLimit is < 120 or > 512 ||
            p.Count is < 1 or > MaxChunks || p.Index >= p.Count) return false;
        if (p.Op == Update)
            return p.Revision > 0 && (packetLength > Header || p.Count == 1);
        return packetLength == Header && p.Index == 0 && p.Count == 1 &&
            (p.Op is Finish or Cancel || p.Op == Begin && p.Revision == 0);
    }
}

internal enum ComposerMutationResult { Verified, Blocked, Unconfirmed }

internal interface IComposerTextSession : IComposerClearSession { bool Active { get; } }

/// <summary>Own exactly one append-only suffix on an unchanged pure-text editor.
/// Changes are whole ASR suffix revisions, not arbitrary edits or keyboard actions.</summary>
internal sealed class ComposerTextSession<T>(int epoch, int payloadLimit, Func<T?> capture,
    Func<T,string> snapshot, Func<T,string,string,Func<bool>,long,ComposerMutationResult> replace,
    Func<long> now) : IComposerTextSession where T : class
{
    private sealed record Lease(int Serial, long Deadline, T Target, string Base, string Suffix, int Revision);
    private sealed class Assembly(int revision, int count, long deadline) {
        internal readonly int Revision = revision, Count = count;
        internal readonly long Deadline = deadline;
        internal readonly byte[] Bytes = new byte[ComposerTextWire.MaxTextBytes];
        internal int Next, Length;
    }
    private int highest;
    private Lease? lease;
    private Assembly? assembling;
    private static readonly UTF8Encoding StrictUtf8 = new(false, true);
    internal const long MaxSessionMs = 130_000, MaxAssemblyMs = 5_000, MutationMs = 1_500;

    public bool Active {
        get {
            if (lease is { } item && now() >= item.Deadline) Cancel();
            return lease is not null;
        }
    }

    public byte[]? Receive(byte[] bytes, Func<bool> current) {
        if (!current()) { Cancel(); return null; }
        var parsed = ComposerTextWire.ReadHeader(bytes, epoch);
        if (parsed is not { } p) return null; // stale version/epoch/header cannot affect current lease
        byte[] Result(byte op) => ComposerTextWire.Packet(epoch, p.Session, p.Revision, op);
        byte[] Reject(byte op = ComposerTextWire.Blocked) { Cancel(); return Result(op); }

        bool active = Active;
        if (!ComposerTextWire.ValidRequest(p, bytes.Length, payloadLimit)) {
            // Only an invalid request addressing the current session may invalidate it.
            return active && lease!.Serial == p.Session ? Reject() : null;
        }

        if (p.Op == ComposerTextWire.Begin) {
            if (p.Session <= highest) return null;
            highest = p.Session;
            if (active) Cancel(); // Serial worker has finished the prior call; preserve its applied text as the new base.
            long deadline = now() + MutationMs;
            var target = capture();
            if (target is null || now() >= deadline || !current()) return Result(ComposerTextWire.Blocked);
            string baseText = snapshot(target);
            if (baseText.Length > ComposerTextWire.MaxBaseChars) return Result(ComposerTextWire.Blocked);
            lease = new(p.Session, now() + MaxSessionMs, target, baseText, "", 0);
            return Result(ComposerTextWire.Ready);
        }
        if (!active || lease is not { } item || item.Serial != p.Session) {
            // A correctly framed operation from a current-or-older expired
            // owner never captures another editor or performs any mutation.
            return null;
        }

        if (p.Op == ComposerTextWire.Update) {
            if (item.Revision == int.MaxValue || p.Revision != item.Revision + 1)
                return Reject();
            if (assembling is null) {
                if (p.Index != 0) return Reject();
                assembling = new(p.Revision, p.Count, Math.Min(item.Deadline, now() + MaxAssemblyMs));
            }
            var a = assembling!;
            if (a.Revision != p.Revision || a.Count != p.Count || a.Next != p.Index ||
                now() >= a.Deadline || bytes.Length - ComposerTextWire.Header > a.Bytes.Length - a.Length)
                return Reject();
            bytes.AsSpan(ComposerTextWire.Header).CopyTo(a.Bytes.AsSpan(a.Length));
            a.Length += bytes.Length - ComposerTextWire.Header; a.Next++;
            if (a.Next != a.Count) return null; // no partial mutation and no intermediate ACK
            assembling = null;
            string suffix;
            try { suffix = StrictUtf8.GetString(a.Bytes, 0, a.Length); }
            catch (DecoderFallbackException) { return Reject(); }
            if (!ValidSuffix(suffix)) return Reject();
            long deadline = Math.Min(item.Deadline, now() + MutationMs);
            if (!current() || now() >= deadline) return Reject();
            ComposerMutationResult result = replace(item.Target, item.Base + item.Suffix, item.Base + suffix, current, deadline);
            if (result != ComposerMutationResult.Verified || !current() || now() >= deadline)
                return Reject(result == ComposerMutationResult.Blocked ? ComposerTextWire.Blocked : ComposerTextWire.Unconfirmed);
            lease = item with { Suffix = suffix, Revision = p.Revision };
            return Result(ComposerTextWire.Applied);
        }

        if (p.Revision != item.Revision || (p.Op == ComposerTextWire.Finish && assembling is not null))
            return Reject();
        // Cancel may stop a partially received revision which has not touched
        // the editor. It only removes the last verified owned suffix.
        assembling = null;
        long finalDeadline = Math.Min(item.Deadline, now() + MutationMs);
        if (!current() || now() >= finalDeadline) return Reject();
        string expected = item.Base + item.Suffix;
        string finalText = p.Op == ComposerTextWire.Cancel ? item.Base : expected;
        // Finish verifies the exact last state without issuing a mutation.
        Cancel(); // consume the ownership before any provider call, never retry
        ComposerMutationResult finalResult = replace(item.Target, expected, finalText, current, finalDeadline);
        if (finalResult != ComposerMutationResult.Verified || !current() || now() >= finalDeadline)
            return Result(finalResult == ComposerMutationResult.Blocked ? ComposerTextWire.Blocked : ComposerTextWire.Unconfirmed);
        return Result(p.Op == ComposerTextWire.Cancel ? ComposerTextWire.Cancelled : ComposerTextWire.Finished);
    }

    private static bool ValidSuffix(string value) =>
        value.Length <= ComposerTextWire.MaxTextBytes &&
        !value.Any(c => c == '\uFFFC' || char.IsControl(c) && c is not ('\n' or '\t'));

    // Transport/foreground loss invalidates authority, not user text. Explicit
    // CANCEL is the only path allowed to remove an exact owned suffix.
    public void Cancel() { lease = null; assembling = null; }
}

/// <summary>One serial UIA worker owns both optional actions; a clear cannot race text composition.</summary>
internal sealed class ComposerActionSession(int epoch, IComposerClearSession clear, IComposerTextSession text) : IComposerClearSession
{
    private int highestBlockedClear;
    public byte[]? Receive(byte[] bytes, Func<bool> current) {
        if (bytes.Length == 0) return null;
        if (bytes[0] == ComposerTextWire.PacketType) {
            // A recognized text envelope supersedes any prepared Clear snapshot.
            if (ComposerTextWire.ReadHeader(bytes, epoch) is null) return null;
            clear.Cancel();
            return text.Receive(bytes, current);
        }
        if (bytes[0] != 7 || bytes.Length != 10 ||
            BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(1)) != epoch) return null;
        int serial = BinaryPrimitives.ReadInt32LittleEndian(bytes.AsSpan(5));
        if (serial <= highestBlockedClear) return null;
        if (!text.Active) return clear.Receive(bytes, current);
        if (bytes[9] != 1 || !current()) return null;
        highestBlockedClear = serial;
        clear.Cancel();
        return ComposerClearSession<string>.Packet(epoch, serial, 5);
    }
    public void Cancel() { clear.Cancel(); text.Cancel(); }
}
