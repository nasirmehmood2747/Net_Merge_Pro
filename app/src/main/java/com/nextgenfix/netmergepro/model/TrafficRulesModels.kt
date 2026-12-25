package com.nextgenfix.netmergepro.model

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Configurable scheduling priority levels for applications, categories, and custom rules.
 */
enum class TrafficPriority(val storageKey: String, val rank: Int) {
    CRITICAL("critical", 0),
    HIGH("high", 1),
    NORMAL("normal", 2),
    LOW("low", 3);

    companion object {
        fun fromKey(key: String?): TrafficPriority =
            entries.firstOrNull { it.storageKey == key } ?: NORMAL
    }
}

/**
 * Protocol filters supported by the pure-Kotlin IPv4 forwarding engine.
 * Note: Encrypted HTTPS traffic cannot be inspected for URLs or content.
 */
enum class TrafficProtocolFilter(val storageKey: String) {
    ANY("any"),
    TCP("tcp"),
    UDP("udp"),
    DNS("dns");

    companion object {
        fun fromKey(key: String?): TrafficProtocolFilter =
            entries.firstOrNull { it.storageKey == key } ?: ANY
    }
}

/**
 * Honest traffic categories derived strictly from transport protocol and destination port.
 */
enum class TrafficCategory(val storageKey: String) {
    DNS("dns"),
    TCP_WEB("tcp_web"),
    TCP_OTHER("tcp_other"),
    UDP_OTHER("udp_other");

    companion object {
        fun fromKey(key: String?): TrafficCategory? =
            entries.firstOrNull { it.storageKey == key }
    }
}

/**
 * Units for optional per-rule / per-category / per-app bandwidth limits.
 */
enum class BandwidthLimitUnit(val storageKey: String, val bytesPerUnit: Long) {
    KBPS("kbps", 1_024L),
    MBPS("mbps", 1_024L * 1_024L);

    companion object {
        fun fromKey(key: String?): BandwidthLimitUnit =
            entries.firstOrNull { it.storageKey == key } ?: KBPS
    }
}

/**
 * Optional upload/download bandwidth limits. A null value means Unlimited.
 */
data class BandwidthLimitSpec(
    val uploadLimitValue: Int? = null,
    val downloadLimitValue: Int? = null,
    val unit: BandwidthLimitUnit = BandwidthLimitUnit.KBPS
) {
    val isUnlimited: Boolean
        get() = (uploadLimitValue == null || uploadLimitValue <= 0) &&
            (downloadLimitValue == null || downloadLimitValue <= 0)

    fun uploadBytesPerSecond(): Long? =
        uploadLimitValue?.takeIf { it > 0 }?.let { it.toLong() * unit.bytesPerUnit }

    fun downloadBytesPerSecond(): Long? =
        downloadLimitValue?.takeIf { it > 0 }?.let { it.toLong() * unit.bytesPerUnit }

    fun normalized(): BandwidthLimitSpec = copy(
        uploadLimitValue = uploadLimitValue?.takeIf { it > 0 }?.coerceAtMost(MAX_LIMIT_VALUE),
        downloadLimitValue = downloadLimitValue?.takeIf { it > 0 }?.coerceAtMost(MAX_LIMIT_VALUE)
    )

    companion object {
        const val MAX_LIMIT_VALUE = 10_000
        val UNLIMITED = BandwidthLimitSpec()
    }
}

/**
 * Parsed IPv4 address or CIDR subnet (e.g., "8.8.8.8" or "192.168.1.0/24").
 */
