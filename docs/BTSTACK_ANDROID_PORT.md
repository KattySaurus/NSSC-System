# BTstack Android host-stack port

Status: **integration branch started; BTstack source pinned; no Android runtime integration or hardware success claimed yet.**

## Decision

NSSC will prototype **BTstack v1.8.3-39-g9edb5d82e** as its Classic Bluetooth host stack, replacing the hand-written HCI/L2CAP/AVDTP/A2DP protocol path if the prototype passes the gates below.

The pinned upstream is BlueKitchen's BTstack at commit `9edb5d82ea6ec4466a393415d65030929330acdf`, matching the BTstack revision documented by BlueCaster. The source is included as a Git submodule at `upstream/btstack`; it is not copied or modified in this first commit.

## Why BTstack

- BTstack implements HCI, L2CAP, SDP, AVDTP and A2DP, avoiding NSSC maintaining its own signalling state machines.
- BlueCaster uses the same BTstack revision with a user-mode USB HCI transport and documents the protocol flow that NSSC needs.
- BTstack exposes a transport interface (`hci_transport_t`) so NSSC can retain Android's USB Host API and supply a platform-specific transport.
- The BTstack licence permits personal, non-commercial use. This branch is for the user's personal, non-commercial project. Preserve upstream copyright and licence notices, and ship the licence with any binary.

## Important distinction: CrossC versus BlueCaster

The current CrossC repository is not a BTstack-based Android host stack. CrossC's current implementation is Rust and uses its own AVDTP implementation; its Windows architecture relies on a Windows driver to expose the L2CAP channel. CrossC remains the strongest **Buds4 Pro SSC interoperability reference** (including measured capability byte `0x3E`), but BlueCaster is the direct BTstack integration reference.

## Proposed Android architecture

1. **Kotlin USB ownership remains.** `UsbManager`, permission flow, interface claim, endpoint selection and USB transfer lifecycle stay in NSSC. The external Realtek adapter remains isolated from Android's built-in Bluetooth.
2. **Native BTstack host.** Compile BTstack C sources with the Android NDK for arm64-v8a. Use BTstack's own HCI, L2CAP, SDP, AVDTP and A2DP implementations.
3. **Custom Android USB HCI transport.** Implement BTstack's `hci_transport_t` contract as a narrow JNI bridge. BTstack's POSIX H2/libusb transport cannot simply be used with Android's app-scoped `UsbDeviceConnection`; the app must continue using the USB handle it has permission to own.
4. **Single-threaded stack execution.** Run BTstack's run loop and all stack callbacks on one dedicated native thread. Kotlin USB reader threads deliver complete HCI event/ACL packets into a thread-safe ingress queue; the native transport schedules packet processing on the BTstack thread. Native sends are handed to Kotlin's existing command/ACL writers.
5. **SSC integration.** Keep the existing clean-room SSC encoder. Add the SSC vendor codec information element (company `0x000075`, codec `0x0103`) and packet source to the BTstack A2DP source. Do not alter encoder modes or bitrate until negotiation and playback are verified.
6. **Pairing persistence.** Use BTstack's link-key database with an NSSC-backed persistent store. Do not reuse Android's system Bluetooth bond database or export keys from the OS.

## Migration strategy

- Keep the current Kotlin HCI/L2CAP implementation intact during the prototype.
- Add BTstack behind a separate experimental backend switch; do not let both stacks own the USB adapter simultaneously.
- First prove native library compilation and run-loop/transport tests without a physical peer.
- Then prove HCI reset, controller information, inquiry, pairing and encrypted ACL connection with the Realtek adapter.
- Then prove PSM 0x0019 L2CAP, AVDTP Discover, GetCapabilities, SetConfiguration, Open and Start with the Buds4 Pro.
- Finally verify audible SSC playback, reconnect after case close/open, and the 48 kHz and UHQ modes independently.
- Only after the BTstack backend passes hardware tests should the legacy protocol implementation be retired.

## Risks and gates

- **Android transport:** USB bulk/interrupt I/O is asynchronous and app-owned. JNI must not call BTstack from arbitrary USB reader threads.
- **Controller initialisation:** Realtek firmware/vendor initialisation may be needed. Reuse BlueCaster's documented chipset handling only after verifying which commands apply to VID:PID `0BDA:A728`; do not blindly upload firmware or replay Windows-specific sequences.
- **Build footprint:** Compile only Classic Bluetooth and the required profiles; exclude unrelated LE/audio features where BTstack configuration permits.
- **Licence:** BTstack's additional non-commercial clause is stricter than ordinary BSD-3-Clause. Personal, non-commercial use is the intended scope. A future commercial purpose would require a separate commercial licence.
- **Evidence:** CI compilation is not hardware proof. No build or protocol milestone is called successful until its specific evidence is recorded in `STATUS.md`.

## Upstream references

- BTstack: https://github.com/bluekitchen/btstack
- Pinned BTstack commit: https://github.com/bluekitchen/btstack/commit/9edb5d82ea6ec4466a393415d65030929330acdf
- BlueCaster: https://github.com/SeiyaFunaokaJP/BlueCaster
- CrossC Buds model matrix: https://github.com/mrquantumoff/crossc/blob/master/docs/MODELS.md
