using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Automation.Text;

namespace CodexMacro.Receiver;

/// <summary>A freshly observed ordinary ChatGPT/Codex composer. Never sends or edits by keyboard.</summary>
internal sealed class ComposerTarget
{
    internal const byte Cleared = 4, Blocked = 5, Unconfirmed = 7;
    private const int MaxAncestors = 40, MaxScopeNodes = 256, MaxEditChildren = 64;

    private readonly AutomationElement edit;
    private readonly ComposerIdentity identity;
    private readonly string originalText;

    private ComposerTarget(AutomationElement edit, ComposerIdentity identity, string originalText)
    {
        this.edit = edit;
        this.identity = identity;
        this.originalText = originalText;
    }

    internal bool IsEmpty => originalText.Length == 0;
    // Kept in the receiver only; never serialized or logged.
    internal string SnapshotText => originalText;

    internal static ComposerTarget? Capture()
    {
        try { return CaptureCore(); }
        catch { return null; } // Never log UIA exceptions or draft contents.
    }

    /// <summary>Only a current, unchanged observed target may be mutated once.</summary>
    internal byte Clear(Func<bool> current, long deadline) =>
        ReplaceExact(originalText, string.Empty, current, deadline);

    /// <summary>Compare the observed draft and mutate at most once. UIA offers no atomic compare-and-set.</summary>
    internal byte ReplaceExact(string expected, string replacement, Func<bool> current, long deadline)
    {
        bool attempted = false;
        try
        {
            if (!StillCurrent(current, deadline)) return Blocked;
            var fresh = CaptureCore(identity);
            if (fresh is null || !identity.Matches(fresh.identity) ||
                !string.Equals(expected, fresh.originalText, StringComparison.Ordinal))
                return Blocked;
            if (!StillCurrent(current, deadline) || !MatchesFocusedWindow(identity) ||
                !ReadPlain(fresh.edit, out var pattern, out var value) ||
                !string.Equals(expected, value, StringComparison.Ordinal))
                return Blocked;
            // CaptureCore proved the full path/scope. Immediately recheck that
            // the exact editing element and foreground window are still current.
            if (!MatchesFocusedWindow(identity, revalidatePath: true, revalidateScope: true) ||
                !StillCurrent(current, deadline) || !ReadPlain(fresh.edit, out pattern, out value) ||
                !string.Equals(expected, value, StringComparison.Ordinal) ||
                !MatchesFocusedWindow(identity, revalidatePath: false) || !StillCurrent(current, deadline))
                return Blocked;
            if (string.Equals(value, replacement, StringComparison.Ordinal)) return Cleared; // Read-only verification if unchanged.
            attempted = true;
            pattern!.SetValue(replacement);
            if (!StillCurrent(current, deadline)) return Unconfirmed;
            // A provider may publish the new value asynchronously. Allow a
            // short strictly read-only settle window, never a repeated SetValue.
            long verifyUntil = Math.Min(deadline, Environment.TickCount64 + 500);
            do
            {
                if (!StillCurrent(current, deadline) || !MatchesFocusedWindow(identity, revalidatePath: false))
                    return Unconfirmed;
                var after = CaptureCore(identity);
                if (after is not null)
                {
                    if (string.Equals(after.originalText, replacement, StringComparison.Ordinal) && StillCurrent(current, deadline)) return Cleared;
                    if (!string.Equals(expected, after.originalText, StringComparison.Ordinal)) return Unconfirmed;
                }
                long remaining = verifyUntil - Environment.TickCount64;
                if (remaining <= 0) break;
                Thread.Sleep((int)Math.Min(50, remaining));
            } while (StillCurrent(current, verifyUntil));
            return Unconfirmed;
        }
        catch { return attempted ? Unconfirmed : Blocked; }
    }

    internal static bool StillCurrent(Func<bool> current, long deadline) =>
        Environment.TickCount64 < deadline && current() && Environment.TickCount64 < deadline;