data class Ipv4Cidr(
    val networkInt: Int,
    val prefixLength: Int
) {
    private val mask: Int = when {
        prefixLength <= 0 -> 0
        prefixLength >= 32 -> -1
        else -> (-1) shl (32 - prefixLength)
    }

    fun matches(ipBytes: ByteArray): Boolean {
        if (ipBytes.size != 4) return false
        val addr = ((ipBytes[0].toInt() and 0xFF) shl 24) or
            ((ipBytes[1].toInt() and 0xFF) shl 16) or
            ((ipBytes[2].toInt() and 0xFF) shl 8) or
            (ipBytes[3].toInt() and 0xFF)
        return (addr and mask) == (networkInt and mask)
    }

    fun matchesIpString(ip: String): Boolean {
        val parsed = parseIpv4ToInt(ip) ?: return false
        return (parsed and mask) == (networkInt and mask)
    }

    companion object {
        fun parse(raw: String?): Ipv4Cidr? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split("/")
            if (parts.size > 2) return null
            val addr = parseIpv4ToInt(parts[0]) ?: return null
            val prefix = if (parts.size == 2) {
                parts[1].toIntOrNull()?.takeIf { it in 0..32 } ?: return null
            } else {
                32
            }
            return Ipv4Cidr(networkInt = addr, prefixLength = prefix)
        }

        private fun parseIpv4ToInt(ip: String): Int? {
            val octets = ip.trim().split(".")
            if (octets.size != 4) return null
            var result = 0
            for (octet in octets) {
                val value = octet.toIntOrNull() ?: return null
                if (value !in 0..255) return null
                result = (result shl 8) or value
            }
            return result
        }
    }
}

/**
 * Parsed single port or inclusive port range (e.g., "443" or "8000-9000").
 */
data class PortRangeSpec(
    val startPort: Int,
    val endPort: Int
) {
    fun matches(port: Int): Boolean = port in startPort..endPort

    companion object {
        fun parse(raw: String?): PortRangeSpec? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split("-")
            if (parts.size == 1) {
                val port = parts[0].trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                return PortRangeSpec(port, port)
            }
            if (parts.size == 2) {
                val a = parts[0].trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                val b = parts[1].trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                return if (a <= b) PortRangeSpec(a, b) else PortRangeSpec(b, a)
            }
            return null
        }
    }
}

/**
 * User-defined custom traffic rule.
 * Domain matching is intentionally omitted because encrypted HTTPS hostnames/URLs cannot
 * be reliably determined without invasive TLS interception.
 */
data class TrafficRule(
    val id: String,
    val name: String,
    val order: Int = 0,
    val enabled: Boolean = true,
    val packageName: String? = null,
    val protocol: TrafficProtocolFilter = TrafficProtocolFilter.ANY,
    val destinationCidr: String? = null,
    val destinationPortRange: String? = null,
    val networkPreference: AppNetworkPreference = AppNetworkPreference.AUTO,
    val priority: TrafficPriority = TrafficPriority.NORMAL,
    val bandwidthLimit: BandwidthLimitSpec = BandwidthLimitSpec.UNLIMITED
)

/**
 * Complete persisted Phase 7 traffic rules configuration.
 */
data class TrafficRulesConfig(
    val rules: List<TrafficRule> = emptyList(),
    val categoryPriorities: Map<TrafficCategory, TrafficPriority> = defaultCategoryPriorities(),
    val categoryBandwidthLimits: Map<TrafficCategory, BandwidthLimitSpec> = emptyMap(),
    val appPriorities: Map<String, TrafficPriority> = emptyMap(),
    val appBandwidthLimits: Map<String, BandwidthLimitSpec> = emptyMap(),
    val globalBandwidthLimit: BandwidthLimitSpec = BandwidthLimitSpec.UNLIMITED
) {
    fun normalized(): TrafficRulesConfig {
        val seenIds = mutableSetOf<String>()
        val cleanRules = rules
            .filter { it.id.isNotBlank() && seenIds.add(it.id) }
            .sortedWith(compareBy<TrafficRule>({ it.order }, { it.id }))
            .mapIndexed { idx, r ->
                r.copy(
                    order = idx,
                    name = r.name.trim().ifBlank { "Rule ${idx + 1}" },
                    packageName = r.packageName?.trim()?.ifBlank { null },
                    destinationCidr = r.destinationCidr?.trim()?.ifBlank { null },
                    destinationPortRange = r.destinationPortRange?.trim()?.ifBlank { null },
                    bandwidthLimit = r.bandwidthLimit.normalized()
                )
            }
        val mergedCategories = defaultCategoryPriorities().toMutableMap()
        mergedCategories.putAll(categoryPriorities)
        val cleanCatLimits = categoryBandwidthLimits
            .mapValues { it.value.normalized() }
            .filterValues { !it.isUnlimited }
        val cleanAppLimits = appBandwidthLimits
            .mapValues { it.value.normalized() }
            .filterValues { !it.isUnlimited }
        return copy(
            rules = cleanRules,
            categoryPriorities = mergedCategories,
            categoryBandwidthLimits = cleanCatLimits,
            appBandwidthLimits = cleanAppLimits,
            globalBandwidthLimit = globalBandwidthLimit.normalized()
        )
    }

    companion object {
        fun defaultCategoryPriorities(): Map<TrafficCategory, TrafficPriority> = mapOf(
            TrafficCategory.DNS to TrafficPriority.CRITICAL,
            TrafficCategory.TCP_WEB to TrafficPriority.NORMAL,
            TrafficCategory.TCP_OTHER to TrafficPriority.NORMAL,
            TrafficCategory.UDP_OTHER to TrafficPriority.NORMAL
        )
    }
}

