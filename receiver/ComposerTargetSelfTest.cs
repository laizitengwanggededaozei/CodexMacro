using System.Windows;
using System.Windows.Automation;

namespace CodexMacro.Receiver;

internal static class ComposerTargetSelfTest
{
    private static ComposerTarget.ComposerNode Group(string classes = "", string id = "") =>
        new("ControlType.Group", classes, id);
    private static ComposerTarget.ComposerNode Edit(string classes = "ProseMirror ProseMirror-focused") =>
        new("ControlType.Edit", classes, "");
    private static ComposerTarget.ComposerNode Document(string id = "RootWebArea") =>
        new("ControlType.Document", "", id);

    private static ComposerTarget.ComposerNode[] Existing() =>
    [
        Edit(), Group("ComposerLayoutBody-test ClippedBody-other"), Group(),
        Group("footer-fresh shiftWithTranscript-fresh"),
        Group("scrollContainer-fresh thread-scroll-container peer/transcript"),
        Group("group/thread-scroll-layout [&_.user-message-edit]:hidden"),
        Group(id: "root"), Document(),
    ];

    private static ComposerTarget.ComposerNode[] Home() =>
    [
        Edit(), Group("ComposerLayoutBody-new ComposerSurface-new HomeDefaultSurface-new"),
        Group(), Group("ComposerChrome-new"), Group("group/home-composer-layout"),
        Group(id: "root"), Document(),
    ];

    internal static void Run()
    {
        PathPolicy();
        PlainTextPolicy();
        IdentityAndDeadlinePolicy();
        Check(ComposerTarget.VisibleBounds(new Rect(10,10,30,20), new Rect(0,0,100,100)), "positive visible intersection");
        Check(!ComposerTarget.VisibleBounds(new Rect(120,10,30,20), new Rect(0,0,100,100)), "outside foreground blocked");
        Check(!ComposerTarget.VisibleBounds(new Rect(10,10,0,20), new Rect(0,0,100,100)), "zero-size blocked");
        Check(!ComposerTarget.VisibleBounds(Rect.Empty, new Rect(0,0,100,100)), "empty blocked");
        Console.WriteLine("PASS composer target metadata policy (home/existing, rich exclusion, identity, deadline)");
    }

    private static void PathPolicy()
    {
        Check(ComposerTarget.MatchPath(Existing()) is { Scope: 3, Root: 6, Document: 7 },
            "existing composer stable ordered tokens");
        Check(ComposerTarget.MatchPath(Home()) is { Scope: 3, Root: 5, Document: 6 },
            "home composer stable ordered tokens");
        var inline = Existing();
        inline[2] = Group("user-message-edit");
        Check(ComposerTarget.MatchPath(inline) is null, "inline message editor blocked");
        var utilityOnly = Existing();
        utilityOnly[5] = Group("[&_.group/thread-scroll-layout]:hidden");
        Check(ComposerTarget.MatchPath(utilityOnly) is null, "selector is not an actual layout token");
        var wrongFocus = Home();
        wrongFocus[0] = Edit("ProseMirror");
        Check(ComposerTarget.MatchPath(wrongFocus) is null, "unfocused or unknown editor blocked");
        var wrongParent = Existing();
        wrongParent[1] = Group("other ComposerLayoutBody");
        Check(ComposerTarget.MatchPath(wrongParent) is null, "unknown immediate parent blocked");
        var wrongOrder = Existing();
        (wrongOrder[3], wrongOrder[4]) = (wrongOrder[4], wrongOrder[3]);
        Check(ComposerTarget.MatchPath(wrongOrder) is null, "wrong shell order blocked");
        var wrongRoot = Home();
        wrongRoot[5] = Group(id: "other-root");
        Check(ComposerTarget.MatchPath(wrongRoot) is null, "other root blocked");
        var attachment = Existing();
        attachment[2] = Group("AttachmentChip-another");
        Check(ComposerTarget.MatchPath(attachment) is null, "attachment marker blocked");
        Check(ComposerTarget.IsRichMarker(Group(id: "file-attachment")), "attachment automation ID blocked");
        Check(!ComposerTarget.IsRichMarker(Group("[has-.user-message-edit]:block")), "utility selector not rich marker");
        Check(ComposerTarget.MatchPath([Edit(), Group("ComposerLayoutBody-test")]) is null,
            "unrecognized context blocked");
    }

    private static void PlainTextPolicy()
    {
        const string text = "A test\n中文";
        Check(ComposerTarget.PlainText(text, text, false, 0), "matching ordinary text");
        Check(ComposerTarget.PlainText("", "", false, 0), "matching empty");
        Check(!ComposerTarget.PlainText(text, text + " ", false, 0), "value/text mismatch blocked");
        Check(!ComposerTarget.PlainText(text, text, true, 0), "read-only blocked");
        Check(!ComposerTarget.PlainText(text, text, false, 1), "embedded range child blocked");
        Check(!ComposerTarget.PlainText("A\uFFFC", "A\uFFFC", false, 0), "embedded replacement marker blocked");
        Check(!ComposerTarget.PlainText(null, "", false, 0), "missing value blocked");
        Check(ComposerTarget.PlainStyle(400, false, 0, 0), "ordinary exposed style");
        Check(!ComposerTarget.PlainStyle(700, false, 0, 0), "bold style blocked");
        Check(!ComposerTarget.PlainStyle(400, true, 0, 0), "italic style blocked");
        Check(!ComposerTarget.PlainStyle(400, false, 1, 0), "underline style blocked");
        Check(!ComposerTarget.PlainStyle(TextPattern.MixedAttributeValue, false, 0, 0), "mixed style blocked");
    }

    private static void IdentityAndDeadlinePolicy()
    {
        var original = new ComposerTarget.ComposerIdentity(new IntPtr(12), 34, [1, 2], [3], [4]);
        var same = new ComposerTarget.ComposerIdentity(new IntPtr(12), 34, [1, 2], [3], [4]);
        Check(original.Matches(same), "runtime IDs compared by value");
        Check(!original.Matches(same with { Window = new IntPtr(13) }), "other foreground window blocked");
        Check(!original.Matches(same with { Pid = 35 }), "other process blocked");
        Check(!original.Matches(same with { Focus = [1, 9] }), "different focus blocked");
        Check(!original.Matches(same with { Root = [9] }), "different composer root blocked");
        Check(!original.Matches(same with { Document = [9] }), "different document blocked");
        Check(ComposerTarget.StillCurrent(() => true, Environment.TickCount64 + 5000), "current session and deadline");
        Check(!ComposerTarget.StillCurrent(() => false, Environment.TickCount64 + 5000), "canceled session blocked");
        Check(!ComposerTarget.StillCurrent(() => true, Environment.TickCount64 - 1), "expired request blocked");
    }

    private static void Check(bool condition, string description)
    {
        if (!condition) throw new InvalidOperationException("Composer target self-test failed: " + description);
    }
}
