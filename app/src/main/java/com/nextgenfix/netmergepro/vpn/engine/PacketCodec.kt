package com.nextgenfix.netmergepro.vpn.engine

import java.net.InetAddress

/**
 * Pure-Kotlin IPv4/IPv6/UDP/TCP packet parsing, validation, and serialization utilities.
 * Zero Android framework dependency for fast, deterministic JVM unit testing.
 */
object InternetChecksum {

    /**
     * Computes RFC 1071 ones'-complement 16-bit Internet checksum over [data] in `[offset, offset + length)`.
     */
    fun compute(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            val word = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        if (i < end) {
            sum += (data[i].toInt() and 0xFF) shl 8
        }
        return fold(sum)
    }

    /**
     * Computes IPv4 transport (TCP/UDP) checksum including the 12-byte IPv4 pseudo-header.
     */
    fun computeIpv4TransportChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        protocol: Int,
        segment: ByteArray,
        segmentOffset: Int,
        segmentLength: Int,
        isUdp: Boolean = false
    ): Int {
        var sum = 0L
        sum += readUInt16(srcIp, 0)
        sum += readUInt16(srcIp, 2)
        sum += readUInt16(dstIp, 0)
        sum += readUInt16(dstIp, 2)
        sum += protocol and 0xFF
        sum += segmentLength and 0xFFFF

        var i = segmentOffset
        val end = segmentOffset + segmentLength
        while (i + 1 < end) {
            val word = ((segment[i].toInt() and 0xFF) shl 8) or (segment[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        if (i < end) {
            sum += (segment[i].toInt() and 0xFF) shl 8
        }
        val checksum = fold(sum)
        return if (isUdp && checksum == 0) 0xFFFF else checksum
    }

    private fun fold(initialSum: Long): Int {
        var sum = initialSum
        while (sum ushr 16 != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }
}

object Ipv4Address {
    /**
     * Parses a dotted-quad IPv4 string strictly without performing any DNS lookup.
     * Returns null for IPv6, hostnames, or malformed addresses.
     */
    fun parse(address: String): ByteArray? {
        val parts = address.trim().split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0..3) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            out[i] = value.toByte()
        }
        return out
    }

    fun format(bytes: ByteArray, offset: Int = 0): String {
        require(offset >= 0 && offset + 4 <= bytes.size) { "Invalid IPv4 byte range" }
        return "${bytes[offset].toInt() and 0xFF}." +
            "${bytes[offset + 1].toInt() and 0xFF}." +
            "${bytes[offset + 2].toInt() and 0xFF}." +
            "${bytes[offset + 3].toInt() and 0xFF}"
    }

    fun toInetAddress(bytes: ByteArray, offset: Int = 0): InetAddress {
        val copy = bytes.copyOfRange(offset, offset + 4)
        return InetAddress.getByAddress(copy)
    }

    fun packToInt(bytes: ByteArray, offset: Int = 0): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    }

    fun unpackFromInt(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )
}

object IpProtocol {
    const val ICMP = 1
    const val TCP = 6
    const val UDP = 17
}

sealed interface PacketParseResult {
    data class Ipv4(val packet: Ipv4Packet) : PacketParseResult
    data class Ipv6(val header: Ipv6PacketHeader) : PacketParseResult
    data class Invalid(val reason: String) : PacketParseResult
}

data class Ipv4Packet(
    val version: Int,
    val headerLengthBytes: Int,
    val totalLength: Int,
    val identification: Int,
    val flags: Int,
    val fragmentOffset: Int,
    val ttl: Int,
    val protocol: Int,
    val headerChecksum: Int,
    val sourceIp: ByteArray,
    val destinationIp: ByteArray,
    val payloadOffset: Int,
    val payloadLength: Int,
    val rawBytes: ByteArray
) {
    val isFragmented: Boolean
        get() = fragmentOffset != 0 || (flags and 0x1) != 0

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Ipv4Packet) return false
        return totalLength == other.totalLength &&
            protocol == other.protocol &&
            sourceIp.contentEquals(other.sourceIp) &&
            destinationIp.contentEquals(other.destinationIp) &&
            rawBytes.contentEquals(other.rawBytes)
    }

    override fun hashCode(): Int {
        var result = totalLength
        result = 31 * result + protocol
        result = 31 * result + sourceIp.contentHashCode()
        result = 31 * result + destinationIp.contentHashCode()
        return result
    }
}