/**
 * Result status of a completed or failed forwarded connection.
 */
enum class ConnectionResult(val storageKey: String) {
    COMPLETED("completed"),
    CLOSED_BY_USER("closed_by_user"),
    NETWORK_LOST("network_lost"),
    PROTECT_FAILED("protect_failed"),
    BIND_FAILED("bind_failed"),
    CONNECT_FAILED("connect_failed"),
    IO_ERROR("io_error"),
    TIMEOUT("timeout");

    companion object {
        fun fromKey(key: String?): ConnectionResult =
            entries.firstOrNull { it.storageKey == key } ?: COMPLETED
    }
}

/**
 * Live snapshot of an active TCP or UDP session tracked by the forwarding engine.
 */
data class ActiveConnectionInfo(
    val sessionId: String,
    val protocol: String,
    val isDns: Boolean,
    val category: TrafficCategory,
    val localEndpoint: String,
    val remoteEndpoint: String,
    val destinationIp: String,
    val destinationPort: Int,
    val packageName: String? = null,
    val appName: String? = null,
    val networkId: String,
    val networkType: NetworkType,
    val state: String,
    val bytesSent: Long,
    val bytesReceived: Long,
    val startedAtEpochMs: Long,
    val priority: TrafficPriority = TrafficPriority.NORMAL,
    val appliedRuleName: String? = null,
    val knownDomain: String? = null,
    val canClose: Boolean = true
)

/**
 * Bounded persistent record of a completed, closed, or failed connection.
 */
data class ConnectionHistoryEntry(
    val id: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
    val protocol: String,
    val destinationEndpoint: String,
    val packageName: String? = null,
    val networkType: NetworkType? = null,
    val networkId: String? = null,
    val result: ConnectionResult,
    val failureReason: String? = null,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val priority: TrafficPriority = TrafficPriority.NORMAL,
    val appliedRuleName: String? = null
) {
    val durationMs: Long get() = (endedAtEpochMs - startedAtEpochMs).coerceAtLeast(0L)
}

/**
 * Pure-JVM DataStore serializer for [TrafficRulesConfig] (zero org.json stubs, no extra dependencies).
 */
object TrafficRulesCodec {
    private const val F = "\t"
    private const val R = "\n"

