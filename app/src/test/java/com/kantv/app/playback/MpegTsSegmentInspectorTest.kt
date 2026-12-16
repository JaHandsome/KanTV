package com.kantv.app.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MpegTsSegmentInspectorTest {
    @Test
    fun detectsACompleteTsDecoderBootstrapWithoutRetainingPayload() {
        val pat = packet(pid = 0, payload = byteArrayOf(
            0, 0, 0xb0.toByte(), 13, 0, 1, 0xc1.toByte(), 0, 0, 0, 1, 0xe1.toByte(), 0,
        ))
        val pmt = packet(pid = 0x100, payload = byteArrayOf(
            0, 2, 0xb0.toByte(), 18, 0, 1, 0xc1.toByte(), 0, 0, 0xe1.toByte(), 1, 0xf0.toByte(), 0,
            0x1b, 0xe1.toByte(), 1, 0, 0,
        ))
        val pcr = packet(pid = 0x101, payload = byteArrayOf(0), pcr = true)
        val video = packet(
            pid = 0x101,
            payload = byteArrayOf(0, 0, 1, 7, 0, 0, 1, 8, 0, 0, 1, 5),
        )

        val result = MpegTsSegmentInspector.inspect(pat + pmt + pcr + video)

        assertTrue(result.pat)
        assertTrue(result.pmt)
        assertTrue(result.pcr)
        assertTrue(result.h264)
        assertTrue(result.sps)
        assertTrue(result.pps)
        assertTrue(result.idr)
        assertTrue(result.independentlyDecodable)
    }

    private fun inspectTables(nit: Boolean, crc: Byte): MpegTsSegmentInspector.Bootstrap {
        val network = if (nit) byteArrayOf(0, 0, 0xe0.toByte(), 16) else byteArrayOf()
        val pat = packet(0, byteArrayOf(
            0, 0, 0xb0.toByte(), (13 + network.size).toByte(), 0, 1, 0xc1.toByte(), 0, 0,
        ) + network + byteArrayOf(0, 1, 0xe1.toByte(), 0, 0, 0, 0, 0))
        val pmt = packet(0x100, byteArrayOf(
            0, 2, 0xb0.toByte(), 18, 0, 1, 0xc1.toByte(), 0, 0, 0xe1.toByte(), 1, 0xf0.toByte(), 0,
            0x1b, 0xe1.toByte(), 1, 0xf0.toByte(), 0, crc, 0xe1.toByte(), 2, 0,
        ))
        val video = packet(0x101, byteArrayOf(0, 0, 1, 7, 0, 0, 1, 8, 0, 0, 1, 5), pcr = true)
        return MpegTsSegmentInspector.inspect(pat + pmt + video)
    }

    @Test fun patSkipsNetworkInformationBeforeTheFirstProgram() {
        assertTrue(inspectTables(nit = true, crc = 0).independentlyDecodable)
    }

    @Test fun pmtCrcCannotRedirectTheVideoPid() {
        assertTrue(inspectTables(nit = false, crc = 0x1b).independentlyDecodable)
    }

    @Test fun truncatedOrOverlongAdaptationFieldCannotClaimPcr() {
        for (length in listOf(0, 1, 6, 184, 255)) {
            val bytes = packet(0x101, byteArrayOf(0), pcr = true)
            bytes[4] = length.toByte()
            assertFalse(MpegTsSegmentInspector.inspect(bytes).pcr)
        }
    }

    private fun packet(pid: Int, payload: ByteArray, pcr: Boolean = false): ByteArray {
        val packet = ByteArray(188) { 0xff.toByte() }
        packet[0] = 0x47
        packet[1] = (0x40 or (pid ushr 8)).toByte()
        packet[2] = pid.toByte()
        packet[3] = if (pcr) 0x30 else 0x10
        var offset = 4
        if (pcr) {
            packet[offset++] = 7
            packet[offset++] = 0x10
            repeat(6) { packet[offset++] = 0 }
        }
        payload.copyInto(packet, offset, 0, minOf(payload.size, packet.size - offset))
        return packet
    }
}