data class Ipv6PacketHeader(
    val version: Int,
    val payloadLength: Int,
    val nextHeader: Int,
    val hopLimit: Int,
    val sourceAddress: ByteArray,
    val destinationAddress: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Ipv6PacketHeader) return false
        return payloadLength == other.payloadLength &&
            nextHeader == other.nextHeader &&
            sourceAddress.contentEquals(other.sourceAddress) &&
            destinationAddress.contentEquals(other.destinationAddress)
    }

    override fun hashCode(): Int {
        var result = payloadLength
        result = 31 * result + nextHeader
        return result
    }
}

data class UdpPacket(
    val sourcePort: Int,
    val destinationPort: Int,
    val length: Int,
    val checksum: Int,
    val payloadOffset: Int,
    val payloadLength: Int
)

object TcpFlags {
    const val FIN = 0x01
    const val SYN = 0x02
    const val RST = 0x04
    const val PSH = 0x08
    const val ACK = 0x10
    const val URG = 0x20
}

data class TcpPacket(
    val sourcePort: Int,
    val destinationPort: Int,
    val sequenceNumber: Long,
    val acknowledgmentNumber: Long,
    val dataOffsetBytes: Int,
    val flags: Int,
    val windowSize: Int,
    val checksum: Int,
    val mssOption: Int?,
    val payloadOffset: Int,
    val payloadLength: Int
) {
    val isSyn: Boolean get() = (flags and TcpFlags.SYN) != 0
    val isAck: Boolean get() = (flags and TcpFlags.ACK) != 0
    val isFin: Boolean get() = (flags and TcpFlags.FIN) != 0
    val isRst: Boolean get() = (flags and TcpFlags.RST) != 0
    val isPsh: Boolean get() = (flags and TcpFlags.PSH) != 0
}

object PacketCodec {
    const val IPV4_MIN_HEADER_BYTES = 20
    const val IPV6_HEADER_BYTES = 40
    const val UDP_HEADER_BYTES = 8
    const val TCP_MIN_HEADER_BYTES = 20
    const val DEFAULT_MTU = 1500
    const val DEFAULT_TTL = 64

    fun classifyAndParse(
        buffer: ByteArray,
        length: Int,
        maxMtu: Int = DEFAULT_MTU,
        verifyChecksum: Boolean = true
    ): PacketParseResult {
        if (length <= 0 || length > buffer.size) {
            return PacketParseResult.Invalid("Empty or out-of-bounds packet length")
        }
        val version = (buffer[0].toInt() and 0xFF) ushr 4
        return when (version) {
            4 -> parseIpv4(buffer, length, maxMtu, verifyChecksum)
            6 -> parseIpv6Header(buffer, length, maxMtu)
            else -> PacketParseResult.Invalid("Unsupported IP version: $version")
        }
    }

