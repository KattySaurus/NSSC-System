# Stage 0 — Feasibility Report: Rootless Android SSC Bluetooth Transmitter

Date: 2026-12-19
Status: assessed against actual upstream source (all repos cloned to `upstream/`)

## 1. Executive summary

**The project is feasible without root, with three material risks that must be
resolved by prototype, not by argument:**

| # | Risk | Severity | Mitigation path |
|---|------|----------|-----------------|
| R1 | USB Bluetooth dongles that expose raw HCI over USB and behave well under Android's USB host stack are not universal. Some need firmware upload or vendor commands. | **High** (gates everything) | Stage 1 prototype + hardware compatibility table before any further work |
| R2 | Bumble has no official support for running on Android OS. It runs on CPython ≥ 3.11, pure Python + `cryptography`. Chaquopy is the candidate embedding; Bumble's own `pyproject.toml` already carries `platform_system=='Android'` markers and references Chaquopy's cryptography wheels, so embedding has precedent — but the A2DP source + USB path is unproven on-device. | **High** | Stage 2 prototype: boot Bumble under Chaquopy on the REDMAGIC, run HCI loopback, then attach the real adapter |
| R3 | Whether Galaxy Buds4 Pro will accept a vendor SSC configuration from a non-Samsung source stack. Samsung phones negotiate SSC only with each other; the buds' acceptance of third-party SSC config is the core unknown of this whole project. | **High** (project-defining) | Stage 5. Evidence exists that the buds decode frames correctly (ssc-uhq decoder verifies over-the-air phone frames), and Buds3 Pro were driven to UHQ from Linux (ssc-uhq project, F41/F46-F47 — user-reported clean playback). This strongly suggests Buds accept SSC from non-Samsung stacks, but Buds4 Pro + our stack must be tested. |

Supporting facts that make this realistic:

- **The encoder problem is solved.** `WillyBilly06/samsung-ssc-encoder` (BSD-3-Clause, pure C99, libm only)
  produces frames bit-compatible with Samsung's own encoder across all modes (SSC 44.1/48k 16-bit,
  HiFi 48k 24-bit, UHQ 96k 24-bit) and all 14 bitrates (88–886 kbps), verified over ~34,600 frames
  with 0 mismatches. BlueCaster — an independent working transmitter — uses **this same encoder**.
- **The protocol is documented.** `ashenzar/ssc-uhq` reverse-engineered Samsung's stack
  (S26U `libbluetooth_jni.so`) and documents the vendor codec information element, capability
  negotiation, UHQ2 config byte, encoder input scaling and packetisation with captured evidence.
- **The Bluetooth host exists.** Bumble (Apache-2.0) has a complete HCI host, BR/EDR + LE, L2CAP,
  SDP, AVDTP with a **source** role (`examples/run_a2dp_source.py`, `MediaCodecCapabilities`,
  `Protocol.add_source`) including a `VendorSpecificMediaCodecInformation` class that SSC extends
  the same way the Opus-over-A2DP codec does.
- **No Samsung code is needed or used anywhere.** The encoder is a clean-room-style reimplementation
  from the bitstream + Opus 1.1 CELT (BSD). No proprietary blobs are redistributed.

## 2. Repository assessment

### 2.1 google/bumble — Bluetooth host stack  → **ADOPT (primary stack)**

