# SSC project research and NSSC integration

Research snapshot: 2026-12-20. This document preserves the investigation and hardware-trace state from that date; it is not a live status report. **NSSC Player v1.0.0 now implements all four selectable SSC profiles:** Standard 44.1 kHz/16-bit, Standard 48 kHz/16-bit, HiFi 48 kHz/24-bit and UHQ v2 96 kHz/24-bit. See the repository README and `docs/HARDWARE_COMPAT.md` for current user-facing support and requirements.

## Objective

Build one rootless Android A2DP source that uses the user's USB Bluetooth HCI adapter and negotiates Samsung SSC with Galaxy Buds4 Pro. Keep the existing USB HCI, pairing, authentication and encryption implementation. Reuse portable, properly licensed protocol and codec work; do not transplant platform-specific drivers or proprietary Samsung binaries.

## Projects compared

| Project | What it contributes / evidence | What NSSC uses | What is not suitable to copy |
|---|---|---|---|
| [crossc](https://github.com/mrquantumoff/crossc) | AVDTP 1.3 codec, fragmentation/reassembly, capability TLVs, SSC parsing, SEP probing, stream state and RTP. Its compatibility matrix reports real Galaxy Buds4 Pro (SM-R640) playback in SSC HiFi and UHQ, capability byte 0x3E; it documents a 1005-byte Buds4 Pro media MTU. | Primary Buds4 Pro interoperability reference. NSSC now follows its SEP/capability probe order, capability-aware configuration, AVDTP peer handling, media MTU and packet policy. | Windows KMDF/ACX driver and service are platform-specific. The AVDTP crate is portable Rust no_std, but adding a Rust/JNI subsystem solely for it would add complexity; its protocol behaviour has been adapted into the existing Kotlin stack instead. |
| [BlueCaster](https://github.com/SeiyaFunaokaJP/BlueCaster) | Windows A2DP source using BTstack, with SSC encoder wrapper, audio-format handling, bitrate policy and packetization. Its documented hardware testing is on Buds2 Pro, not Buds4 Pro. Its 96 kHz policy aggregates two SSC frames at 152/291 kbps and sends one at 584 kbps; timestamps advance per packet. | Behavioural reference for packet grouping, packet timing, float PCM and bitrate ladder. | Do not import BTstack: BlueCaster's own licence notes a personal/non-commercial restriction on its BTstack-linked binary. NSSC already has its own USB HCI/L2CAP host. |
| [SSCOnWindows](https://github.com/imheehee/SSCOnWindows) | MIT-licensed Windows application using BTstack; useful codec policy, remote capability reporting, PCM capture and 48-to-96 kHz upsampling. | Reference for capability reporting and source-side resampling. | Its extracted Samsung libScalable_Encoder.so is proprietary and used through a WSL/Qiling daemon. Do not bundle it. BTstack also has a separate non-commercial licence. |
| [openssc](https://github.com/sachk/openssc) | PipeWire/BlueZ SSC codec experiments and configuration/capability notes. Its README says its experimental payload is not bit-exact Samsung SSC. | Cross-check flag meanings and the 0x0C/0x0E configuration variants. | Not a proven Buds4 Pro encoder. Do not substitute its experimental payload for NSSC's existing encoder. |
| [SamsungScalableCodec-linux](https://github.com/lori28167/SamsungScalableCodec-linux) | GPL-3.0 PipeWire/BlueZ codec experiment; useful independent Linux interoperability research, with Buds3 Pro standard-SSC testing reported. It is not a standalone Android USB Bluetooth host. | Reference only; compare its capability and A2DP behaviour when diagnosing edge cases. | GPL-3.0 code is not being incorporated into NSSC, and it does not provide stronger Buds4 Pro evidence than crossc. |
| [ssc-uhq](https://github.com/ashenzar/ssc-uhq) | Android/Samsung-stack UHQ reverse-engineering notes: 96 kHz/584 kbps packet timing, 1005-byte media MTU, and Samsung-private encoder initialization details. | Cross-check the UHQ media path and the reason 886 kbps is excluded (frame plus RTP header exceeds the 1005-byte media MTU). | It modifies/uses the Samsung Android stack and proprietary encoder path; it is not a rootless USB-host implementation. Its private encoder parameter called bits=34 is not a wire-format bit depth and is not directly applicable to the open-source C encoder used by NSSC. |
| [samsung-ssc-encoder](https://github.com/WillyBilly06/samsung-ssc-encoder) | Portable C99 encoder, bitstream-checked against Samsung output, with int16, s32 and float input APIs. BSD-3-Clause plus included CELT/libopus-derived notices. | Keep NSSC's existing vendored encoder. JNI and Kotlin now expose ssc_encode_float so the 24-bit modes can use float PCM. | Do not replace it with Samsung's proprietary extracted binary. Retain the upstream licence and attribution. |
| [samsung-ssc-decoder](https://github.com/WillyBilly06/samsung-ssc-decoder) | Open-source decoder and reference material useful for validating encoded frames. | Potential offline/test oracle; not needed in the Android transmit path. | No reason to add a decoder to the production APK. |
| [Bumble](https://github.com/google/bumble) | Apache-2.0 Python Bluetooth host stack and useful protocol reference. | Reference for HCI/L2CAP/AVDTP semantics and possible external test harness. | Not a drop-in Android/Kotlin library; embedding Python would be a poor fit for NSSC. |
| [Android/AOSP Bluetooth](https://android.googlesource.com/platform/packages/modules/Bluetooth/) | Android's Bluetooth host and profile implementation. | Cross-check protocol semantics. | The built-in Android stack cannot simply become the host for this separate USB adapter. |

## Integration now in NSSC

### USB HCI and L2CAP

- Keep NSSC's USB HCI transport, inquiry, SSP pairing, authentication and encryption.
- Keep AVDTP signalling and media channels on the standard PSM 0x0019. The earlier alternate media PSM fallback has been removed.
- Separate the default L2CAP MTU (672) from the adapter's outgoing capability. This adapter reports an HCI ACL data MTU of 1021 bytes, giving an L2CAP SDU ceiling of 1017 bytes after the 4-byte L2CAP header.
- A peer Configure Request advertising MTU 679 should receive an accepted response reporting 679, not 672. The old code incorrectly treated the default MTU as the controller's maximum outgoing MTU.
- Request 1005 bytes for the media channel, matching crossc's Buds4 Pro air-capture observation. The negotiated peer MTU still controls actual packet size.

### AVDTP

- Probe every audio sink SEP, not just the first free audio sink.
- Request GET_ALL_CAPABILITIES first and fall back to GET_CAPABILITIES for older sinks.
- Prefer a free SSC SEP; if all SSC SEPs are marked in-use, still attempt the first SSC candidate because some buds report stale in-use state.
- Parse capability TLVs strictly; malformed/truncated responses fail visibly rather than silently accepting partial capabilities.
- Reassemble single/start/continue/end AVDTP packets with matching transaction label and message type.
- Expose NSSC's local source SEP and answer peer Discover, GetCapabilities, GetAllCapabilities, GetConfiguration, DelayReport, Start, Suspend, Close and Abort commands. Unsupported commands receive signal-appropriate rejection/general-reject responses.
- Include Delay Reporting in SET_CONFIGURATION only when the sink advertises it.

### SSC mode selection and RTP

The mode flag shown below is the required capability bit. NSSC adds optional bit 0x08 only when the sink advertises it. For the Buds4 Pro capability byte 0x3E, the resolved configuration values are shown in parentheses.

| Mode | Required flag | Resolved config with caps 0x3E | PCM path | Bitrate ladder (top first) |
|---|---:|---:|---|---|
| Plain SSC 44.1 kHz | 0x20 | 0x28 | 16-bit | 229 / 128 / 88 kbps |
| Plain SSC 48 kHz | 0x10 | 0x18 | 16-bit | 229 / 128 / 88 kbps |
| SSC HiFi 48 kHz | 0x04 | 0x0C | 24-bit | 229 / 192 / 128 / 88 kbps |
| SSC UHQ v2 96 kHz | 0x02 | 0x0A preferred; 0x0E compatibility retry | 24-bit | 584 / 291 / 152 kbps |

- Capability bit 0x01 means the sink disables UHQ v2; NSSC now refuses UHQ when this bit is set.
- UHQ configuration 0x0A follows crossc's observed Samsung-phone preference. If the sink rejects it, NSSC retries 0x0E only when all compatibility bits are advertised.
- RTP timestamp advances by one per packet, not by 864 PCM samples.
- The configured/top UHQ bitrate uses one SSC frame per RTP packet. When adaptive bitrate drops to 291/152 kbps, NSSC may aggregate two frames if the negotiated media MTU can carry them; otherwise it sends one. Frames are concatenated after the 12-byte RTP header, with no extra A2DP payload header.
- Packet pacing accounts for the number of SSC frames per packet. Adaptive bitrate now considers PCM underruns, USB ACL queue depth and controller ACL credits.
- 886 kbps is omitted because its SSC frame plus the RTP header exceeds the Buds4 Pro's documented 1005-byte media MTU. The selected UHQ ladder follows the more conservative 152/291/584 kbps steps.

### 24-bit PCM and encoder

- NSSC's existing C encoder already supported float input; the JNI wrapper previously exposed only int16.
- JNI and Kotlin now expose ssc_encode_float.
- FilePlayer requests MediaCodec PCM_FLOAT output, resamples in normalized float and falls back to PCM16 if the decoder cannot provide float output.
- The 24-bit modes use the float path. If the source decoder falls back to PCM16, the link can still negotiate SSC HiFi/UHQ, but the source signal itself has only 16-bit precision. Do not claim 24-bit source fidelity unless the decoder actually supplies high-resolution PCM.
- The private bits=34 setting discussed in ssc-uhq belongs to Samsung's proprietary encoder initialization; it is not a Bluetooth capability flag and is not a parameter in the open-source encoder API. NSSC deliberately uses the portable encoder instead.

## Current Buds4 Pro hardware trace interpretation

The 2026-12-20 19:19 trace proves USB HCI initialization, inquiry/name resolution, SSP pairing, authentication, encryption, L2CAP PSM 0x0019 connection, and a successful local Configure Response. It does **not** prove AVDTP or SSC negotiation: the first AVDTP Discover request (transaction label 1, signal 0x01) receives no visible response, and setup times out before SEP discovery.

The trace shows the peer repeatedly issuing final (C=0) L2CAP Configure Requests for local CID 0x0040 with MTU 679. NSSC answers each with a success response and MTU 679. That response matches the L2CAP MTU rule: the response MTU is the actual limit for traffic flowing into the responder, bounded by the request and responder's outgoing capability. The repeated requests are therefore not explained by the old 672-byte response bug; investigate why the peer does not advance to AVDTP.

NSSC now logs small inbound dynamic-channel SDUs and unknown dynamic CIDs. On the next run, check whether the Buds send any data on local CID 0x0040 (AVDTP signaling) or whether a response is addressed to an unexpected CID. This distinguishes an absent remote response from a local channel-routing/drop bug.

The trace also says the selected mode is plain 48 kHz SSC, 229 kbps, config 0x10. That is the app's current selected mode, not a negotiated Buds4 Pro mode: the expected 0x3E capability byte has not yet been read. To verify the highest-quality path, the eventual successful negotiation must select SSC UHQ v2 at 96 kHz/24-bit, config 0x0A (or the documented compatibility retry 0x0E), and then demonstrate audible playback.

BlueCaster's documented capture workflow is a useful model for NSSC's eventual playback verification: retain the AVDTP negotiation and every media packet, then inspect RTP sequence gaps/timestamps, SSC frame headers and frame count, bitrate, and controller ACL-completion counts. BlueCaster can decode captured SSC media to WAV; its documented real-earbud SSC test is Buds2, so it is a packetisation/diagnostic reference rather than independent Buds4 Pro proof. crossc supplies the stronger Buds4 Pro proof (HiFi and UHQ audible), but its public compatibility matrix does not include a downloadable packet-by-packet HCI trace.

## Validation status at the research snapshot

- Pure Kotlin tests cover SSC capability negotiation, UHQ-disable handling, compatibility fallback and RTP frame grouping.
- GitHub Actions runs those tests and assembles the Android APK.
- CI success proves source compilation and the tested policy helpers; it does not independently prove a radio handshake or audible playback.
- Since this snapshot, NSSC Player v1.0.0 has been released with all four selectable SSC profiles documented above. The trace and test sequence below remain useful historical debugging guidance, not a statement that Standard SSC is disabled or that only UHQ is implemented.

The hardware-validation sequence recorded at the time was:

1. AVDTP Discover response received and parsed.
2. Buds4 Pro SSC SEP discovered and capability byte read (expected 0x3E).
3. SET_CONFIGURATION accepted; GET_CONFIGURATION confirms the exact resolved byte.
4. Media L2CAP channel opens with the expected MTU.
5. START accepted and RTP/SSC frames are sent without ACL queue starvation.
6. Audible playback, followed by a verified UHQ 96 kHz/24-bit source and stream test.

That final sentence described the pre-release research state on 2026-12-20. It is retained here as historical context; consult the v1.0.0 README and hardware compatibility document for the current release description.

## Licensing guardrails

- The vendored SSC encoder is BSD-3-Clause and contains additional CELT/libopus-derived notices; keep its upstream licence with distributions.
- crossc is BSD-2-Clause. Its protocol behaviour is used as an interoperability reference; no Windows driver code is imported.
- BlueCaster source is Apache-2.0 OR MIT, but its BTstack-linked binary has a separate personal/non-commercial restriction. NSSC does not import BTstack.
- SSCOnWindows is MIT, but its extracted Samsung encoder binary is proprietary and must not be redistributed as part of NSSC.
- SamsungScalableCodec-linux is GPL-3.0 and is reference-only; no code is copied.
- openssc is reference-only; its README describes the experimental payload as not bit-exact Samsung SSC.