    fun encode(config: TrafficRulesConfig): String {
        val norm = config.normalized()
        val lines = mutableListOf<String>()
        lines.add(
            listOf(
                "G",
                norm.globalBandwidthLimit.uploadLimitValue?.toString().orEmpty(),
                norm.globalBandwidthLimit.downloadLimitValue?.toString().orEmpty(),
                enc(norm.globalBandwidthLimit.unit.storageKey)
            ).joinToString(F)
        )
        norm.categoryPriorities.forEach { (cat, prio) ->
            lines.add(listOf("CP", enc(cat.storageKey), enc(prio.storageKey)).joinToString(F))
        }
        norm.categoryBandwidthLimits.forEach { (cat, lim) ->
            lines.add(
                listOf(
                    "CB",
                    enc(cat.storageKey),
                    lim.uploadLimitValue?.toString().orEmpty(),
                    lim.downloadLimitValue?.toString().orEmpty(),
                    enc(lim.unit.storageKey)
                ).joinToString(F)
            )
        }
        norm.appPriorities.forEach { (pkg, prio) ->
            lines.add(listOf("AP", enc(pkg), enc(prio.storageKey)).joinToString(F))
        }
        norm.appBandwidthLimits.forEach { (pkg, lim) ->
            lines.add(
                listOf(
                    "AB",
                    enc(pkg),
                    lim.uploadLimitValue?.toString().orEmpty(),
                    lim.downloadLimitValue?.toString().orEmpty(),
                    enc(lim.unit.storageKey)
                ).joinToString(F)
            )
        }
        norm.rules.forEach { rule ->
            lines.add(
                listOf(
                    "R",
                    enc(rule.id),
                    enc(rule.name),
                    rule.order.toString(),
                    if (rule.enabled) "1" else "0",
                    enc(rule.packageName.orEmpty()),
                    enc(rule.protocol.storageKey),
                    enc(rule.destinationCidr.orEmpty()),
                    enc(rule.destinationPortRange.orEmpty()),
                    enc(rule.networkPreference.storageKey),
                    enc(rule.priority.storageKey),
                    rule.bandwidthLimit.uploadLimitValue?.toString().orEmpty(),
                    rule.bandwidthLimit.downloadLimitValue?.toString().orEmpty(),
                    enc(rule.bandwidthLimit.unit.storageKey)
                ).joinToString(F)
            )
        }
        return lines.joinToString(R)
    }

    fun decode(raw: String?): TrafficRulesConfig {
        if (raw.isNullOrBlank()) return TrafficRulesConfig()
        val rules = mutableListOf<TrafficRule>()
        val catPrio = TrafficRulesConfig.defaultCategoryPriorities().toMutableMap()
        val catLimits = mutableMapOf<TrafficCategory, BandwidthLimitSpec>()
        val appPrio = mutableMapOf<String, TrafficPriority>()
        val appLimits = mutableMapOf<String, BandwidthLimitSpec>()
        var globalLimit = BandwidthLimitSpec.UNLIMITED

        raw.split(R).forEach { line ->
            if (line.isBlank()) return@forEach
            val p = line.split(F)
            when (p[0]) {
                "G" -> if (p.size >= 4) {
                    globalLimit = BandwidthLimitSpec(
                        uploadLimitValue = p[1].toIntOrNull(),
                        downloadLimitValue = p[2].toIntOrNull(),
                        unit = BandwidthLimitUnit.fromKey(dec(p[3]))
                    )
                }
                "CP" -> if (p.size >= 3) {
                    val cat = TrafficCategory.fromKey(dec(p[1])) ?: return@forEach
                    catPrio[cat] = TrafficPriority.fromKey(dec(p[2]))
                }
                "CB" -> if (p.size >= 5) {
                    val cat = TrafficCategory.fromKey(dec(p[1])) ?: return@forEach
                    catLimits[cat] = BandwidthLimitSpec(
                        uploadLimitValue = p[2].toIntOrNull(),
                        downloadLimitValue = p[3].toIntOrNull(),
                        unit = BandwidthLimitUnit.fromKey(dec(p[4]))
                    )
                }
                "AP" -> if (p.size >= 3) {
                    val pkg = dec(p[1]).trim()
                    if (pkg.isNotEmpty()) appPrio[pkg] = TrafficPriority.fromKey(dec(p[2]))
                }
                "AB" -> if (p.size >= 5) {
                    val pkg = dec(p[1]).trim()
                    if (pkg.isNotEmpty()) {
                        appLimits[pkg] = BandwidthLimitSpec(
                            uploadLimitValue = p[2].toIntOrNull(),
                            downloadLimitValue = p[3].toIntOrNull(),
                            unit = BandwidthLimitUnit.fromKey(dec(p[4]))
                        )
                    }
                }
                "R" -> if (p.size >= 14) {
                    val id = dec(p[1]).trim()
                    if (id.isEmpty()) return@forEach
                    rules.add(
                        TrafficRule(
                            id = id,
                            name = dec(p[2]),
                            order = p[3].toIntOrNull() ?: rules.size,
                            enabled = p[4] == "1",
                            packageName = dec(p[5]).ifBlank { null },
                            protocol = TrafficProtocolFilter.fromKey(dec(p[6])),
                            destinationCidr = dec(p[7]).ifBlank { null },
                            destinationPortRange = dec(p[8]).ifBlank { null },
                            networkPreference = AppNetworkPreference.fromKey(dec(p[9])),
                            priority = TrafficPriority.fromKey(dec(p[10])),
                            bandwidthLimit = BandwidthLimitSpec(
                                uploadLimitValue = p[11].toIntOrNull(),
                                downloadLimitValue = p[12].toIntOrNull(),
                                unit = BandwidthLimitUnit.fromKey(dec(p[13]))
                            )
                        )
                    )
                }
            }
        }

        return TrafficRulesConfig(
            rules = rules,
            categoryPriorities = catPrio,
            categoryBandwidthLimits = catLimits,
            appPriorities = appPrio,
            appBandwidthLimits = appLimits,
            globalBandwidthLimit = globalLimit
        ).normalized()
    }

