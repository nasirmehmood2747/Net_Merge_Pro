package com.nextgenfix.netmergepro.model

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Android VpnService.Builder supports EITHER an allowlist (`addAllowedApplication`)
 * OR a denylist (`addDisallowedApplication`), never both on the same Builder.
 */
enum class AppVpnRoutingMode(val storageKey: String) {
    /** Route all device apps through the VPN except those marked excluded (and NetMergePro itself). */
    EXCLUDE_MODE("exclude"),

    /** Route ONLY apps explicitly marked included through the VPN. */
    INCLUDE_MODE("include");

    companion object {
        fun fromKey(key: String?): AppVpnRoutingMode =
            entries.firstOrNull { it.storageKey == key } ?: EXCLUDE_MODE
    }
}

/**
 * Per-application preferred upstream network for new TCP/UDP connections.
 */
enum class AppNetworkPreference(val storageKey: String) {
    /** Follow the global Phase 5 scheduling mode. */
    AUTO("auto"),

    /** Prefer Wi-Fi; fall back to global schedule if unavailable or unhealthy. */
    WIFI_PREFERRED("wifi"),

    /** Prefer Cellular; fall back to global schedule if unavailable or unhealthy. */
    CELLULAR_PREFERRED("cellular"),

    /** Prefer Ethernet; fall back to global schedule if unavailable or unhealthy. */
    ETHERNET_PREFERRED("ethernet");

    fun toNetworkTypeOrNull(): NetworkType? = when (this) {
        AUTO -> null
        WIFI_PREFERRED -> NetworkType.WIFI
        CELLULAR_PREFERRED -> NetworkType.MOBILE
        ETHERNET_PREFERRED -> NetworkType.ETHERNET
    }

    companion object {
        fun fromKey(key: String?): AppNetworkPreference =
            entries.firstOrNull { it.storageKey == key } ?: AUTO
    }
}

/**
 * Filter chips on the Installed Applications screen.
 */
enum class AppFilterMode {
    ALL,
    USER,
    SYSTEM
}

/**
 * Metadata describing an installed Android application discovered via PackageManager.
 */
data class InstalledAppInfo(
    val packageName: String,
    val appName: String,
    val uid: Int,
    val isSystemApp: Boolean,
    val isLaunchable: Boolean,
    val isSelfApp: Boolean = false,
    val versionName: String? = null
)

/**
 * Persisted routing rule for a single unique package name.
 */
data class AppRoutingRule(
    val packageName: String,
    val includedInVpn: Boolean = false,
    val excludedFromVpn: Boolean = false,
    val networkPreference: AppNetworkPreference = AppNetworkPreference.AUTO,
    val lastKnownLabel: String? = null
) {
    fun isDefault(): Boolean =
        !includedInVpn && !excludedFromVpn && networkPreference == AppNetworkPreference.AUTO
}

/**
 * Complete per-app routing configuration persisted in Jetpack DataStore.
 * Keyed by unique `packageName` so duplicate rules are impossible.
 */