    fun parseIpv4(
        buffer: ByteArray,
        length: Int,
        maxMtu: Int = DEFAULT_MTU,
        verifyChecksum: Boolean = true
    ): PacketParseResult {
        if (length < IPV4_MIN_HEADER_BYTES || length > buffer.size) {
            return PacketParseResult.Invalid("Truncated IPv4 header: $length bytes")
        }
        val version = (buffer[0].toInt() and 0xFF) ushr 4
        if (version != 4) {
            return PacketParseResult.Invalid("Invalid IPv4 version: $version")
        }
        val ihlWords = buffer[0].toInt() and 0x0F
        if (ihlWords < 5) {
            return PacketParseResult.Invalid("Invalid IPv4 IHL: $ihlWords")
        }
        val headerLen = ihlWords * 4
        if (headerLen > length) {
            return PacketParseResult.Invalid("IPv4 header length $headerLen exceeds packet $length")
        }
        val totalLen = readUInt16(buffer, 2)
        if (totalLen < headerLen) {
            return PacketParseResult.Invalid("IPv4 totalLength $totalLen < headerLength $headerLen")
        }
        if (totalLen > length) {
            return PacketParseResult.Invalid("Truncated IPv4 packet: total=$totalLen actual=$length")
        }
        if (totalLen > maxMtu) {
            return PacketParseResult.Invalid("IPv4 packet exceeds MTU: $totalLen > $maxMtu")
        }
        val headerChecksum = readUInt16(buffer, 10)
        if (verifyChecksum && InternetChecksum.compute(buffer, 0, headerLen) != 0) {
            return PacketParseResult.Invalid("Invalid IPv4 header checksum")
        }

        val identification = readUInt16(buffer, 4)
        val flagsAndFrag = readUInt16(buffer, 6)
        val flags = (flagsAndFrag ushr 13) and 0x07
        val fragOffset = flagsAndFrag and 0x1FFF
        val ttl = buffer[8].toInt() and 0xFF
        val protocol = buffer[9].toInt() and 0xFF
        val srcIp = buffer.copyOfRange(12, 16)
        val dstIp = buffer.copyOfRange(16, 20)

        return PacketParseResult.Ipv4(
            Ipv4Packet(
                version = version,
                headerLengthBytes = headerLen,
                totalLength = totalLen,
                identification = identification,
                flags = flags,
                fragmentOffset = fragOffset,
                ttl = ttl,
                protocol = protocol,
                headerChecksum = headerChecksum,
                sourceIp = srcIp,
                destinationIp = dstIp,
                payloadOffset = headerLen,
                payloadLength = totalLen - headerLen,
                rawBytes = buffer.copyOf(totalLen)
            )
        )
    }

    fun parseIpv6Header(
        buffer: ByteArray,
        length: Int,
        maxMtu: Int = DEFAULT_MTU
    ): PacketParseResult {
        if (length < IPV6_HEADER_BYTES || length > buffer.size) {
            return PacketParseResult.Invalid("Truncated IPv6 header: $length bytes")
        }
        val version = (buffer[0].toInt() and 0xFF) ushr 4
        if (version != 6) {
            return PacketParseResult.Invalid("Invalid IPv6 version: $version")
        }
        val payloadLen = readUInt16(buffer, 4)
        if (IPV6_HEADER_BYTES + payloadLen > maxMtu) {
            return PacketParseResult.Invalid("IPv6 packet exceeds MTU")
        }
        if (IPV6_HEADER_BYTES + payloadLen > length) {
            return PacketParseResult.Invalid("Truncated IPv6 packet payload")
        }
        val nextHeader = buffer[6].toInt() and 0xFF
        val hopLimit = buffer[7].toInt() and 0xFF
        return PacketParseResult.Ipv6(
            Ipv6PacketHeader(
                version = version,
                payloadLength = payloadLen,
                nextHeader = nextHeader,
                hopLimit = hopLimit,
                sourceAddress = buffer.copyOfRange(8, 24),
                destinationAddress = buffer.copyOfRange(24, 40)
            )
        )
    }

    fun parseUdp(ipv4: Ipv4Packet, verifyChecksum: Boolean = false): UdpPacket? {
        if (ipv4.protocol != IpProtocol.UDP || ipv4.payloadLength < UDP_HEADER_BYTES) return null
        val off = ipv4.payloadOffset
        val data = ipv4.rawBytes
        val srcPort = readUInt16(data, off)
        val dstPort = readUInt16(data, off + 2)
        val udpLen = readUInt16(data, off + 4)
        val checksum = readUInt16(data, off + 6)
        if (srcPort == 0 || dstPort == 0) return null
        if (udpLen < UDP_HEADER_BYTES || udpLen > ipv4.payloadLength) return null
        if (verifyChecksum && checksum != 0) {
            val computed = InternetChecksum.computeIpv4TransportChecksum(
                srcIp = ipv4.sourceIp,
                dstIp = ipv4.destinationIp,
                protocol = IpProtocol.UDP,
                segment = data,
                segmentOffset = off,
                segmentLength = udpLen,
                isUdp = true
            )
            // Verification checksum over segment including existing checksum must fold to 0 or 0xFFFF.
            if (computed != 0 && computed != 0xFFFF) return null
        }
        return UdpPacket(
            sourcePort = srcPort,
            destinationPort = dstPort,
            length = udpLen,
            checksum = checksum,
            payloadOffset = off + UDP_HEADER_BYTES,
            payloadLength = udpLen - UDP_HEADER_BYTES
        )
    }