    private static ComposerTarget? CaptureCore(ComposerIdentity? expected = null)
    {
        var foreground = GetForegroundWindow();
        if (!TryForegroundChatGpt(foreground, out int pid)) return null;
        var focused = AutomationElement.FocusedElement;
        if (focused is null) return null;

        var chain = ReadChain(focused, pid, foreground);
        if (chain is null) return null;
        int[] focusId = focused.GetRuntimeId();
        int[] rootId = chain.Value.Entities[chain.Value.Path.Root].GetRuntimeId();
        int[] documentId = chain.Value.Entities[chain.Value.Path.Document].GetRuntimeId();
        if (focusId.Length == 0 || rootId.Length == 0 || documentId.Length == 0) return null;
        var identity = new ComposerIdentity(foreground, pid, focusId, rootId, documentId);
        // If rechecking a captured target, compare identity before reading text.
        if (expected is { } earlier && !earlier.Matches(identity)) return null;
        if (!MatchesFocusedWindow(identity, revalidatePath: true) || !ReadPlain(focused, out _, out string text) ||
            !SafeScope(chain.Value.Entities[chain.Value.Path.Scope], focused)) return null;
        return MatchesFocusedWindow(identity, revalidatePath: false) ? new ComposerTarget(focused, identity, text) : null;
    }

    private static (List<AutomationElement> Entities, ComposerPath Path)? ReadChain(
        AutomationElement focused, int pid, IntPtr foreground)
    {
        var entities = new List<AutomationElement>();
        var nodes = new List<ComposerNode>();
        bool foundWindow = false;
        for (AutomationElement? item = focused; item is not null && entities.Count < MaxAncestors;
            item = TreeWalker.RawViewWalker.GetParent(item))
        {
            var info = item.Current;
            if (info.ProcessId != pid) break;
            if (info.NativeWindowHandle != 0 && new IntPtr(info.NativeWindowHandle) == foreground)
                foundWindow = true;
            entities.Add(item);
            nodes.Add(new ComposerNode(info.ControlType.ProgrammaticName, info.ClassName, info.AutomationId));
        }
        var path = MatchPath(nodes);
        return foundWindow && path is not null ? (entities, path.Value) : null;
    }

    private static bool MatchesFocusedWindow(ComposerIdentity target, bool revalidatePath = true, bool revalidateScope = false)
    {
        if (GetForegroundWindow() != target.Window || !TryForegroundChatGpt(target.Window, out int pid) || pid != target.Pid)
            return false;
        var focused = AutomationElement.FocusedElement;
        if (focused is null || focused.Current.ProcessId != target.Pid ||
            !focused.Current.HasKeyboardFocus || !focused.GetRuntimeId().SequenceEqual(target.Focus) ||
            !GetWindowRect(target.Window, out var windowRect) || !VisibleBounds(focused.Current.BoundingRectangle, windowRect.ToRect()))
            return false;
        if (!revalidatePath) return true;
        var chain = ReadChain(focused, pid, target.Window);
        return chain is not null &&
            chain.Value.Entities[chain.Value.Path.Root].GetRuntimeId().SequenceEqual(target.Root) &&
            chain.Value.Entities[chain.Value.Path.Document].GetRuntimeId().SequenceEqual(target.Document) &&
            VisibleBounds(focused.Current.BoundingRectangle, chain.Value.Entities[chain.Value.Path.Root].Current.BoundingRectangle) &&
            (!revalidateScope || SafeScope(chain.Value.Entities[chain.Value.Path.Scope], focused)) &&
            GetForegroundWindow() == target.Window;
    }

    internal static bool VisibleBounds(Rect focus, Rect window) {
        static bool Finite(Rect r) => !r.IsEmpty && r.Width > 0 && r.Height > 0 &&
            double.IsFinite(r.X) && double.IsFinite(r.Y) && double.IsFinite(r.Right) && double.IsFinite(r.Bottom);
        if (!Finite(focus) || !Finite(window)) return false;
        var overlap = Rect.Intersect(focus, window);
        return Finite(overlap);
    }

    private static bool TryForegroundChatGpt(IntPtr window, out int pid)
    {
        pid = 0;
        if (window == IntPtr.Zero || GetWindowThreadProcessId(window, out uint nativePid) == 0 || nativePid == 0 ||
            nativePid > int.MaxValue) return false;
        pid = (int)nativePid;
        using var process = Process.GetProcessById(pid);
        return string.Equals(process.ProcessName, "ChatGPT", StringComparison.OrdinalIgnoreCase);
    }