data class AppRoutingConfig(
    val vpnRoutingMode: AppVpnRoutingMode = AppVpnRoutingMode.EXCLUDE_MODE,
    val rules: Map<String, AppRoutingRule> = emptyMap()
) {
    fun ruleFor(packageName: String): AppRoutingRule =
        rules[packageName] ?: AppRoutingRule(packageName = packageName)

    /**
     * Resolves conflicts deterministically:
     * - Self package is never included in VPN routing (loop prevention).
     * - If a rule somehow has both includedInVpn and excludedFromVpn set, the flag matching
     *   the active [vpnRoutingMode] wins and the conflicting flag is cleared.
     * - Rules that return to default state are dropped to keep storage compact.
     */
    fun normalized(selfPackageName: String? = null): AppRoutingConfig {
        val cleaned = linkedMapOf<String, AppRoutingRule>()
        for ((pkgKey, rawRule) in rules) {
            val pkg = rawRule.packageName.ifBlank { pkgKey }.trim()
            if (pkg.isEmpty()) continue
            var included = rawRule.includedInVpn
            var excluded = rawRule.excludedFromVpn
            if (selfPackageName != null && pkg == selfPackageName) {
                included = false
                excluded = false
            }
            if (included && excluded) {
                if (vpnRoutingMode == AppVpnRoutingMode.INCLUDE_MODE) {
                    excluded = false
                } else {
                    included = false
                }
            }
            val normRule = rawRule.copy(
                packageName = pkg,
                includedInVpn = included,
                excludedFromVpn = excluded
            )
            if (!normRule.isDefault()) {
                cleaned[pkg] = normRule
            }
        }
        return copy(rules = cleaned)
    }

    /**
     * Updates a rule while preventing include/exclude conflicts and duplicate keys.
     */
    fun withRule(rule: AppRoutingRule, selfPackageName: String? = null): AppRoutingConfig {
        val mutable = rules.toMutableMap()
        if (rule.isDefault() || (selfPackageName != null && rule.packageName == selfPackageName)) {
            mutable.remove(rule.packageName)
        } else {
            val resolved = if (rule.includedInVpn && rule.excludedFromVpn) {
                if (vpnRoutingMode == AppVpnRoutingMode.INCLUDE_MODE) {
                    rule.copy(excludedFromVpn = false)
                } else {
                    rule.copy(includedInVpn = false)
                }
            } else {
                rule
            }
            mutable[resolved.packageName] = resolved
        }
        return copy(rules = mutable).normalized(selfPackageName)
    }

    /**
     * Switches between Exclude and Include mode, resolving any conflicting flags cleanly.
     */
    fun withMode(mode: AppVpnRoutingMode, selfPackageName: String? = null): AppRoutingConfig {
        return copy(vpnRoutingMode = mode).normalized(selfPackageName)
    }

    /**
     * Returns rules whose package is no longer present in [installedPackages].
     */
    fun findUninstalledRules(installedPackages: Set<String>): List<AppRoutingRule> {
        return rules.values.filter { it.packageName !in installedPackages }.sortedBy { it.packageName }
    }

    /**
     * Removes rules referencing uninstalled packages, returning the cleaned config and pruned names.
     */
    fun pruneUninstalled(installedPackages: Set<String>): Pair<AppRoutingConfig, List<String>> {
        val removed = mutableListOf<String>()
        val retained = linkedMapOf<String, AppRoutingRule>()
        for ((pkg, rule) in rules) {
            if (pkg in installedPackages) {
                retained[pkg] = rule
            } else {
                removed.add(pkg)
            }
        }
        return copy(rules = retained) to removed.sorted()
    }

    /**
     * Computes packages to pass to `VpnService.Builder.addAllowedApplication()` when in [INCLUDE_MODE].
     * Always excludes [selfPackageName] and ignores uninstalled packages.
     */
    fun effectiveAllowedPackages(installedPackages: Set<String>, selfPackageName: String): List<String> {
        if (vpnRoutingMode != AppVpnRoutingMode.INCLUDE_MODE) return emptyList()
        return rules.values
            .asSequence()
            .filter { it.includedInVpn && !it.excludedFromVpn }
            .map { it.packageName }
            .filter { it != selfPackageName && it in installedPackages }
            .distinct()
            .sorted()
            .toList()
    }

    /**
     * Computes packages to pass to `VpnService.Builder.addDisallowedApplication()` when in [EXCLUDE_MODE].
     * Always includes [selfPackageName] for loop prevention and ignores uninstalled packages.
     */
    fun effectiveDisallowedPackages(installedPackages: Set<String>, selfPackageName: String): List<String> {
        if (vpnRoutingMode != AppVpnRoutingMode.EXCLUDE_MODE) return emptyList()
        val set = sortedSetOf<String>()
        set.add(selfPackageName)
        rules.values.forEach { rule ->
            if (rule.excludedFromVpn && rule.packageName in installedPackages) {
                set.add(rule.packageName)
            }
        }
        return set.toList()
    }

    /**
     * Returns whether an app participates in VPN routing under the active mode.
     */
    fun isRoutedThroughVpn(packageName: String, selfPackageName: String): Boolean {
        if (packageName == selfPackageName) return false
        val rule = rules[packageName] ?: return vpnRoutingMode == AppVpnRoutingMode.EXCLUDE_MODE
        return when (vpnRoutingMode) {
            AppVpnRoutingMode.EXCLUDE_MODE -> !rule.excludedFromVpn
            AppVpnRoutingMode.INCLUDE_MODE -> rule.includedInVpn && !rule.excludedFromVpn
        }
    }

    /**
     * Returns the configured network preference for [packageName], defaulting to [AppNetworkPreference.AUTO].
     */
    fun networkPreferenceFor(packageName: String?): AppNetworkPreference {
        if (packageName.isNullOrBlank()) return AppNetworkPreference.AUTO
        return rules[packageName]?.networkPreference ?: AppNetworkPreference.AUTO
    }

    /**
     * Counts how many apps have explicit include/exclude toggles for the active mode.
     */
    fun activeSelectionCount(): Int = when (vpnRoutingMode) {
        AppVpnRoutingMode.INCLUDE_MODE -> rules.values.count { it.includedInVpn && !it.excludedFromVpn }
        AppVpnRoutingMode.EXCLUDE_MODE -> rules.values.count { it.excludedFromVpn }
    }

    /**
     * Counts how many apps have a non-AUTO network preference.
     */
    fun customPreferenceCount(): Int =
        rules.values.count { it.networkPreference != AppNetworkPreference.AUTO }
}

