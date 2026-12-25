# Parametric EQ preset import

NSSC Player imports presets; it does not expose manual band editing.

## Accepted formats

- Poweramp Equalizer parametric preset JSON (`.json`)
- Equalizer APO filter text (`.txt`)

## Supported filters

- Peaking / bell: Poweramp type 3; Equalizer APO `PK`
- Low shelf: Poweramp type 4; Equalizer APO `LS` / `LSC`
- High shelf: Poweramp type 5; Equalizer APO `HS` / `HSC`

Poweramp exports neutral Bass/Treble tone-control placeholders as types 0 and 1. NSSC skips those only when their gain is exactly 0 dB. Non-neutral low-pass, high-pass, and band-pass filters are rejected rather than approximated.

Equalizer APO `Channel: L`, `Channel: R`, and `Channel: BOTH` directives are supported. Disabled (`OFF`) filters are ignored.

## Processing

The PEQ stage runs on decoded stereo PCM after the existing decode/ring-buffer path and before the SSC encoder. It supports both the normalized-float path and the direct signed-24-bit FLAC path. The existing Bluetooth, HCI, A2DP, and SSC transport code is not changed.

Imported presets are stored locally. Users can activate, disable, or delete a preset; individual bands cannot be edited in NSSC.

Imported preset files are parsed locally; NSSC stores the parsed profile in app-private preferences and does not upload the selected file.


The parser validates every active filter before saving; unsupported filter types and malformed lines fail the entire import with a line/band-specific error.