    private static bool ReadPlain(AutomationElement edit, out ValuePattern? valuePattern, out string value)
    {
        value = string.Empty;
        valuePattern = null;
        var info = edit.Current;
        if (!info.HasKeyboardFocus || !info.IsEnabled || info.IsOffscreen || info.IsPassword ||
            info.ControlType != ControlType.Edit ||
            !edit.TryGetCurrentPattern(ValuePattern.Pattern, out var vp) || vp is not ValuePattern writer ||
            !edit.TryGetCurrentPattern(TextPattern.Pattern, out var tp) || tp is not TextPattern reader)
            return false;
        var range = reader.DocumentRange;
        string rawValue = writer.Current.Value;
        string rawText = range.GetText(-1);
        int children = range.GetChildren().Length;
        if (!PlainText(rawValue, rawText, writer.Current.IsReadOnly, children) ||
            !PlainFormatting(range) || !SafeEditChildren(edit))
            return false;
        value = rawValue;
        valuePattern = writer;
        return true;
    }

    internal static bool PlainText(string? value, string? text, bool readOnly, int embeddedChildren) =>
        !readOnly && embeddedChildren == 0 && value is not null && text is not null &&
        string.Equals(value, text, StringComparison.Ordinal) &&
        // Object replacement characters are not an ordinary text draft.
        !value.Contains('\uFFFC');

    // If a provider exposes mixed/bold/italic formatting, do not clear it.
    // Some Chromium providers do not expose text style attributes at all; that
    // is not a proof of rich text. The embedded-child and structural gates still
    // have to pass. No inference of arbitrary unseen attachment formats.
    private static bool PlainFormatting(TextPatternRange range)
    {
        object weight = range.GetAttributeValue(TextPattern.FontWeightAttribute);
        object italic = range.GetAttributeValue(TextPattern.IsItalicAttribute);
        object underline = range.GetAttributeValue(TextPattern.UnderlineStyleAttribute);
        object strike = range.GetAttributeValue(TextPattern.StrikethroughStyleAttribute);
        return PlainStyle(weight, italic, underline, strike);
    }

    internal static bool PlainStyle(object weight, object italic, object underline, object strike)
    {
        bool NotSupported(object value) => ReferenceEquals(value, AutomationElement.NotSupported);
        bool NormalWeight(object value) => NotSupported(value) || value is int w && w <= 500;
        bool NormalItalic(object value) => NotSupported(value) || value is bool b && !b;
        // UIA TextDecorationLineStyle_None has numeric value 0; accept the
        // provider's enum or int representation only, never mixed/unknown.
        bool NoDecoration(object value) => NotSupported(value) ||
            (value is int n && n == 0) ||
            (value is Enum e && Convert.ToInt32(e) == 0);
        return NormalWeight(weight) && NormalItalic(italic) &&
            NoDecoration(underline) && NoDecoration(strike);
    }

    // Only plain text leaves may be exposed below the editable surface. Unknown
    // embedded controls/groups/rich surfaces are not supported.
    private static bool SafeEditChildren(AutomationElement edit)
    {
        int count = 0;
        for (var child = TreeWalker.RawViewWalker.GetFirstChild(edit); child is not null;
            child = TreeWalker.RawViewWalker.GetNextSibling(child))
        {
            var info = child.Current;
            if (++count > MaxEditChildren || info.ControlType != ControlType.Text ||
                IsRichMarker(new ComposerNode(info.ControlType.ProgrammaticName, info.ClassName, info.AutomationId)) ||
                TreeWalker.RawViewWalker.GetFirstChild(child) is not null)
                return false;
        }
        return true;
    }

    // Restrict inspection to the known composer footer/home surface, never the
    // transcript or full window. Read identifiers/classes only, not names/text.
    private static bool SafeScope(AutomationElement scope, AutomationElement focused)
    {
        var pending = new Stack<AutomationElement>();
        pending.Push(scope);
        int count = 0;
        int[] focusId = focused.GetRuntimeId();
        while (pending.Count > 0)
        {
            var current = pending.Pop();
            if (++count > MaxScopeNodes) return false;
            var info = current.Current;
            var node = new ComposerNode(info.ControlType.ProgrammaticName, info.ClassName, info.AutomationId);
            if (IsRichMarker(node)) return false;
            if (info.ControlType == ControlType.Edit &&
                !current.GetRuntimeId().SequenceEqual(focusId)) return false;
            for (var child = TreeWalker.RawViewWalker.GetFirstChild(current); child is not null;
                child = TreeWalker.RawViewWalker.GetNextSibling(child))
            {
                if (pending.Count >= MaxScopeNodes) return false;
                pending.Push(child);
            }
        }
        return true;
    }

