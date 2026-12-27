using System.Buffers.Binary;
using System.Text;

namespace CodexMacro.Receiver;

internal static class ComposerTextSessionSelfTest
{
    private const int Epoch = 19;
    private sealed record Target(int Identity, string Text);
    private sealed class Fixture
    {
        internal long Now;
        internal bool Current = true;
        internal int Identity = 1, Writes, Captures;
        internal string Editor = "draft ";
        internal bool CaptureAvailable = true, UnknownWrite, ExpireBeforeWrite, ExpireAfterWrite, ConcurrentEditAfterWrite;
        internal readonly ComposerTextSession<Target> Session;
        internal Fixture() {
            Session = new(Epoch, 120, Capture, t => t.Text, Replace, () => Now);
        }
        internal Target? Capture() { Captures++; return CaptureAvailable ? new(Identity, Editor) : null; }
        internal ComposerMutationResult Replace(Target target, string expected, string replacement, Func<bool> active, long deadline) {
            if (ExpireBeforeWrite) Now = deadline;
            if (!active() || Now >= deadline || target.Identity != Identity || Editor != expected)
                return ComposerMutationResult.Blocked;
            if (Editor == replacement) return ComposerMutationResult.Verified;
            Writes++; Editor = replacement;
            if (ConcurrentEditAfterWrite) { Editor += " user typing"; return ComposerMutationResult.Unconfirmed; }
            if (ExpireAfterWrite) Now = deadline + 1;
            return UnknownWrite ? ComposerMutationResult.Unconfirmed : ComposerMutationResult.Verified;
        }
        internal byte? Receive(byte op, int session = 1, int revision = 0, byte[]? payload = null,
            int index = 0, int count = 1, int epoch = Epoch) =>
            Reply(Session.Receive(ComposerTextWire.Packet(epoch, session, revision, op, index, count, payload), () => Current));
        internal void Begin(int serial = 1) => Need(Receive(ComposerTextWire.Begin, serial) == ComposerTextWire.Ready, "begin ready");
        internal byte? Update(string text, int revision = 1, int serial = 1) =>
            Receive(ComposerTextWire.Update, serial, revision, Encoding.UTF8.GetBytes(text));
    }

    internal static byte? Reply(byte[]? reply) {
        if (reply == null) return null;
        Need(reply.Length == ComposerTextWire.Header && reply[0] == 9 && reply[1] == 1 &&
            BinaryPrimitives.ReadUInt16LittleEndian(reply.AsSpan(15)) == 0 &&
            BinaryPrimitives.ReadUInt16LittleEndian(reply.AsSpan(17)) == 1, "reply has no editor text payload");
        return reply[2];
    }

    internal static void Run()
    {
        var capability = ComposerTextWire.Capability(Epoch);
        Need(capability.Length == 6 && capability[0] == 8 &&
            BinaryPrimitives.ReadInt32LittleEndian(capability.AsSpan(1)) == Epoch && capability[5] == 1, "versioned capability");
        AmendAndFinish();
        CancelAndPreserveUser();
        InvalidInputAndOrdering();
        DeadlineAndUnconfirmed();
        ClearCompetition();
        Console.WriteLine("PASS streaming composer suffix transaction: strict UTF8/fragments, revision, exact ownership, cancellation, no retry");
    }

    private static void AmendAndFinish() {
        var f = new Fixture();
        Need(f.Receive(ComposerTextWire.Update, revision: 1, payload: [1]) == null && f.Captures == 0, "update before begin");
        f.Begin();
        byte[] split = Encoding.UTF8.GetBytes("你好");
        Need(f.Receive(ComposerTextWire.Update, revision: 1, payload: split[..2], count: 2) == null &&
            f.Writes == 0 && f.Editor == "draft ", "no mutation for partial Unicode codepoint");
        Need(f.Receive(ComposerTextWire.Update, revision: 1, payload: split[2..], index: 1, count: 2) == ComposerTextWire.Applied &&
            f.Editor == "draft 你好" && f.Writes == 1, "assemble strict UTF8 once and append to base");
        Need(f.Update("你好世界", 2) == ComposerTextWire.Applied && f.Editor == "draft 你好世界" && f.Writes == 2,
            "replace only last owned suffix");
        Need(f.Update("你好世界", 3) == ComposerTextWire.Applied && f.Writes == 2, "identical full revision verified read-only");
        Need(f.Receive(ComposerTextWire.Finish, revision: 3) == ComposerTextWire.Finished &&
            f.Editor == "draft 你好世界" && f.Writes == 2 && !f.Session.Active, "finish is not send or mutation");
        Need(f.Update("stale", 4) == null && f.Writes == 2, "finished owner cannot mutate");
    }

