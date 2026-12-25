# Stage 1 testing procedure — USB HCI proof

Goal: verify physical adapter detection, USB permissions, HCI command/event exchange, and reliable adapter reset/initialisation without using the phone's built-in Bluetooth controller.

## Prerequisites

1. An Android phone with USB host/OTG support and USB debugging enabled.
2. A USB Bluetooth dongle and a data-capable USB-C OTG adapter.
3. Android Platform Tools installed; ensure `adb` is available on your PATH.

## Install and run

```sh
adb install -r build/ssc-probe-stage1-debug.apk
adb shell am start -n com.ssc.transmitter/.MainActivity
```

## Steps in the app

1. Plug the dongle into the OTG adapter, then into the phone.
2. Tap **Refresh**. The dongle should appear as `#N VID:PID <name>`.
   - If nothing appears, check the OTG adapter, cable and powered hub; inspect Android USB diagnostics and record the result.
3. Tap the dongle entry and grant the Android USB permission request.
4. The app logs the USB descriptor dump (interfaces, classes and endpoints). Save a redacted copy.
5. If an HCI interface was found (class E0/01/01), legacy mode should be selected when alternate setting 0 has interrupt IN plus bulk IN/OUT. Standard legacy mode uses EP0 control for commands, interrupt IN for events, and bulk IN/OUT for ACL.
6. Tap **HCI Init**. Expected log sequence:
   - `TX cmd 0x0C03` (Reset over EP0 control) -> `RX CC status=0x00 opcode=0x0C03 Reset` (interrupt IN)
   - `TX cmd 0x1001` -> controller version information
   - `TX cmd 0x1009` -> Bluetooth device address (do not publish the address)
   - `TX cmd 0x1005` -> ACL/SCO MTU
   - `TX cmd 0x1003` -> features bitmask
   - `TX cmd 0x1002` -> supported commands
   - `TX cmd 0x0C14` -> local name
   - `TX cmd 0x0C01`, `0x0C05` -> event mask/filter
7. Unplug the dongle mid-session. The app must log USB detach, close cleanly and re-enumerate on replug. Interfaces must be released on Close and activity destruction.

## Evidence to collect

Keep raw diagnostic logs private. Before attaching logs to a public issue, redact Bluetooth addresses, USB serial numbers, local file paths, usernames and any other personal identifiers.

## Pass/fail

- PASS: descriptors dumped, permission granted, Reset command complete status=0x00, version and address read, repeatable over multiple plug/unplug cycles.
- FAIL modes to diagnose:
  - no device in list -> OTG/cable/phone USB-host issue or unsupported adapter
  - permission denied repeatedly -> Android USB permission issue
  - open/claim fails -> unexpected interface layout
  - no HCI events -> verify EP0 control requests and interrupt-IN endpoint
  - reset fails -> investigate adapter firmware and chipset-specific initialisation
