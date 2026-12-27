# Historical receiver text transport (v1 candidate)

> **Historical compatibility only.** This document describes the earlier optional Windows receiver text transport, not the current Android-only local X-ASR/HID product. The current release does not require an EXE or virtual audio cable.

This earlier receiver path required observed receiver capability and an explicitly started recognition session. The receiver did not receive PCM in this mode or submit a prompt.

## Bonded receiver lease

The existing encrypted HELLO/READY/COMMIT exchange establishes the receiver epoch and negotiated GATT payload. A HELLO payload word uses bit 15 as the text-only flag (0x8000); bits 0–14 remain the actual payload, 120–512. A legacy unflagged HELLO is unchanged. Legacy Android's raw 120–512 validation rejects a flagged HELLO, therefore it cannot acknowledge/commit a false native-audio-ready lease when the virtual cable is absent.

A text-only epoch exposes the general authenticated packet capacity but native audio readiness is zero. Native START cannot receive audio READY without an available sink. Native availability is immutable within an epoch: cable installation/removal causes a fresh negotiation, invalidating prior optional action ownership. Local recognition needs the bonded Windows receiver, not VB-CABLE; native PCM still requires it.

## Fixed capability and packets

After COMMIT, receiver capability is `[8, epoch:i32LE, version:1]`. This announces protocol support, not a claim that the current editor supports mutation. The explicit Begin captures and validates the current editor.

Type 9 request/reply header is 19 bytes: `[9, version=1, op:u8, epoch:i32LE, session:i32LE, revision:i32LE, chunkIndex:u16LE, chunkCount:u16LE]`. Session is positive and strictly increasing within the receiver epoch. All control messages and replies carry no payload, index 0/count 1. Replies never echo draft or recognized text.

- Begin 1, revision 0 → Ready 0x81.
- Update 2, next revision → Applied 0x82 only after the complete suffix is verified.
- Finish 3, last acknowledged revision → Finished 0x83 (read-only verification, no send).
- Cancel 4, last acknowledged revision → Cancelled 0x84 only after the exact owned suffix is removed.
- Blocked 0x85 or Unconfirmed 0x86 is terminal. No blind retries, fallback keyboard input or rollback after an unknown provider result.

Update transmits the full ASR-owned suffix, not a diff, command or clipboard content. One revision in flight; client coalesces unsent partials, awaits the terminal reply, then may send its latest suffix. Chunks must arrive sequentially with a single matching count (max 64). Reassembled UTF-8 max 4096 bytes, decoded strictly only after the last chunk, with a bounded 5-second assembly window. The editor lease lasts at most 130 seconds (includes capture and finalization). A mutation request has a bounded 1.5-second worker/deadline gate.

## Ownership and limits

Begin locally retains the observed pure-text base and exact focused main ChatGPT/Codex editor identity. Update compares current draft with base + last verified suffix, replaces only that expected state with base + new suffix, and confirms both ValuePattern and TextPattern. Finish releases ownership without writing. Cancel restores only exact verified base. A changed draft, focus, root, foreground HWND/process or transport generation blocks further changes and preserves observed user edits; disconnect/native competition revokes ownership without deleting existing text.

UI Automation's precheck, SetValue and readback are separate provider operations, not an atomic compare-and-set. A provider call already issued cannot be forcibly canceled, retried or safely rolled back on ambiguity. Real concurrent typing, focus changes, long text, attachment restrictions, and latency must be validated on the actual desktop before enabling this candidate broadly. No draft contents, audio or recognized text are logged or sent back to the phone.

A fresh monotonic authenticated Begin supersedes any older queued intent and awaits the same serial UIA worker. Any already-issued provider call must return before the new positive capture; deadline expiry fails closed. Existing applied text remains part of the new base.

Automated receiver tests cover exact encoding, fragmented Unicode, bounded assembly, order/epoch/identity, mismatch, cancel, timeout, unconfirmed outcomes, shared Clear/stream serialization, native audio isolation, and text-only handshake/sink behavior. They do not demonstrate real desktop transcription or UIA atomicity.