    private static void CancelAndPreserveUser() {
        var f = new Fixture(); f.Begin();
        Need(f.Update("first") == ComposerTextWire.Applied, "first update");
        Need(f.Update("", 2) == ComposerTextWire.Applied && f.Editor == "draft ", "valid empty correction");
        Need(f.Update("again", 3) == ComposerTextWire.Applied, "new suffix");
        Need(f.Receive(ComposerTextWire.Cancel, revision: 3) == ComposerTextWire.Cancelled && f.Editor == "draft ",
            "explicit cancel restores only exact base");

        var changed = new Fixture(); changed.Begin(); changed.Update("spoken");
        changed.Editor += " user edit";
        Need(changed.Receive(ComposerTextWire.Cancel, revision: 1) == ComposerTextWire.Blocked &&
            changed.Editor == "draft spoken user edit" && changed.Writes == 1, "cancel preserves intervening user edits");
        Need(changed.Update("retry", 2) == null && changed.Writes == 1, "mismatch terminates authority");

        var edit = new Fixture(); edit.Begin(); edit.Editor = "user replaced base";
        Need(edit.Update("new") == ComposerTextWire.Blocked && edit.Editor == "user replaced base" && edit.Writes == 0,
            "base changed before first append");

        var focus = new Fixture(); focus.Begin(); focus.Identity++;
        Need(focus.Update("wrong composer") == ComposerTextWire.Blocked && focus.Writes == 0, "focus/runtime identity change");

        var partial = new Fixture(); partial.Begin(); partial.Update("known");
        Need(partial.Receive(ComposerTextWire.Update, revision: 2, payload: [65], count: 2) == null, "partial revision queued");
        Need(partial.Receive(ComposerTextWire.Cancel, revision: 1) == ComposerTextWire.Cancelled &&
            partial.Editor == "draft ", "cancel before incomplete revision only deletes last verified suffix");
    }

    private static void InvalidInputAndOrdering() {
        var stale = new Fixture();
        Need(stale.Receive(ComposerTextWire.Begin, epoch: Epoch + 1) == null && stale.Captures == 0, "wrong receiver epoch");
        byte[] oldVersion = ComposerTextWire.Packet(Epoch, 1, 0, ComposerTextWire.Begin); oldVersion[1] = 2;
        Need(stale.Session.Receive(oldVersion, () => true) == null && stale.Captures == 0, "unknown capability version");
        stale.CaptureAvailable = false;
        Need(stale.Receive(ComposerTextWire.Begin) == ComposerTextWire.Blocked && stale.Writes == 0, "unsupported composer");
        stale.CaptureAvailable = true; stale.Begin(2);
        Need(stale.Receive(ComposerTextWire.Begin, session: 2) == null, "duplicate begin");
        Need(stale.Update("one", 2, 2) == ComposerTextWire.Blocked && stale.Writes == 0, "skipped revision");

        var duplicate = new Fixture(); duplicate.Begin();
        Need(duplicate.Update("one") == ComposerTextWire.Applied, "first valid revision");
        Need(duplicate.Update("one", 1) == ComposerTextWire.Blocked && duplicate.Writes == 1,
            "duplicate revision cannot replay provider mutation");

        var badChunk = new Fixture(); badChunk.Begin();
        Need(badChunk.Receive(ComposerTextWire.Update, revision: 1, payload: [65], index: 1, count: 2)
            == ComposerTextWire.Blocked && badChunk.Writes == 0, "out-of-order chunks");
        var malformed = new Fixture(); malformed.Begin();
        Need(malformed.Receive(ComposerTextWire.Update, revision: 1, payload: [0xC0,0xAF])
            == ComposerTextWire.Blocked && malformed.Writes == 0, "invalid UTF8 never decoded lossily");
        var control = new Fixture(); control.Begin();
        Need(control.Update("a\0b") == ComposerTextWire.Blocked && control.Writes == 0, "control marker rejected");
        var largePacket = new Fixture(); largePacket.Begin();
        Need(largePacket.Receive(ComposerTextWire.Update, revision: 1, payload: new byte[102]) == ComposerTextWire.Blocked,
            "negotiated payload limit");
        var large = new Fixture(); large.Begin();
        byte[] chunk = Enumerable.Repeat((byte)'A', 101).ToArray();
        for (int i = 0; i < 40; i++)
            Need(large.Receive(ComposerTextWire.Update, revision: 1, payload: chunk, index: i, count: 41) == null,
                "bounded pending chunks");
        Need(large.Receive(ComposerTextWire.Update, revision: 1, payload: chunk, index: 40, count: 41)
            == ComposerTextWire.Blocked && large.Writes == 0, "aggregate UTF8 bound");
        var overlapped = new Fixture(); overlapped.Begin();
        Need(overlapped.Update("old") == ComposerTextWire.Applied, "prior acknowledged text");
        Need(overlapped.Receive(ComposerTextWire.Update, revision: 2, payload: [65], count: 2) == null,
            "old partial fragment");
        overlapped.Begin(2);
        Need(overlapped.Receive(ComposerTextWire.Update, revision: 2, payload: [66], index: 1, count: 2) == null &&
            overlapped.Receive(ComposerTextWire.Begin, session: 1) == null &&
            overlapped.Editor == "draft old", "stale chunks and Begin cannot affect new owner");
        Need(overlapped.Update("new", serial: 2) == ComposerTextWire.Applied &&
            overlapped.Receive(ComposerTextWire.Cancel, session: 2, revision: 1) == ComposerTextWire.Cancelled &&
            overlapped.Editor == "draft old", "new owner only removes new suffix");
    }

