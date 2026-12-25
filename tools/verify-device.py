#!/usr/bin/env python3
"""One focused Windows Tab smoke check; no Codex chat or global keyboard hook."""
import argparse
import datetime as dt
import hashlib
import json
import platform
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

PACKAGE = "com.patchself.codexmacro"


class Blocked(Exception):
    pass


def command(*args):
    try:
        return subprocess.run(args, check=True, capture_output=True, text=True,
                              timeout=25).stdout.strip()
    except (OSError, subprocess.SubprocessError):
        raise Blocked(f"{args[0]} command failed or timed out") from None


def sha256(path):
    with Path(path).open("rb") as f:
        digest = hashlib.sha256()
        for block in iter(lambda: f.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def classify(events):
    # Only a single unmodified Tab press followed by release is acceptable.
    return events == ["down:Tab", "up:Tab"]


def find_tab(xml):
    try:
        root = ET.fromstring(xml[xml.index("<?xml"):xml.index("</hierarchy>") + 12])
        nodes = list(root.iter("node"))
    except (ValueError, ET.ParseError):
        raise Blocked("Cannot read Android foreground UI hierarchy") from None
    # No coordinate guesses, button names from other apps, or ambiguous targets.
    if not nodes or nodes[0].get("package") != PACKAGE:
        raise Blocked("The foreground Android screen is not CodexMacro")
    targets = [n for n in nodes if n.get("package") == PACKAGE
               and n.get("content-desc") == "Tab" and n.get("enabled") == "true"
               and n.get("class") in ("android.widget.Button", "android.view.View")
               and n.get("bounds")]
    if len(targets) != 1:
        raise Blocked("Expected one enabled Tab key on the controller board")
    m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", targets[0].get("bounds"))
    if not m:
        raise Blocked("Invalid Tab key bounds")
    x1, y1, x2, y2 = map(int, m.groups())
    if x2 <= x1 or y2 <= y1:
        raise Blocked("Tab key is not visible")
    return str((x1 + x2) // 2), str((y1 + y2) // 2)


def doctor(args, report):
    report["environment"] = {"host": platform.platform(), "python": platform.python_version()}
    if not re.fullmatch(r"[0-9a-fA-F]{40}", args.commit or ""):
        raise Blocked("Specify the exact 40-character artifact source commit")
    report["declared_artifact_commit"] = args.commit.lower()
    if args.apk is None or not args.apk.is_file():
        raise Blocked("Supply the exact APK under test")
    if not zipfile.is_zipfile(args.apk):
        raise Blocked("The supplied APK is not a ZIP/APK archive")
    with zipfile.ZipFile(args.apk) as archive:
        if "AndroidManifest.xml" not in archive.namelist():
            raise Blocked("APK manifest not found")
    report["apk_sha256"] = sha256(args.apk)
    if args.receiver:
        if not args.receiver.is_file():
            raise Blocked("Receiver artifact not found")
        report["receiver_sha256"] = sha256(args.receiver)
    if platform.system() != "Windows":
        raise Blocked("Focused Windows keyboard capture requires Windows")
    if not shutil.which("adb"):
        raise Blocked("adb is not on PATH; an already authorized Android debug connection is required")
    devices = [line.split() for line in command("adb", "devices").splitlines()[1:] if line.strip()]
    if len(devices) != 1 or len(devices[0]) < 2 or devices[0][1] != "device":
        raise Blocked("Connect exactly one already authorized Android device")
    adb = ("adb", "-s", devices[0][0])
    def shell(*a):
        return command(*adb, "shell", *a)
    paths = shell("pm", "path", PACKAGE).splitlines()
    if len(paths) != 1 or not paths[0].startswith("package:"):
        raise Blocked("Expected one installed standalone CodexMacro APK")
    actual = shell("sha256sum", paths[0].removeprefix("package:")).split()
    if not actual or actual[0].lower() != report["apk_sha256"]:
        raise Blocked("Installed APK hash unavailable or different from supplied artifact")
    report["installed_apk_sha256"] = actual[0]
    report["android"] = {"model": shell("getprop", "ro.product.model"),
                         "version": shell("getprop", "ro.build.version.release")}
    return adb


def drive(adb, report):
    try:
        import tkinter as tk
        window = tk.Tk()
    except Exception:
        raise Blocked("A local interactive Tk window is unavailable") from None
    # Compare the foreground top-level HWND, not just Tk's remembered focus.
    import ctypes
    from ctypes import wintypes
    user32 = ctypes.windll.user32
    user32.GetForegroundWindow.restype = wintypes.HWND
    user32.GetAncestor.argtypes = (wintypes.HWND, wintypes.UINT)
    user32.GetAncestor.restype = wintypes.HWND
    window.update_idletasks()
    hwnd = user32.GetAncestor(window.winfo_id(), 2)  # GA_ROOT
    def active():
        return bool(hwnd and user32.GetForegroundWindow() == hwnd and window.focus_get() == window)

    events = []
    result = {"status": "BLOCKED", "reason": "Capture not completed"}
    armed = False
    def finish(status, reason):
        nonlocal armed
        armed = False
        if result["reason"] != "Capture not completed":
            return
        result.update(status=status, reason=reason)
        window.quit()
    def key(event, direction):
        if armed:
            if not active():
                finish("BLOCKED", "Capture window lost focus; discard run")
                return "break"
            # Never store user text; all other key types are collapsed.
            category = event.keysym if event.keysym in ("Tab", "Return", "KP_Enter") else "Other"
            if event.state & (0x01 | 0x04 | 0x20000):
                category = "Other"
            events.append(f"{direction}:{category}")
            if category != "Tab":
                finish("FAIL", "Unexpected key (including Enter or a modifier)")
        return "break"
    def focus_lost(_):
        if armed and not active():
            finish("BLOCKED", "Capture window lost focus; discard run")
    def complete():
        if not active():
            finish("BLOCKED", "Capture window lost focus; discard run")
            return
        finish("PASS" if classify(events) else "FAIL",
               "Exactly one Tab down/up observed" if classify(events) else "Missing, repeated, or wrong key")
    def start():
        nonlocal armed
        if not active():
            finish("BLOCKED", "Capture window must be focused")
            return
        try:
            xy = find_tab(command(*adb, "shell", "uiautomator", "dump", "/dev/tty"))
            window.update()
            if not active() or result["reason"] != "Capture not completed":
                finish("BLOCKED", "Capture window no longer focused")
                return
            armed = True
            # The UI dump is read-only. Dispatch only after checking focus again.
            # Keep processing focus/keypress events while the single ADB tap is in flight.
            # Cancellation cannot undo a touch already dispatched to Android.
            with subprocess.Popen((*adb, "shell", "input", "tap", *xy),
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as proc:
                deadline = time.monotonic() + 5
                while proc.poll() is None:
                    window.update()
                    if not active() or not armed:
                        proc.terminate()
                        finish("BLOCKED", "Focus lost or capture cancelled during tap; discard run")
                        return
                    if time.monotonic() >= deadline:
                        proc.terminate()
                        finish("BLOCKED", "ADB tap timed out; discard run")
                        return
                    time.sleep(0.02)
                if proc.returncode != 0:
                    finish("BLOCKED", "ADB tap failed")
                    return
            if armed:
                window.after(2000, complete)
        except (Blocked, OSError) as e:
            finish("BLOCKED", str(e))
    window.title("CodexMacro — focused Tab check (not a chat)")
    window.geometry("510x210")
    tk.Label(window, text="Keep this window focused; don't type or touch the phone.\n"
            "Prepare the enabled Tab key on the connected controller.\n"
            "The test taps it once via ADB and checks Windows key down/up.\n"
            "No Codex chat, approval, send, or system setting is changed.").pack(padx=12, pady=16)
    def prepare():
        button.config(state="disabled")
        # Capture on the top-level itself, before the default class/all Tab traversal.
        window.focus_set()
        window.after(300, start)
    button = tk.Button(window, text="Run one safe Tab tap", command=prepare)
    button.pack()
    window.bind("<KeyPress>", lambda e: key(e, "down"))
    window.bind("<KeyRelease>", lambda e: key(e, "up"))
    window.bind("<FocusOut>", focus_lost)
    window.protocol("WM_DELETE_WINDOW", lambda: finish("BLOCKED", "Capture was cancelled"))
    try:
        window.mainloop()
    finally:
        window.destroy()
    report["events"] = events
    report.update(result)


def self_test():
    # Positive and falsifying cases; these are synthetic, never a physical PASS.
    assert classify(["down:Tab", "up:Tab"])
    for bad in ([], ["down:Tab"], ["up:Tab", "down:Tab"],
                ["down:Tab", "up:Tab", "down:Return", "up:Return"],
                ["down:Tab", "down:Tab", "up:Tab"], ["down:Other", "down:Tab", "up:Tab"]):
        assert not classify(bad)
    node = f'<node package="{PACKAGE}" content-desc="Tab" enabled="true" class="android.widget.Button" bounds="[10,20][50,60]"/>'
    wrap = lambda body: '<?xml version="1.0"?><hierarchy>' + body + '</hierarchy>'
    assert find_tab(wrap(node)) == ("30", "40")
    for bad in ("broken", wrap(node + node), wrap(node.replace('enabled="true"', 'enabled="false"')),
                wrap(node.replace(PACKAGE, "another.package")), wrap(node.replace("[10,20][50,60]", "[10,20][10,20]"))):
        try:
            find_tab(bad)
        except Blocked:
            continue
        raise AssertionError("Unsafe UI target was accepted")
    print("PASS synthetic checks only: event sequence and strict Android target lookup; real HID NOT TESTED")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("mode", choices=("self-test", "doctor", "tab"))
    p.add_argument("--commit", help="Source commit of the supplied artifact; not inferred from git HEAD")
    p.add_argument("--apk", type=Path)
    p.add_argument("--receiver", type=Path, help="Optional artifact hash; receiver not needed for Tab")
    p.add_argument("--evidence", type=Path, help="Write a new local JSON receipt (never overwrite)")
    args = p.parse_args()
    if args.mode == "self-test":
        self_test()
        return 0
    if args.evidence and args.evidence.exists():
        p.error("Evidence path already exists; choose a new file")
    report = {"test": "windows-focused-tab-smoke", "utc": dt.datetime.now(dt.timezone.utc).isoformat(),
              "mode": args.mode, "status": "BLOCKED", "codex_chat": "NOT_TESTED",
              "source_provenance": "commit supplied by operator; verify against CI receipt",
              "device_origin": "NOT_AUTHENTICATED: focused Tk key events, not Windows Raw Input or BLE packets"}
    try:
        adb = doctor(args, report)
        if args.mode == "doctor":
            report.update(status="READY", reason="Artifact and device checks passed; focused Windows Tab NOT TESTED")
        else:
            drive(adb, report)
    except (Blocked, OSError, zipfile.BadZipFile) as e:
        report.update(status="BLOCKED", reason=str(e))
    output = json.dumps(report, indent=2, ensure_ascii=True)
    print(output)
    if args.evidence:
        with args.evidence.open("x", encoding="utf-8") as f:
            f.write(output + "\n")
    return {"PASS": 0, "READY": 0, "FAIL": 1, "BLOCKED": 2}[report["status"]]


if __name__ == "__main__":
    sys.exit(main())
