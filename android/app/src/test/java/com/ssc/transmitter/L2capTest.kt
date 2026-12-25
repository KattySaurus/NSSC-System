package com.ssc.transmitter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class L2capTest {
    @Test
    fun handlesMultipleSignallingCommandsInOneSdu() {
        val sent = mutableListOf<ByteArray>()
        val l2cap = L2cap { }
        l2cap.attach(0x0042, { _, pdu -> sent.add(pdu); true }, object : L2cap.Callback {
            override fun onChannelData(ch: L2cap.Channel, data: ByteArray) {}
            override fun onChannelClosed(ch: L2cap.Channel) {}
            override fun onSignallingData(data: ByteArray) {}
        })

        // Two Echo Requests bundled into one fixed-CID signalling SDU.
        val signalling = byteArrayOf(
            0x08, 0x11, 0x02, 0x00, 0xAA.toByte(), 0xBB.toByte(),
            0x08, 0x12, 0x02, 0x00, 0xCC.toByte(), 0xDD.toByte()
        )
        val l2capPdu = byteArrayOf(
            signalling.size.toByte(), 0x00, 0x01, 0x00
        ) + signalling

        l2cap.onAclData(0x0042, l2capPdu)

        assertEquals(2, sent.size)
        assertEquals(0x09, sent[0][4].toInt() and 0xFF)
        assertEquals(0x11, sent[0][5].toInt() and 0xFF)
        assertEquals(0xAA, sent[0][8].toInt() and 0xFF)
        assertEquals(0xBB, sent[0][9].toInt() and 0xFF)
        assertEquals(0x09, sent[1][4].toInt() and 0xFF)
        assertEquals(0x12, sent[1][5].toInt() and 0xFF)
        assertEquals(0xCC, sent[1][8].toInt() and 0xFF)
        assertEquals(0xDD, sent[1][9].toInt() and 0xFF)
    }

    @Test
    fun rejectsTruncatedTrailingSignallingCommandWithoutReplying() {
        val sent = mutableListOf<ByteArray>()
        val l2cap = L2cap { }
        l2cap.attach(0x0042, { _, pdu -> sent.add(pdu); true }, object : L2cap.Callback {
            override fun onChannelData(ch: L2cap.Channel, data: ByteArray) {}
            override fun onChannelClosed(ch: L2cap.Channel) {}
            override fun onSignallingData(data: ByteArray) {}
        })
        val signalling = byteArrayOf(
            0x08, 0x11, 0x02, 0x00, 0xAA.toByte(), 0xBB.toByte(),
            0x08, 0x12, 0x04, 0x00, 0xCC.toByte()
        )
        val l2capPdu = byteArrayOf(
            signalling.size.toByte(), 0x00, 0x01, 0x00
        ) + signalling

        l2cap.onAclData(0x0042, l2capPdu)

        // The complete first command is handled; the truncated second is dropped.
        assertEquals(1, sent.size)
        assertEquals(0x11, sent[0][5].toInt() and 0xFF)
    }
    @Test
    fun logsA2dpDataAddressedToAnUnknownLocalCid() {
        val logs = mutableListOf<String>()
        val l2cap = L2cap { logs.add(it) }
        l2cap.attach(0x0042, { _, _ -> true }, object : L2cap.Callback {
            override fun onChannelData(ch: L2cap.Channel, data: ByteArray) {}
            override fun onChannelClosed(ch: L2cap.Channel) {}
            override fun onSignallingData(data: ByteArray) {}
        })
        // L2CAP SDU on an unassigned dynamic CID, containing an AVDTP Discover response.
        val body = byteArrayOf(0x20, 0x01)
        val pdu = byteArrayOf(0x02, 0x00, 0x99.toByte(), 0x99.toByte()) + body
        l2cap.onAclData(0x0042, pdu)
        assertTrue(logs.any { it.contains("unknown dynamic CID=0x9999") && it.contains("20 01") })
    }

}
