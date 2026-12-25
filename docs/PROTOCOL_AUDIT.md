# NSSC V1 protocol audit (2026-12-19)

Every wire format in the app was checked line-by-line against the upstream
reference implementations cloned in `upstream/` (bumble = Apache-2.0, used as
the protocol authority). Bugs found in this pass are marked FIXED.

## HCI-over-USB (UsbHciManager.kt, Hci.kt)

| Item | Reference | Result |
|---|---|---|
| **Legacy command framing** | EP0 control data: opcode LE16, plen, params; no type byte | **FIXED** |
| **Bulk Serialization command framing** | bulk OUT: type `0x01` + opcode LE16 + plen + params | **SUPPORTED** |
| **Legacy event framing** | interrupt IN: event code + parameter length + parameters (no type byte) | **FIXED** |
| **Bulk Serialization event framing** | bulk IN: type `0x04` + event code + parameter length + parameters | **FIXED** (parser previously treated event code as length and fabricated event code from packet type) |
| **Legacy USB endpoint routing** | EP0 control = HCI commands; interrupt IN = HCI events; bulk IN/OUT = ACL; no packet-type prefix | **FIXED** (adapter descriptors identify legacy mode; old app incorrectly sent commands/events over bulk endpoints) |
| **Bulk Serialization fallback** | Optional alt setting 1; packet-type indicator on shared bulk endpoints | **SUPPORTED** when no interrupt-IN endpoint is selected |
| **HCI command flow control** | Serialize commands using Num_HCI_Command_Packets from Command Complete/Status | **FIXED** (init and pairing commands were previously sent in an unchecked burst) |
| **ACL fragmentation/flow control** | Fragment to Read Buffer Size ACL MTU; gate packets on Number Of Completed Packets | **ADDED** (conservative pre-discovery defaults; bounded TX queue) |
| **Connection Complete offsets** | status(1)+handle(2)+BD_ADDR(6)+link type(1)+encryption(1) | **FIXED** (handle/address were read from incorrect offsets; L2CAP now receives the real 12-bit handle) |
| **Disconnection Complete offsets** | status(1)+handle(2)+reason(1) | **FIXED** (event has no BD_ADDR; old parser expected an impossible 8-byte payload) |
| **Legacy ACL RX header** | bulk IN: handle/PB/BC(LE16)+data length(LE16) = 4 bytes; no type byte | **FIXED** |
| **Bulk Serialization ACL RX header** | type(1)+handle/PB/BC(LE16)+data length(LE16) = 5 bytes total | **FIXED** (PB/BC are bitfields in the handle word, not a separate byte) |
| **ACL RX reassembly** | PB=0x02/0x00 starts an L2CAP PDU; PB=0x01 continues it | **ADDED** (reassembles by connection handle before L2CAP parsing) |
| **Legacy ACL TX header** | bulk OUT: packed handle/PB/BC(2)+data length(2), no type byte | **FIXED** |
| **Bulk Serialization ACL TX header** | type(1)+packed handle/PB/BC(2)+data length(2); PB=0b10 first, PB=0b01 continuation | **FIXED** (PB flags now occupy bits 12-13 of the handle word) |
| Opcode table (inquiry 0x0401, create conn 0x0405, disconnect 0x0406, SSP replies 0x042B-0x042F, link key 0x040B, write SSP mode 0x0C56, reset 0x0C03, ...) | bumble hci.py constants | OK (verified earlier pass) |
| Inquiry Result per-report layout | bumble `HCI_Inquiry_Result_Event`: BD_ADDR(6)+psrm(1)+res(2)+CoD(3)+clock(2) = 14 B/report | **FIXED** (was 9 B + speculative EIR skip; multi-report events misparsed) |
| Connection Complete / Disconnection Complete offsets | bumble | OK |
| SSP events (IO cap / confirm / passkey / link key) reply payloads | bumble hci.py command classes | OK |
| **ACL authentication/encryption** | Authentication Requested `0x0411`, Authentication Complete `0x06`, Set Connection Encryption `0x0413`, Encryption Change `0x08/0x59` | **ADDED** (A2DP setup now waits for an authenticated, encrypted link) |

## L2CAP (L2cap.kt)