    fun parseTcp(ipv4: Ipv4Packet): TcpPacket? {
        if (ipv4.protocol != IpProtocol.TCP || ipv4.payloadLength < TCP_MIN_HEADER_BYTES) return null
        val off = ipv4.payloadOffset
        val data = ipv4.rawBytes
        val srcPort = readUInt16(data, off)
        val dstPort = readUInt16(data, off + 2)
        if (srcPort == 0 || dstPort == 0) return null
        val seqNum = readUInt32(data, off + 4)
        val ackNum = readUInt32(data, off + 8)
        val dataOffsetWords = (data[off + 12].toInt() and 0xFF) ushr 4
        val headerLen = dataOffsetWords * 4
        if (dataOffsetWords < 5 || headerLen > ipv4.payloadLength) return null
        val flags = data[off + 13].toInt() and 0x3F
        val window = readUInt16(data, off + 14)
        val checksum = readUInt16(data, off + 16)
        val mss = parseTcpMssOption(data, off + TCP_MIN_HEADER_BYTES, headerLen - TCP_MIN_HEADER_BYTES)
        return TcpPacket(
            sourcePort = srcPort,
            destinationPort = dstPort,
            sequenceNumber = seqNum,
            acknowledgmentNumber = ackNum,
            dataOffsetBytes = headerLen,
            flags = flags,
            windowSize = window,
            checksum = checksum,
            mssOption = mss,
            payloadOffset = off + headerLen,
            payloadLength = ipv4.payloadLength - headerLen
        )
    }

    private fun parseTcpMssOption(data: ByteArray, offset: Int, optionsLength: Int): Int? {
        var i = offset
        val end = offset + optionsLength
        while (i < end) {
            val kind = data[i].toInt() and 0xFF
            when (kind) {
                0 -> return null // End of options
                1 -> i += 1      // NOP
                else -> {
                    if (i + 1 >= end) return null
                    val optLen = data[i + 1].toInt() and 0xFF
                    if (optLen < 2 || i + optLen > end) return null
                    if (kind == 2 && optLen == 4) {
                        return readUInt16(data, i + 2)
                    }
                    i += optLen
                }
            }
        }
        return null
    }

    fun buildIpv4UdpPacket(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        payload: ByteArray,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size,
        identification: Int = 0,
        maxMtu: Int = DEFAULT_MTU
    ): ByteArray? {
        val udpLen = UDP_HEADER_BYTES + payloadLength
        val totalLen = IPV4_MIN_HEADER_BYTES + udpLen
        if (totalLen > maxMtu || payloadLength < 0 || payloadOffset + payloadLength > payload.size) {
            return null
        }

        val packet = ByteArray(totalLen)
        writeIpv4Header(
            dest = packet,
            totalLength = totalLen,
            identification = identification,
            protocol = IpProtocol.UDP,
            srcIp = srcIp,
            dstIp = dstIp
        )

        val off = IPV4_MIN_HEADER_BYTES
        writeUInt16(packet, off, srcPort)
        writeUInt16(packet, off + 2, dstPort)
        writeUInt16(packet, off + 4, udpLen)
        writeUInt16(packet, off + 6, 0)
        if (payloadLength > 0) {
            System.arraycopy(payload, payloadOffset, packet, off + UDP_HEADER_BYTES, payloadLength)
        }
        val udpChecksum = InternetChecksum.computeIpv4TransportChecksum(
            srcIp = srcIp,
            dstIp = dstIp,
            protocol = IpProtocol.UDP,
            segment = packet,
            segmentOffset = off,
            segmentLength = udpLen,
            isUdp = true
        )
        writeUInt16(packet, off + 6, udpChecksum)
        return packet
    }

