# Migration and validation plan

The baseline is imported from NSSC `feat/btstack-device-discovery-pairing`. Generated APKs, `.cxx` caches and local build output are excluded. BTstack is pinned as a submodule.

## Architecture
- Audio engine: decode, PCM conversion/resampling, SSC encoding and paced transmission.
- Bluetooth transport: USB permissions, HCI, BTstack lifecycle, pairing, A2DP/AVDTP and AVRCP.
- Playback domain: track identity, queue, shuffle, history and folder-scoped playback.
- Library: Storage Access Framework folder access, persisted URI grants, indexing and metadata.
- Playback service: long-running playback, foreground notification, MediaSession and wake lock.
- UI: modern Compose navigation and observable state.

## Milestones
1. Reproducible clean build with pinned BTstack.
2. Compose design system and navigation without audio changes.
3. Folder hierarchy and folder-as-playlist support.
4. Deterministic folder/global shuffle, queue, no-repeat bag and history.
5. Typed Bluetooth state machine based on observed events, with timeouts and accurate user messages.
6. MediaSession, foreground service and screen-off playback.
7. Polished now-playing, library, folder, queue, settings and diagnostics screens.

## Validation
Unit tests for queue/shuffle/folder boundaries/history/parser/PCM; clean native and Android builds; CI; USB permission denial, unplug/replug, BTstack timeout, failed pairing and reconnect; physical Realtek RTL8761BUV + Buds4 Pro tests for SSC UHQ, common formats, seek/pause/resume, lock-screen controls, touch controls, bidirectional volume, and both shuffle scopes.

Do not change SSC framing, HCI pacing, codec negotiation or link-key handling as part of UI-only work. Mark features complete only after CI and required hardware tests.