    private fun enc(v: String): String = URLEncoder.encode(v, StandardCharsets.UTF_8.name())
    private fun dec(v: String): String = try {
        URLDecoder.decode(v, StandardCharsets.UTF_8.name())
    } catch (_: IllegalArgumentException) {
        ""
    }
}

/**
 * Bounded pure-JVM serializer for [ConnectionHistoryEntry] records (max 200 entries).
 */
object ConnectionHistoryCodec {
    const val MAX_HISTORY_ENTRIES = 200
    private const val F = "\t"
    private const val R = "\n"

    fun encode(entries: List<ConnectionHistoryEntry>): String {
        if (entries.isEmpty()) return ""
        return entries.take(MAX_HISTORY_ENTRIES).joinToString(R) { e ->
            listOf(
                enc(e.id),
                e.startedAtEpochMs.toString(),
                e.endedAtEpochMs.toString(),
                enc(e.protocol),
                enc(e.destinationEndpoint),
                enc(e.packageName.orEmpty()),
                enc(e.networkType?.storageKey.orEmpty()),
                enc(e.networkId.orEmpty()),
                enc(e.result.storageKey),
                enc(e.failureReason.orEmpty()),
                e.bytesSent.toString(),
                e.bytesReceived.toString(),
                enc(e.priority.storageKey),
                enc(e.appliedRuleName.orEmpty())
            ).joinToString(F)
        }
    }

    fun decode(raw: String?): List<ConnectionHistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(R)
            .asSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val p = line.split(F)
                if (p.size < 14) return@mapNotNull null
                val id = dec(p[0]).trim()
                if (id.isEmpty()) return@mapNotNull null
                val netTypeKey = dec(p[6]).ifBlank { null }
                ConnectionHistoryEntry(
                    id = id,
                    startedAtEpochMs = p[1].toLongOrNull() ?: 0L,
                    endedAtEpochMs = p[2].toLongOrNull() ?: 0L,
                    protocol = dec(p[3]),
                    destinationEndpoint = dec(p[4]),
                    packageName = dec(p[5]).ifBlank { null },
                    networkType = netTypeKey?.let { key ->
                        NetworkType.entries.firstOrNull { it.storageKey == key }
                    },
                    networkId = dec(p[7]).ifBlank { null },
                    result = ConnectionResult.fromKey(dec(p[8])),
                    failureReason = dec(p[9]).ifBlank { null },
                    bytesSent = p[10].toLongOrNull() ?: 0L,
                    bytesReceived = p[11].toLongOrNull() ?: 0L,
                    priority = TrafficPriority.fromKey(dec(p[12])),
                    appliedRuleName = dec(p[13]).ifBlank { null }
                )
            }
            .take(MAX_HISTORY_ENTRIES)
            .toList()
    }

    private fun enc(v: String): String = URLEncoder.encode(v, StandardCharsets.UTF_8.name())
    private fun dec(v: String): String = try {
        URLDecoder.decode(v, StandardCharsets.UTF_8.name())
    } catch (_: IllegalArgumentException) {
        ""
    }
}
