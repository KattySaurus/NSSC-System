# Hardware compatibility

Compatibility entries are based on configurations used during development and testing. A working result with one phone and adapter does not guarantee compatibility with other hardware or firmware.

| Adapter | USB ID | Chipset | Status | Notes |
|---|---|---|---|---|
| Realtek USB Bluetooth adapter | 0BDA:A728 | RTL8761BU | Used during development and primary testing | USB HCI transport. Results may vary between adapter firmware revisions and phone USB-host implementations. |

No adapter serial numbers or Bluetooth device addresses are intentionally published here.

## SSC mode support

NSSC Player v1.0.0 implements all four of its supported SSC mode profiles:

| NSSC mode | Sample rate | PCM depth | Required SSC capability flag | Top bitrate |
|---|---:|---:|---:|---:|
| Standard SSC 44.1 kHz | 44.1 kHz | 16-bit | 0x20 | 229 kbps |
| Standard SSC 48 kHz | 48 kHz | 16-bit | 0x10 | 229 kbps |
| SSC HiFi | 48 kHz | 24-bit | 0x04 | 229 kbps |
| SSC UHQ v2 | 96 kHz | 24-bit | 0x02 | 584 kbps |

The sink must advertise the selected mode. NSSC derives the final configuration from the peer's capabilities; UHQ uses a compatibility retry where the required capability bits are present. Available bitrate steps depend on the selected mode and negotiated transport limits.

A 24-bit SSC mode describes the transmitted PCM format. It does not guarantee 24-bit source fidelity if the source decoder only provides 16-bit PCM.

## Requirements and troubleshooting

- The phone must support USB host/OTG mode.
- Use a data-capable USB-C OTG adapter. Some hubs may need external power.
- Grant NSSC Player permission to access the USB device.
- Keep the adapter connected during pairing and playback.
- If the adapter is not detected, try reconnecting it, a different OTG adapter, or a powered USB hub.
- If pairing succeeds but SSC streaming does not, check that the earbuds advertise the selected mode, capture the app diagnostics and include a redacted log in a GitHub issue.

## Compatibility status

The project has primarily been exercised with a REDMAGIC 11S Pro, the Realtek RTL8761BU adapter above, and Galaxy Buds4 Pro. Other phone models, adapters and earbuds should be considered unverified until tested and reported with diagnostics. NSSC Player uses the external USB adapter; the phone's internal Bluetooth controller is not supported.