- Licence: **Apache-2.0**. Python ≥ 3.11, pure Python. Runtime deps: `cryptography`,
  `pyee`, `click`, `prompt_toolkit`, `websockets`, `pyserial` (serial transport only).
  asyncio is stdlib. No native extensions except inside `cryptography` (Rust/C —Chaquo publishes
  Android wheels for it, per Bumble's pyproject comments).
- `bumble/a2dp.py` — codec information classes: SBC, AAC, `VendorSpecificMediaCodecInformation`
  (generic vendor SEF: company id + codec id + codec-specific bytes) and `OpusMediaCodecInformation`
  as a worked example of subclassing it. **SSC support = one subclass + one packet source**, same
  pattern. Sbc/Aac/Opus `*PacketSource` classes show the RTP/media pump pattern.
- `bumble/avdtp.py` — AVDTP signalling with source support (`Listener`, `Protocol.add_source`,
  `MediaPacketPump`).
- `examples/run_a2dp_source.py` — working SBC **source** example (SDP records, capability
  advertisement, stream start, media pump). This is the Stage 4 starting point.
- `bumble/transport/` — includes `usb.py` (libusb1-based, full HCI-over-USB incl. SCO isochronous
  handling) and `pyusb.py`. **Neither is usable on a non-rooted phone**: libusb needs kernel
  device access which Android apps don't have. We need a custom transport (see §3.3).
- `bumble/pairing.py` — pairing delegate framework; BR/EDR (Classic) IO capability mapping exists.
  Classic SSP pairing must be validated against the Buds in Stage 3 (flagged gap, not a known blocker).
- Docs `platforms/android.md`: explicitly says Bumble-on-Android-OS is not an official use case
  (docs target the emulator). Stage 2 is the experiment that changes this.
- Missing/incomplete for our use: SSC codec class, SSC packet source, Android USB transport,
  SBC encoder (Bumble has SBC *parsers/decoders* only — a small native SBC encoder is needed for
  Stage 4; there are compact C SBC encoders available, or we write one — it's a well-specified,
  ~600-line codec).

### 2.2 WillyBilly06/samsung-ssc-encoder — SSC encoder → **ADOPT (primary encoder)**

- Licence: **BSD-3-Clause** (with Opus 1.1 CELT copyright notices; royalty-free patent grants
  noted for Xiph/Microsoft/Broadcom). Clean for incorporation.
- Pure C99, only libm, no global state, no allocation after `ssc_encoder_create`.
  ~125–170× realtime on a desktop core — trivially fast enough for ARM64 phone.
- API (from `include/ssc_encoder.h`):
  - `ssc_encoder_create(rate)` — rate ∈ {44100, 48000, 96000}
  - `ssc_encode(enc, int16_pcm, bitrate, flags, out, cap)` → bytes written — one 864-sample stereo frame
  - `ssc_encode_s32(...)` — 24-bit-in-int32 (HiFi/UHQ), `ssc_encode_float(...)`
  - `ssc_encoder_frame_bytes(rate, bitrate)`, `ssc_encoder_bitrate()`, `ssc_encoder_reset()`,
    `ssc_encoder_last_frame_info()`
  - Bitrate may change per frame (adaptive). Codec delay 108 samples.
- CMake build; trivially portable to Android NDK (no configure scripts, no platform code).
- Tests: `tests/run_tests.py` + `ssc_conformance.c` + reference vectors, including a bundled
  bit-exact decoder copy. We will run these as a build-time/CI gate (desktop) and a staged
  on-device validation.
- Modes (verified against README + ssc-uhq findings):
  | Mode | Rate/depth | A2DP flag bits | Bitrates | Frame bytes (incl. 4-byte header) |
  |---|---|---|---|---|
  | SSC | 44.1/48 kHz 16-bit | 0x20 / 0x10 (+0x08) | 88/128/192k | 224/244/324/484... |
  | HiFi | 48 kHz 24-bit | 0x04 (+0x08) | 88/128/192k | same table |
  | UHQ v2 | 96 kHz 24-bit | 0x02 (+0x08) | 152/291/584k | 174/330/660 (E-mode frames) |
  | UHQ legacy | 96 kHz 24-bit | 0x80 | 328k | 2 frames/packet |

### 2.3 ashenzar/ssc-uhq — protocol research → **REFERENCE ONLY**

Value extracted (already incorporated into this plan):

- **Vendor codec information element**: company id `0x000075` (SIG-registered, 3 bytes LE `75 00 00`),
  codec id `0x0103` (2 bytes LE `03 01`), then 1 codec-specific byte.
- **Config byte semantics** (from Samsung stack disassembly + PipeWire plugin cross-check):
  - `0x02` = UHQ (96 kHz, 24-bit path), `0x04` = HiFi, `0x10` = 48 kHz, `0x20` = 44.1 kHz,
    `0x08` = "no bitrate limitation" (echoed back in the accepted configuration).
  - Samsung phone advertises source caps `0x2e`; UHQ2 config is `0x0e` (basic_48k | hifi | uhq2).
  - Buds3 Pro sink capability byte observed: `0x3e`; capability bit 3 ⇒ encoder `bits=34`
    (a mode flag, **not** PCM depth) and this measurably improves output.
- **UHQ bitrates**: 584/291/152 kbps (not 442/250). Real maximum over classic A2DP is 584k.
- **Packetisation**: one 864-sample frame per RTP packet at UHQ-584 (660-byte E-mode frames,
  111 packets/s); two frames overflowed the ~1005 B negotiated MTU on the tested device.
- **Encoder behaviour**: pure codec, does not resample; input scaling matters (2^23 nominal for
  24-bit paths, 2^15 for 16-bit basic paths — feeding hot causes the in-encoder limiter to ride);
  codec delay 108 samples.
- **Negotiation asymmetry**: Samsung buds answer a phone-initiated connection with config `0x0c`
  (basic 48k) unless the *source* advertises/sends UHQ2 — i.e. our source must originate the
  connection and push `0x0e`. Linux (PipeWire) achieves UHQ because it always starts the connection.
- The A51 experiment (rooted, patched system stack) proves the *buds* accept UHQ from a modified
  non-flagship phone; it says nothing about REDMAGIC OS. Irrelevant to our rootless design except
  as evidence the buds are not hard-locked to flagship phones.
- Licence: repo mixes libopus-derived patched encoder (BSD-inherited) and Samsung-derived
  disassembly notes. **We take facts (protocol values, findings), not code.**

### 2.4 lori28167/SamsungScalableCodec-linux — alternative encoder → **REFERENCE ONLY**

- Licence: **GPLv3** — cannot incorporate. Used to confirm:
  vendor/codec IDs and config byte semantics independently (matches §2.3), PipeWire plugin
  structure (caps → config select → encode → ABR queue), and CELT-based implementation approach.
- Its PipeWire plugin implements ABR (bitrate reduction/increase with cooldown/hold constants) —
  a good model for our adaptive bitrate later.

### 2.5 SeiyaFunaokaJP/BlueCaster — working transmitter → **REFERENCE ONLY**

- Dual-licensed Apache-2.0/MIT source, but bundles **BTstack v1.8.3** (non-commercial binary
  terms) and other components; distributed binaries are personal-use only. Nothing is copied.
- Confirms the architecture we plan: adapter ownership via raw HCI, own host stack, SSC via
  `extern/ssc-enc` = **the same WillyBilly06/samsung-ssc-encoder** (verified in `.gitmodules`),
  codec negotiation, bitrate control.
- Its `docs/clean-room.md` process (facts vs. code separation) is a good model we adopt.

## 3. Architecture

```
┌──────────────────────────── Android app (rootless) ────────────────────────────┐
│  Kotlin UI (Compose)                                                            │
│    ├─ adapter list / USB permission / connect                                   │
│    ├─ codec + bitrate + mode selectors (shows NEGOTIATED config)                │
│    └─ telemetry (bitrate, underruns, latency)                                   │
│  Foreground Service "BtTransmitterService"                                      │
│    ├─ UsbHciTransport (Kotlin)                                                  │
│    │    UsbManager → claim interface → bulk IN/OUT threads → HCI bytes          │
│    └─ Python bridge ──────────────┐                                             │
│         Chaquopy CPython 3.11+   │ HCI octets (JNI / blocking queues)           │
│         ┌─────────────────────────▼─────────────────────────┐                   │
│         │ Bumble (vendored, Apache-2.0)                     │                   │
│         │  Device → Host → L2CAP → AVDTP → A2DP Source      │                   │
│         │  + ssc.py: SscMediaCodecInformation(vendor 0x75,  │                   │
│         |    codec 0x0103) + SscPacketSource                │                   │
│         └───────────────┬───────────────────────────────────┘                   │
│                         │ SSC frames (via JNI callback)                         │
│  ┌──────────────────────▼──────────────────────┐                                │
│  │ libssc_encoder.so (NDK, C, BSD-3)           │                                │
│  │  samsung-ssc-encoder + thin JNI shim        │                                │
│  │  + resampler (44.1↔48→96k) + SBC enc (Stage4)│                               │
│  └─────────────────────────────────────────────┘                                │
│  Audio source: app-local playback (Stage ≤6) → AudioPlaybackCapture (Stage 7)  │
└───────────────────────────────┬─────────────────────────────────────────────────┘
                                │ USB-C OTG
                    ┌───────────▼───────────┐   A2DP/BR-EDR (SSC)   ┌────────────┐
                    │ USB Bluetooth adapter │◄─────────────────────►│ Buds4 Pro  │
                    │ (raw HCI over USB)    │                       └────────────┘
                    └───────────────────────┘
   Phone's built-in Bluetooth is NOT touched: separate controller, separate stack,
   no Android Bluetooth API used at all.
```

### 3.1 Component separation (as required)
1. **Bluetooth host** = vendored Bumble (Python), patched only additively (new files, no upstream edits where possible).
2. **SSC encoder** = standalone NDK library + JNI; zero knowledge of Bumble.
3. **USB transport** = Kotlin class owning UsbDeviceConnection; speaks raw HCI octets; zero knowledge of SSC/A2DP.
4. **Bridge** = byte-queue pair between (3) and Bumble's `Transport` interface.
5. **Audio pipeline** = PCM producer → native resampler → encoder → frames → Python packet source → L2CAP.

### 3.2 Why Chaquopy over hand-rolled CPython embedding
- Bumble is pure Python; Chaquopy provides CPython + pip wheels + Kotlin/Java interop out of the box,
  and Bumble upstream already anticipates it (Android markers in pyproject.toml).
- Hand-embedding CPython via NDK is the fallback if Chaquopy hits a wall (e.g. `cryptography`
  wheel incompatibility) — the transport bridge design (§3.3) works with either, since the bridge
  can also be a local socket.
- Chaquopy licence must be verified before shipping (not yet confirmed from primary source;
  its distribution channel is Google Maven `com.chaquo.python:gradle`). **Action item.**
  Even in the worst case (plugin is GPL), the plugin is a build-time tool; runtime artefacts are
  CPython (PSF) + our code. Verify and record.

### 3.3 USB transport bridge (Stage 1 deliverable)
- Bumble's `usb.py`/`pyusb.py` are unusable on-device (no libusb access without root). Bumble's
  `Transport` abstraction (`bumble/transport/common.py`: HCI source/sink octet streams) is the seam:
  we implement a `Transport` whose source/sink are fed by Kotlin `UsbDeviceConnection.bulkTransfer`
  on dedicated threads, crossing via Chaquopy Java↔Python calls or a loopback socket.
- Adapter init: standard HCI reset → read local info → set events → (per-chipset vendor init if the
  compatibility table demands it). Discovery/inquiry, pairing (SSP), ACL to the buds, AVDTP.

### 3.4 Android permissions/APIs needed
- `android.permission.USB_HOST` (implied), USB device permission intent (runtime, per-device),
  `UsbManager.requestPermission`, foreground service (`foregroundServiceType` — none of the special
  types apply; it's a data service), battery-optimisation exemption optional.
- No Bluetooth permissions at all — we never touch Android's BT stack. (This also means no
  BLUETOOTH_SCAN/CONNECT/BLUETOOTH_PRIVILEGED, no location.)
- Stage 7: `AudioPlaybackCaptureConfiguration` + MediaProjection consent; restricted for
  secure/protected usage; some apps set `allowPlaybackCapture=false`. System-wide capture
  **cannot** be guaranteed without root — documented limitation, app-local audio stays supported.

## 4. SSC over A2DP — verified protocol facts (from source, not assumption)

- AVDTP media codec type = vendor specific (`0xFF`); codec information element:
  `company_id 0x000075` + `codec_id 0x0103` + 1 config byte.
- Capabilities (source advertises): config byte with supported mode bits, e.g.
  `0x2e = 0x20|0x08|0x04|0x02`-family per ssc-uhq (§2.3); accepted configuration echoes rate bit +
  `0x08` if sink set it.
- Frames: 864 samples/frame; sizes per §2.2 table; header 4 bytes; UHQ uses E-mode frames.
- RTP media payload = SSC frame(s); 1 frame/packet at UHQ-584 (MTU permitting); timestamp
  increment 864 samples.
- Codec delay 108 samples; encoder input nominal levels per mode (§2.3).
- **Not hardcoded**: Stage 5 verifies every byte against (a) encoder repo conformance vectors and
  (b) a live AVDTP negotiation capture from our own stack before claiming success.

## 5. Blockers and open questions (ranked)

1. **[Gates Stage 1] Adapter hardware.** No specific dongle chosen yet. Requirements: standard
   USB HCI class (or known vendor commands), no mandatory firmware upload for basic mode, stable
   bulk endpoints. Candidates to test: classic CSR8510/BC01-type dongles? (Older = simpler but BR/EDR 4.x,
   fine for A2DP.) Also Realtek/Intel USB dongles that are "Windows-only" via MS transport wrappers —
   must be avoided. The compatibility table (§6 of the plan) is the gate.
2. **[Gates Stage 2] Bumble on Chaquopy.** `cryptography` wheel availability for the Chaquopy
   Python/ABI combo; asyncio loop inside an Android service; app background limits (foreground
   service + wake care). Prototype will answer in days, not weeks.
3. **[Gates Stage 5] Buds4 Pro acceptance of our vendor config.** Mitigated by strong circumstantial
   evidence (Buds3 Pro from Linux works; buds decode third-party frames) but must be tested. Fallback
   ladder: UHQ `0x02` → basic SSC 48k `0x10|0x08` → SBC-XQ/AAC if buds reject vendor config entirely
   (in which case the project's headline goal fails and we report that honestly).
4. **[Stage 3] BR/EDR pairing completeness in Bumble.** SSP with buds (JUST WORKS or numeric
   comparison?) needs validation; `pairing.py` maps classic IO capabilities but classic flows are
   less exercised than LE. Gap-fill is bounded work.
5. **[Stage 4] No SBC encoder in Bumble.** Need a compact C SBC encoder (spec is public; ~few hundred
   lines; or port an existing permissively-licensed one after licence audit).
6. **[Stage 7] Playback capture restrictions** — inherent Android limitation, document honestly.
7. **Chaquopy licence verification** — action item before release.
8. **Latency** — SSC adds 108-sample codec delay + jitter buffer; measure, don't assume.

## 6. Licence summary (what ships in the APK)

| Component | Licence | Ships? | Notes |
|---|---|---|---|
| Our Kotlin/C/Python glue | proprietary/personal | yes | |
| samsung-ssc-encoder | BSD-3 (+Opus notices) | yes | retain notices; royalty-free patent grants apply |
| Bumble | Apache-2.0 | yes (vendored) | NOTICE file required |
| Chaquopy runtime | verify (PSF for CPython) | yes | action item |
| cryptography | Apache-2.0/BSD-3 (Rust) | maybe ( Chaquopy wheel) | needed for Bumble crypto |
| BTstack (BlueCaster) | non-commercial | **no** | reference only |
| SamsungScalableCodec-linux | GPLv3 | **no** | reference only |
| ssc-uhq | mixed | **no code** | facts only |
| Samsung libScalable_Encoder.so | proprietary | **never** | not needed |

## 7. Implementation plan (next actions)

- **Stage 1 (now):** Android app `hci-probe`: USB device attach broadcast → permission flow →
  full descriptor dump → identify BT HCI interface (class E0/01/01 or known VID/PID) → claim →
  HCI_Reset + Read_Local_Version_Information + Read_Bd_Address → event log view. Evidence: logs
  from the REDMAGIC with a real dongle. **User action needed: dongle + OTG + adb.**
- **Stage 2:** Chaquopy hello-Bumble: run `Device` with a virtual/loopback transport on-device,
  then swap in the UsbHciTransport bridge; prove inquiry works.
- **Stage 3:** pairing + connection to Buds4 Pro over the external adapter (own stack only).
- **Stage 4:** SBC source streaming (native SBC encoder + generated tone first).
- **Stage 5:** SSC: vendor SEF class in Bumble + JNI encoder + packetisation; verify negotiation
  dumps + audible audio.
- **Stage 6:** HiFi/UHQ modes with per-mode validation (negotiated config, actual rate, bitrate).
- **Stage 7:** AudioPlaybackCapture + latency measurement.
- **Stage 8:** full UI (only after 4–6 are solid).

Evidence discipline: every milestone lands logs/artifacts under `evidence/stageN/`, and this repo's
STATUS.md distinguishes *implemented / compiled / simulated / hardware-tested / end-to-end verified*.