    internal readonly record struct ComposerNode(string Type, string ClassName, string AutomationId)
    {
        private string[] Tokens => (ClassName ?? string.Empty)
            .Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);
        internal bool Has(string token) => Tokens.Contains(token, StringComparer.Ordinal);
        internal bool Prefix(string prefix) => Tokens.Any(token =>
            token.Length > prefix.Length && token.StartsWith(prefix, StringComparison.Ordinal));
        internal bool Is(string type) => string.Equals(Type, "ControlType." + type, StringComparison.Ordinal);
    }

    internal readonly record struct ComposerPath(int Scope, int Root, int Document);

    // Class/ID vocabulary from two real, non-sensitive tested layouts. Match
    // ordered standalone class tokens / stable CSS-module prefixes, not hashes
    // nor substrings inside utility selectors.
    internal static ComposerPath? MatchPath(IReadOnlyList<ComposerNode> nodes)
    {
        if (nodes.Count < 6 || !nodes[0].Is("Edit") || !nodes[0].Has("ProseMirror") ||
            !nodes[0].Has("ProseMirror-focused") || !string.IsNullOrEmpty(nodes[0].AutomationId) ||
            !nodes[1].Is("Group") || !nodes[1].Prefix("ComposerLayoutBody-") ||
            nodes.Any(IsRichMarker)) return null;

        int Find(int start, Func<ComposerNode, bool> predicate)
        {
            for (int i = start; i < nodes.Count; i++) if (predicate(nodes[i])) return i;
            return -1;
        }
        int root = Find(2, n => n.Is("Group") && n.AutomationId == "root");
        int document = root < 0 ? -1 : Find(root + 1, n => n.Is("Document") && n.AutomationId == "RootWebArea");
        if (root < 0 || document < 0) return null;

        int footer = Find(2, n => n.Prefix("footer-") && n.Prefix("shiftWithTranscript-"));
        int scroll = footer < 0 ? -1 : Find(footer + 1, n =>
            n.Prefix("scrollContainer-") && n.Has("thread-scroll-container"));
        int threadLayout = scroll < 0 ? -1 : Find(scroll + 1, n => n.Has("group/thread-scroll-layout"));
        bool existing = nodes[1].Prefix("ClippedBody-") && footer >= 0 &&
            scroll > footer && threadLayout > scroll && threadLayout < root;

        int chrome = Find(2, n => n.Prefix("ComposerChrome-"));
        int homeLayout = chrome < 0 ? -1 : Find(chrome + 1, n => n.Has("group/home-composer-layout"));
        bool home = nodes[1].Prefix("ComposerSurface-") && nodes[1].Prefix("HomeDefaultSurface-") &&
            chrome >= 0 && homeLayout > chrome && homeLayout < root;

        if (existing == home) return null;
        return new ComposerPath(existing ? footer : chrome, root, document);
    }

    internal static bool IsRichMarker(ComposerNode node)
    {
        // Positive evidence only: exact markup/attachment/edit tokens. The
        // surrounding transcript includes utility selector text such as
        // '.user-message-edit' inside a class token; that is not a message editor.
        string[] exact = ["user-message-edit", "message-edit-composer", "attachment-chip",
            "composer-attachment", "attachment-preview", "file-chip", "file-attachment",
            "image-preview", "inline-attachment", "rich-text-editor", "embedded-object"];
        string[] prefixes = ["UserMessageEdit-", "MessageEditComposer-", "AttachmentChip-",
            "ComposerAttachment-", "AttachmentPreview-", "FileChip-", "FileAttachment-",
            "ImagePreview-", "InlineAttachment-", "RichTextEditor-", "EmbeddedObject-"];
        return exact.Any(token => node.Has(token) || node.AutomationId == token) ||
            prefixes.Any(node.Prefix);
    }

    internal readonly record struct ComposerIdentity(IntPtr Window, int Pid, int[] Focus, int[] Root, int[] Document)
    {
        internal bool Matches(ComposerIdentity other) =>
            Window == other.Window && Pid == other.Pid && Focus.SequenceEqual(other.Focus) &&
            Root.SequenceEqual(other.Root) && Document.SequenceEqual(other.Document);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct NativeRect {
        internal int Left, Top, Right, Bottom;
        internal Rect ToRect() => Right > Left && Bottom > Top
            ? new Rect(Left, Top, (double)Right - Left, (double)Bottom - Top) : Rect.Empty;
    }

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetWindowRect(IntPtr hWnd, out NativeRect rect);

    [DllImport("user32.dll")]
    private static extern IntPtr GetForegroundWindow();

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint processId);
}