/**
 * Dependency-free, pure-JVM-safe serializer for persisting [AppRoutingRule] entries in DataStore.
 * Deduplicates by package name and ignores malformed lines instead of crashing.
 */
object AppRoutingCodec {
    private const val FIELD_SEP = "\t"
    private const val RECORD_SEP = "\n"

    fun encodeRules(rules: Map<String, AppRoutingRule>): String {
        if (rules.isEmpty()) return ""
        return rules.values
            .filter { !it.isDefault() && it.packageName.isNotBlank() }
            .sortedBy { it.packageName }
            .joinToString(RECORD_SEP) { rule ->
                val pkg = enc(rule.packageName)
                val inc = if (rule.includedInVpn) "1" else "0"
                val exc = if (rule.excludedFromVpn) "1" else "0"
                val pref = enc(rule.networkPreference.storageKey)
                val label = enc(rule.lastKnownLabel.orEmpty())
                listOf(pkg, inc, exc, pref, label).joinToString(FIELD_SEP)
            }
    }

    fun decodeRules(raw: String?): Map<String, AppRoutingRule> {
        if (raw.isNullOrBlank()) return emptyMap()
        val map = linkedMapOf<String, AppRoutingRule>()
        raw.split(RECORD_SEP).forEach { line ->
            if (line.isBlank()) return@forEach
            val parts = line.split(FIELD_SEP)
            if (parts.size < 4) return@forEach
            val pkg = dec(parts[0]).trim()
            if (pkg.isEmpty()) return@forEach
            val inc = parts[1] == "1"
            val exc = parts[2] == "1"
            val pref = AppNetworkPreference.fromKey(dec(parts[3]))
            val label = parts.getOrNull(4)?.let { dec(it) }?.ifBlank { null }
            val rule = AppRoutingRule(
                packageName = pkg,
                includedInVpn = inc,
                excludedFromVpn = exc,
                networkPreference = pref,
                lastKnownLabel = label
            )
            if (!rule.isDefault()) {
                map[pkg] = rule
            }
        }
        return map
    }

    private fun enc(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun dec(value: String): String =
        try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            ""
        }
}

/**
 * Real per-app traffic statistics attributed strictly via Android `ConnectivityManager.getConnectionOwnerUid()`.
 * Unattributed packets are NEVER fabricated into app buckets.
 */
data class PerAppTrafficStats(
    val packageName: String,
    val appName: String? = null,
    val uid: Int,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val activeConnections: Int = 0,
    val successfulConnections: Long = 0L,
    val failedConnections: Long = 0L,
    val lastNetworkType: NetworkType? = null
) {
    val totalBytes: Long get() = bytesSent + bytesReceived
}

enum class AppAttributionState {
    NOT_STARTED,
    AVAILABLE,
    UNAVAILABLE
}