    fun buildIpv4TcpPacket(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        sequenceNumber: Long,
        acknowledgmentNumber: Long,
        flags: Int,
        windowSize: Int = 65535,
        payload: ByteArray? = null,
        payloadOffset: Int = 0,
        payloadLength: Int = payload?.size ?: 0,
        mssOption: Int? = null,
        identification: Int = 0,
        maxMtu: Int = DEFAULT_MTU
    ): ByteArray? {
        val optionsLen = if (mssOption != null) 4 else 0
        val tcpHeaderLen = TCP_MIN_HEADER_BYTES + optionsLen
        val actualPayloadLen = if (payload != null) payloadLength else 0
        if (actualPayloadLen < 0 || (payload != null && payloadOffset + actualPayloadLen > payload.size)) {
            return null
        }
        val tcpLen = tcpHeaderLen + actualPayloadLen
        val totalLen = IPV4_MIN_HEADER_BYTES + tcpLen
        if (totalLen > maxMtu) return null

        val packet = ByteArray(totalLen)
        writeIpv4Header(
            dest = packet,
            totalLength = totalLen,
            identification = identification,
            protocol = IpProtocol.TCP,
            srcIp = srcIp,
            dstIp = dstIp
        )

        val off = IPV4_MIN_HEADER_BYTES
        writeUInt16(packet, off, srcPort)
        writeUInt16(packet, off + 2, dstPort)
        writeUInt32(packet, off + 4, sequenceNumber)
        writeUInt32(packet, off + 8, acknowledgmentNumber)
        packet[off + 12] = (((tcpHeaderLen / 4) and 0x0F) shl 4).toByte()
        packet[off + 13] = (flags and 0x3F).toByte()
        writeUInt16(packet, off + 14, windowSize.coerceIn(0, 65535))
        writeUInt16(packet, off + 16, 0) // checksum placeholder
        writeUInt16(packet, off + 18, 0) // urgent pointer
        if (mssOption != null) {
            packet[off + 20] = 2 // Kind = MSS
            packet[off + 21] = 4 // Length = 4
            writeUInt16(packet, off + 22, mssOption.coerceIn(536, 1460))
        }
        if (payload != null && actualPayloadLen > 0) {
            System.arraycopy(payload, payloadOffset, packet, off + tcpHeaderLen, actualPayloadLen)
        }
        val tcpChecksum = InternetChecksum.computeIpv4TransportChecksum(
            srcIp = srcIp,
            dstIp = dstIp,
            protocol = IpProtocol.TCP,
            segment = packet,
            segmentOffset = off,
            segmentLength = tcpLen,
            isUdp = false
        )
        writeUInt16(packet, off + 16, tcpChecksum)
        return packet
    }

    private fun writeIpv4Header(
        dest: ByteArray,
        totalLength: Int,
        identification: Int,
        protocol: Int,
        srcIp: ByteArray,
        dstIp: ByteArray
    ) {
        dest[0] = 0x45.toByte() // Version 4, IHL 5 (20 bytes)
        dest[1] = 0x00
        writeUInt16(dest, 2, totalLength)
        writeUInt16(dest, 4, identification and 0xFFFF)
        writeUInt16(dest, 6, 0x4000) // Don't Fragment flag
        dest[8] = DEFAULT_TTL.toByte()
        dest[9] = (protocol and 0xFF).toByte()
        writeUInt16(dest, 10, 0)
        System.arraycopy(srcIp, 0, dest, 12, 4)
        System.arraycopy(dstIp, 0, dest, 16, 4)
        val ipChecksum = InternetChecksum.compute(dest, 0, IPV4_MIN_HEADER_BYTES)
        writeUInt16(dest, 10, ipChecksum)
    }
}

internal fun readUInt16(buffer: ByteArray, offset: Int): Int {
    return ((buffer[offset].toInt() and 0xFF) shl 8) or (buffer[offset + 1].toInt() and 0xFF)
}

internal fun writeUInt16(buffer: ByteArray, offset: Int, value: Int) {
    buffer[offset] = ((value ushr 8) and 0xFF).toByte()
    buffer[offset + 1] = (value and 0xFF).toByte()
}

internal fun readUInt32(buffer: ByteArray, offset: Int): Long {
    return (((buffer[offset].toLong() and 0xFFL) shl 24) or
        ((buffer[offset + 1].toLong() and 0xFFL) shl 16) or
        ((buffer[offset + 2].toLong() and 0xFFL) shl 8) or
        (buffer[offset + 3].toLong() and 0xFFL))
}

internal fun writeUInt32(buffer: ByteArray, offset: Int, value: Long) {
    buffer[offset] = ((value ushr 24) and 0xFFL).toByte()
    buffer[offset + 1] = ((value ushr 16) and 0xFFL).toByte()
    buffer[offset + 2] = ((value ushr 8) and 0xFFL).toByte()
    buffer[offset + 3] = (value and 0xFFL).toByte()
}