    private static void DeadlineAndUnconfirmed() {
        var late = new Fixture(); late.Begin();
        late.Now = ComposerTextSession<Target>.MaxSessionMs;
        Need(late.Update("expired") == null && late.Writes == 0, "session expiry");
        var partial = new Fixture(); partial.Begin();
        partial.Receive(ComposerTextWire.Update, revision: 1, payload: [65], count: 2);
        partial.Now = ComposerTextSession<Target>.MaxAssemblyMs;
        Need(partial.Receive(ComposerTextWire.Update, revision: 1, payload: [66], index: 1, count: 2) ==
            ComposerTextWire.Blocked && partial.Writes == 0, "fragment expiry");
        var canceled = new Fixture(); canceled.Begin();
        canceled.Current = false;
        Need(canceled.Update("cancelled") == null && canceled.Writes == 0 && !canceled.Session.Active,
            "transport generation cancellation");
        var before = new Fixture(); before.Begin(); before.ExpireBeforeWrite = true;
        Need(before.Update("late") == ComposerTextWire.Blocked && before.Writes == 0,
            "deadline elapsed before provider mutation");
        var after = new Fixture(); after.Begin(); after.ExpireAfterWrite = true;
        Need(after.Update("issued") == ComposerTextWire.Unconfirmed && after.Writes == 1 &&
            after.Update("retry") == null && after.Editor == "draft issued", "deadline after issued mutation never retries");
        var concurrent = new Fixture(); concurrent.Begin(); concurrent.ConcurrentEditAfterWrite = true;
        Need(concurrent.Update("speech") == ComposerTextWire.Unconfirmed &&
            concurrent.Editor == "draft speech user typing" && concurrent.Writes == 1 &&
            concurrent.Receive(ComposerTextWire.Cancel, revision: 1) == null,
            "concurrent post-mutation edit remains intact; no rollback");
        var unknown = new Fixture(); unknown.Begin(); unknown.UnknownWrite = true;
        Need(unknown.Update("possibly applied") == ComposerTextWire.Unconfirmed && unknown.Writes == 1,
            "provider unknown outcome must not be reported as applied");
        Need(unknown.Update("retry") == null && unknown.Receive(ComposerTextWire.Cancel, revision: 1) == null &&
            unknown.Writes == 1, "no retry or rollback of ambiguous mutation");
    }

    private static void ClearCompetition() {
        var f = new Fixture();
        var clear = new ComposerClearSession<Target>(Epoch, f.Capture, t => t.Text.Length == 0,
            (t, active, deadline) => f.Replace(t, t.Text, "", active, deadline) == ComposerMutationResult.Verified ? (byte)4 : (byte)5,
            () => f.Now);
        var both = new ComposerActionSession(Epoch, clear, f.Session);
        byte[] C(int serial, byte stage) => ComposerClearSession<Target>.Packet(Epoch, serial, stage);
        byte[] T(int serial, byte op, int revision = 0) => ComposerTextWire.Packet(Epoch, serial, revision, op);
        Need(both.Receive(C(1,1), () => true)?[9] == 2, "clear prepared");
        Need(Reply(both.Receive(T(1,ComposerTextWire.Begin), () => true)) == ComposerTextWire.Ready, "text supersedes clear snapshot");
        Need(both.Receive(C(1,3), () => true) == null && f.Writes == 0, "stale clear cannot commit while text owns composer");
        Need(both.Receive(C(2,1), () => true)?[9] == 5, "clear blocked during active text");
        Need(Reply(both.Receive(T(1,ComposerTextWire.Finish), () => true)) == ComposerTextWire.Finished, "text finished");
        Need(both.Receive(C(2,1), () => true) == null, "blocked clear request cannot replay after finish");
        Need(both.Receive(C(3,1), () => true)?[9] == 2 && both.Receive(C(3,3), () => true)?[9] == 4 && f.Editor == "",
            "fresh clear after finish preserves original behaviour");
    }

    private static void Need(bool condition, string reason) {
        if (!condition) throw new InvalidOperationException("Streaming composer self-test failed: " + reason);
    }
}