| Item | Reference | Result |
|---|---|---|
| Fixed BR/EDR signalling CID | `0x0001` (not `0x0003`) | **FIXED** |
| L2CAP header len(LE16)+cid(LE16) | bumble l2cap.py | OK |
| Connect Request: PSM(2)+SCID(2) | bumble `L2CAP_Connection_Request` (+ variable PSM ext; 0x0019 fits in 2) | OK |
| **Connect Response parse** | bumble `L2CAP_Connection_Response`: dcid(2)+scid(2)+**result(2)**+status(2) | **FIXED** (result was read from the dcid field -> every connection "refused") |
| **Configuration Request transport** | Send `CMD_CONFIG_REQ` over fixed CID `0x0001`, body destination_cid(2)+flags(2)+options | **FIXED** (was incorrectly sent on the dynamic channel) |
| **Dynamic channel routing** | Incoming L2CAP CID is our local/source CID | **FIXED** (channel map was keyed by peer CID, dropping incoming AVDTP data) |
| **Configuration Request body** | bumble `L2CAP_Configure_Request`: destination_cid(2)+flags(2)+options | **FIXED** (identifier belongs in signalling command header) |
| **Configuration Response parse** | bumble `L2CAP_Configure_Response`: source_cid(2)+flags(2)+**result(2)**+options (MTU opt at offset 6) | **FIXED** (result and MTU were at wrong offsets) |
| **Configuration Response send (inbound accept)** | source_cid(2)+flags(2)+result(2) | **FIXED** |
| **Disconnect Request** | bumble `L2CAP_Disconnection_Request`: destination_cid(2)+source_cid(2) | **FIXED** (was 2 bytes) |
| **Disconnect Response** | destination_cid(2)+source_cid(2) | **FIXED** |
| Media + signalling both on PSM 0x0019 | bumble avdtp.py Stream.open creates L2CAP with AVDTP_PSM | OK (0x001A fallback kept) |
| MTU config exchange before media data | L2CAP spec requirement | **ADDED** (media channel was never configured) |

## AVDTP (Avdtp.kt)

| Item | Reference | Result |
|---|---|---|
| Header: label<<4 \| ptype<<2 \| mtype; single/start/continue/end | bumble avdtp.py MessageAssembler | OK |
| SEID on wire = `seid << 2` | bumble `SEID_METADATA` serializer | OK |
| Discover response: 2 B/endpoint, seid=b0>>2, in_use=b0>>1, media=b1>>4, tsep=b1>>3 (SNK=1) | bumble `EndPointInfo.from_bytes` | OK |
| Capabilities list: [category][len][value]* | bumble `ServiceCapabilities.parse_capabilities` | OK |
| Get_Capabilities response = capability list from payload[0] (no SEID prefix) | bumble `Get_Capabilities_Response` fields | OK |
| Set_Configuration: acp(1)<<2 + int(1)<<2 + caps | bumble `Set_Configuration_Command` | OK |
| **Vendor SEF offsets** | bumble a2dp.py `VendorSpecificMediaCodecInformation`: struct '<IH' = vendor_id LE4 then codec_id LE2 | **FIXED** (codec id was checked at bytes 7/8 instead of 6/7; config byte at 8 not 9; echo duplicated the config byte) |
| **SSC configuration readback** | AVDTP GetConfiguration after SetConfiguration | **ADDED** (requires sink to report the selected Samsung vendor codec and exact config byte) |
| Get_All_Capabilities fallback when Get_Capabilities hides vendor codecs | AVDTP spec | **ADDED** |

## SSC / A2DP media

| Item | Reference | Result |
|---|---|---|
| Config bytes 0x28/0x18/0x0E, bitrate tables, 192k skip | SamsungScalableCodec-linux a2dp-codec-ssc.c; ssc-uhq findings | OK |
| RTP v2, pt=96, seq/ts BE, ssrc=1, timestamp advances by 864 samples/frame | SamsungScalableCodec-linux codec_start_encode; ssc-uhq F54 | **FIXED** (timestamp previously advanced by one per 864-sample frame) |
| One frame per packet, MTU clamp 672 | ssc-uhq F54 (fragmented UHQ frames played distorted) | OK |
| Frame clock 864 samples/frame pacing | encoder API | OK |

## Not verified anywhere (needs hardware)

- Whether the RTL8761BU answers HCI commands over Android's USB host stack using
  the newly implemented EP0/interrupt legacy path (not yet retested on-device).
- Whether Buds4 Pro accept our SetConfig bytes and stream audio.
- SSP Just Works acceptance by the buds.

Status: Source-level protocol corrections committed on `fix/usb-hci-l2cap-ssc-transport`; automated Android build pending. NOT yet hardware-verified.