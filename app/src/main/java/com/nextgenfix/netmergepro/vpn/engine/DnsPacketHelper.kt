package com.nextgenfix.netmergepro.vpn.engine

/**
 * Lightweight DNS header inspection helpers.
 * Strictly avoids logging or storing queried domain names / payload contents.
 */
object DnsPacketHelper {
    const val DNS_PORT = 53
    const val DNS_MIN_HEADER_BYTES = 12

    data class DnsHeaderInfo(
        val transactionId: Int,
        val isResponse: Boolean,
        val questionCount: Int
    )

    fun isDnsPort(port: Int): Boolean = port == DNS_PORT

    /**
     * Parses the 12-byte DNS message header without extracting domain strings.
     */
    fun parseHeader(payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): DnsHeaderInfo? {
        if (length < DNS_MIN_HEADER_BYTES || offset < 0 || offset + length > payload.size) {
            return null
        }
        val txId = readUInt16(payload, offset)
        val flags = readUInt16(payload, offset + 2)
        val isResponse = (flags and 0x8000) != 0
        val qdCount = readUInt16(payload, offset + 4)
        return DnsHeaderInfo(
            transactionId = txId,
            isResponse = isResponse,
            questionCount = qdCount
        )
    }

    /**
     * Returns true when [payload] is a structurally valid UDP DNS query.
     */
    fun isValidDnsQuery(payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): Boolean {
        val header = parseHeader(payload, offset, length) ?: return false
        return !header.isResponse && header.questionCount > 0
    }

    /**
     * Inspects a TCP DNS length-prefixed frame (2-byte big-endian message length + DNS header).
     */
    fun isValidTcpDnsQuery(payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): Boolean {
        if (length < 2 + DNS_MIN_HEADER_BYTES || offset < 0 || offset + length > payload.size) {
            return false
        }
        val declaredLen = readUInt16(payload, offset)
        if (declaredLen < DNS_MIN_HEADER_BYTES || declaredLen + 2 > length) return false
        return isValidDnsQuery(payload, offset + 2, declaredLen)
    }

    /**
     * Returns true when [payload] is a structurally valid UDP DNS response.
     */
    fun isValidDnsResponse(payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): Boolean {
        val header = parseHeader(payload, offset, length) ?: return false
        return header.isResponse
    }

    /**
     * Returns true when [payload] contains a valid TCP DNS response header.
     */
    fun isValidTcpDnsResponse(payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): Boolean {
        if (length < 2 + DNS_MIN_HEADER_BYTES || offset < 0 || offset + length > payload.size) {
            return false
        }
        val declaredLen = readUInt16(payload, offset)
        if (declaredLen < DNS_MIN_HEADER_BYTES || declaredLen + 2 > length) return false
        return isValidDnsResponse(payload, offset + 2, declaredLen)
    }

    /**
     * Builds a minimal standards-compliant DNS A query for connectivity verification
     * against a non-private connectivity probe domain (`example.com`).
     */
    fun buildDiagnosticDnsQuery(transactionId: Int = 0x4E4D): ByteArray {
        val txHi = ((transactionId ushr 8) and 0xFF).toByte()
        val txLo = (transactionId and 0xFF).toByte()
        return byteArrayOf(
            txHi, txLo,
            0x01, 0x00, // RD=1 standard query
            0x00, 0x01, // QDCOUNT=1
            0x00, 0x00, // ANCOUNT=0
            0x00, 0x00, // NSCOUNT=0
            0x00, 0x00, // ARCOUNT=0
            0x07, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(),
            'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
            0x03, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00,       // End of QNAME
            0x00, 0x01, // QTYPE = A
            0x00, 0x01  // QCLASS = IN
        )
    }
}
