package com.nextgenfix.netmergepro

import com.nextgenfix.netmergepro.vpn.engine.DnsPacketHelper
import com.nextgenfix.netmergepro.vpn.engine.IpProtocol
import com.nextgenfix.netmergepro.vpn.engine.Ipv4Address
import com.nextgenfix.netmergepro.vpn.engine.PacketCodec
import com.nextgenfix.netmergepro.vpn.engine.PacketParseResult
import com.nextgenfix.netmergepro.vpn.engine.TcpFlags
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnEnginePacketTest {

    private val srcIp = byteArrayOf(10, 89, 0, 2)
    private val dstIp = byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)

    @Test
    fun ipv4Address_parseFormatAndPackRoundtrip() {
        val parsed = Ipv4Address.parse("10.89.0.2")
        assertNotNull(parsed)
        assertArrayEquals(srcIp, parsed)
        assertEquals("10.89.0.2", Ipv4Address.format(parsed!!))

        val packed = Ipv4Address.packToInt(parsed)
        assertArrayEquals(parsed, Ipv4Address.unpackFromInt(packed))

        assertNull(Ipv4Address.parse("2001:db8::1"))
        assertNull(Ipv4Address.parse("example.com"))
        assertNull(Ipv4Address.parse("256.0.0.1"))
        assertNull(Ipv4Address.parse("10.0.0"))
    }

    @Test
    fun udpPacket_buildParseAndChecksumValidation() {
        val payload = "hello-netmerge".toByteArray()
        val raw = PacketCodec.buildIpv4UdpPacket(
            srcIp = srcIp,
            srcPort = 54321,
            dstIp = dstIp,
            dstPort = 53,
            payload = payload
        )
        assertNotNull(raw)

        val parsed = PacketCodec.classifyAndParse(raw!!, raw.size, maxMtu = 1500, verifyChecksum = true)
        assertTrue(parsed is PacketParseResult.Ipv4)
        val ipv4 = (parsed as PacketParseResult.Ipv4).packet
        assertEquals(IpProtocol.UDP, ipv4.protocol)
        assertArrayEquals(srcIp, ipv4.sourceIp)
        assertArrayEquals(dstIp, ipv4.destinationIp)

        val udp = PacketCodec.parseUdp(ipv4, verifyChecksum = true)
        assertNotNull(udp)
        assertEquals(54321, udp!!.sourcePort)
        assertEquals(53, udp.destinationPort)
        assertEquals(payload.size, udp.payloadLength)
        assertArrayEquals(
            payload,
            ipv4.rawBytes.copyOfRange(udp.payloadOffset, udp.payloadOffset + udp.payloadLength)
        )
    }

    @Test
    fun tcpPacket_buildParseFlagsAndMssOption() {
        val raw = PacketCodec.buildIpv4TcpPacket(
            srcIp = srcIp,
            srcPort = 40123,
            dstIp = dstIp,
            dstPort = 443,
            sequenceNumber = 0x12345678L,
            acknowledgmentNumber = 0L,
            flags = TcpFlags.SYN,
            windowSize = 65535,
            mssOption = 1460
        )
        assertNotNull(raw)

        val parsed = PacketCodec.classifyAndParse(raw!!, raw.size, maxMtu = 1500, verifyChecksum = true)
        val ipv4 = (parsed as PacketParseResult.Ipv4).packet
        val tcp = PacketCodec.parseTcp(ipv4)
        assertNotNull(tcp)
        assertEquals(40123, tcp!!.sourcePort)
        assertEquals(443, tcp.destinationPort)
        assertEquals(0x12345678L, tcp.sequenceNumber)
        assertTrue(tcp.isSyn)
        assertFalse(tcp.isAck)
        assertEquals(1460, tcp.mssOption)
    }

    @Test
    fun malformedTruncatedBadChecksumFragmentedAndOversizedMtuPacketsRejected() {
        // Empty & truncated
        assertTrue(PacketCodec.classifyAndParse(ByteArray(0), 0) is PacketParseResult.Invalid)
        assertTrue(PacketCodec.classifyAndParse(ByteArray(10) { 0x45 }, 10) is PacketParseResult.Invalid)

        // Bad checksum
        val valid = PacketCodec.buildIpv4UdpPacket(srcIp, 1234, dstIp, 5678, byteArrayOf(1, 2, 3))!!
        val corrupted = valid.copyOf().apply { this[11] = (this[11].toInt() xor 0xFF).toByte() }
        assertTrue(PacketCodec.classifyAndParse(corrupted, corrupted.size, verifyChecksum = true) is PacketParseResult.Invalid)

        // Exceeds MTU
        val largePayload = ByteArray(1480)
        assertNull(PacketCodec.buildIpv4UdpPacket(srcIp, 1234, dstIp, 5678, largePayload, maxMtu = 1500))
        assertTrue(PacketCodec.classifyAndParse(valid, valid.size, maxMtu = 20) is PacketParseResult.Invalid)

        // Fragmented IPv4 (More Fragments bit set, checksum recomputed)
        val frag = valid.copyOf()
        frag[6] = 0x20 // MF = 1
        frag[7] = 0x00
        frag[10] = 0
        frag[11] = 0
        val cs = com.nextgenfix.netmergepro.vpn.engine.InternetChecksum.compute(frag, 0, 20)
        frag[10] = ((cs ushr 8) and 0xFF).toByte()
        frag[11] = (cs and 0xFF).toByte()
        val parsedFrag = PacketCodec.classifyAndParse(frag, frag.size, maxMtu = 1500, verifyChecksum = true)
        assertTrue((parsedFrag as PacketParseResult.Ipv4).packet.isFragmented)
    }

    @Test
    fun ipv6Header_parsesAndRejectsTruncationAndOversizedMtu() {
        val ipv6 = ByteArray(48)
        ipv6[0] = 0x60 // version 6
        ipv6[4] = 0x00
        ipv6[5] = 0x08 // payload length = 8
        ipv6[6] = IpProtocol.UDP.toByte()
        ipv6[7] = 64

        val parsed = PacketCodec.classifyAndParse(ipv6, ipv6.size, maxMtu = 1500)
        assertTrue(parsed is PacketParseResult.Ipv6)
        assertEquals(8, (parsed as PacketParseResult.Ipv6).header.payloadLength)
        assertEquals(IpProtocol.UDP, parsed.header.nextHeader)

        // Truncated payload
        assertTrue(PacketCodec.classifyAndParse(ipv6, 42, maxMtu = 1500) is PacketParseResult.Invalid)
        // Oversized MTU
        assertTrue(PacketCodec.classifyAndParse(ipv6, ipv6.size, maxMtu = 40) is PacketParseResult.Invalid)
    }

    @Test
    fun dnsPacketHelper_distinguishesQueryResponseAndTcpFraming() {
        // Minimal 12-byte DNS query header: txId=0x1234, flags=0x0100 (RD=1, QR=0), QDCOUNT=1
        val query = byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        assertTrue(DnsPacketHelper.isValidDnsQuery(query))

        // Response: QR=1 (0x8180)
        val response = byteArrayOf(0x12, 0x34, 0x81.toByte(), 0x80.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        assertFalse(DnsPacketHelper.isValidDnsQuery(response))

        // Truncated
        assertFalse(DnsPacketHelper.isValidDnsQuery(byteArrayOf(1, 2, 3)))

        // TCP DNS length-prefixed query
        val tcpQuery = byteArrayOf(0x00, query.size.toByte()) + query
        assertTrue(DnsPacketHelper.isValidTcpDnsQuery(tcpQuery))
        assertFalse(DnsPacketHelper.isValidTcpDnsQuery(byteArrayOf(0x00, 0x50) + query))
    }
}
