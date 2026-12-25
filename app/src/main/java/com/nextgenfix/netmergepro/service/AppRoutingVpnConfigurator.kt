package com.nextgenfix.netmergepro.service

import com.nextgenfix.netmergepro.model.AppRoutingConfig
import com.nextgenfix.netmergepro.model.AppVpnRoutingMode

/**
 * Result of applying [AppRoutingConfig] to an Android `VpnService.Builder`.
 */
data class AppRoutingApplyReport(
    val mode: AppVpnRoutingMode,
    val appliedPackages: List<String>,
    val skippedUninstalledPackages: List<String>,
    val skippedNotFoundPackages: List<String>
)

/**
 * Pure helper applying Phase 6 allowlist/denylist rules to `VpnService.Builder`.
 * Enforces Android's mutual exclusivity invariant: a Builder must call EITHER
 * `addAllowedApplication()` OR `addDisallowedApplication()`, never both.
 */
object AppRoutingVpnConfigurator {

    fun apply(
        config: AppRoutingConfig,
        installedPackages: Set<String>,
        selfPackageName: String,
        addAllowedApplication: (String) -> Unit,
        addDisallowedApplication: (String) -> Unit
    ): Result<AppRoutingApplyReport> {
        val normalized = config.normalized(selfPackageName)
        val uninstalled = normalized.findUninstalledRules(installedPackages).map { it.packageName }
        val notFound = mutableListOf<String>()
        val applied = mutableListOf<String>()

        return when (normalized.vpnRoutingMode) {
            AppVpnRoutingMode.INCLUDE_MODE -> {
                val targets = normalized.effectiveAllowedPackages(installedPackages, selfPackageName)
                if (targets.isEmpty()) {
                    return Result.failure(
                        IllegalStateException(
                            "Include mode requires at least one installed app to be selected. " +
                                "Select an app or switch to Exclude mode."
                        )
                    )
                }
                for (pkg in targets) {
                    try {
                        addAllowedApplication(pkg)
                        applied.add(pkg)
                    } catch (_: Exception) {
                        notFound.add(pkg)
                    }
                }
                if (applied.isEmpty()) {
                    return Result.failure(
                        IllegalStateException("None of the selected included apps could be added to VPN routing.")
                    )
                }
                Result.success(
                    AppRoutingApplyReport(
                        mode = AppVpnRoutingMode.INCLUDE_MODE,
                        appliedPackages = applied,
                        skippedUninstalledPackages = uninstalled,
                        skippedNotFoundPackages = notFound
                    )
                )
            }

            AppVpnRoutingMode.EXCLUDE_MODE -> {
                val targets = normalized.effectiveDisallowedPackages(installedPackages, selfPackageName)
                for (pkg in targets) {
                    try {
                        addDisallowedApplication(pkg)
                        applied.add(pkg)
                    } catch (_: Exception) {
                        notFound.add(pkg)
                    }
                }
                Result.success(
                    AppRoutingApplyReport(
                        mode = AppVpnRoutingMode.EXCLUDE_MODE,
                        appliedPackages = applied,
                        skippedUninstalledPackages = uninstalled,
                        skippedNotFoundPackages = notFound
                    )
                )
            }
        }
    }
}
