package com.nextgenfix.netmergepro.networking

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import com.nextgenfix.netmergepro.model.AppFilterMode
import com.nextgenfix.netmergepro.model.InstalledAppInfo

/**
 * Abstraction over Android [PackageManager] so discovery, filtering, and uninstall handling
 * can be unit-tested cleanly on the JVM without requiring a real device.
 */
interface InstalledAppSource {
    val selfPackageName: String
    fun loadInstalledApps(): List<InstalledAppInfo>
    fun loadAppIcon(packageName: String): Drawable? = null
    fun resolvePackageForUid(uid: Int): String? = null
}

/**
 * Real Android implementation using least-privilege `<queries>` package visibility.
 * Deliberately does NOT require the restricted `QUERY_ALL_PACKAGES` permission.
 */
class AndroidInstalledAppSource(
    context: Context
) : InstalledAppSource {
    private val appContext = context.applicationContext
    private val packageManager: PackageManager = appContext.packageManager
    override val selfPackageName: String = appContext.packageName

    override fun loadInstalledApps(): List<InstalledAppInfo> {
        val rawApps = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getInstalledApplications(0)
            }
        } catch (_: RuntimeException) {
            return emptyList()
        }

        val byPackage = linkedMapOf<String, InstalledAppInfo>()
        for (appInfo in rawApps) {
            val pkg = appInfo.packageName ?: continue
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val label = try {
                packageManager.getApplicationLabel(appInfo)?.toString()?.ifBlank { pkg } ?: pkg
            } catch (_: RuntimeException) {
                pkg
            }
            val isLaunchable = try {
                packageManager.getLaunchIntentForPackage(pkg) != null
            } catch (_: RuntimeException) {
                false
            }
            val versionName = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L)).versionName
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getPackageInfo(pkg, 0).versionName
                }
            } catch (_: PackageManager.NameNotFoundException) {
                null
            } catch (_: RuntimeException) {
                null
            }

            byPackage[pkg] = InstalledAppInfo(
                packageName = pkg,
                appName = label,
                uid = appInfo.uid,
                isSystemApp = isSystem,
                isLaunchable = isLaunchable,
                isSelfApp = pkg == selfPackageName,
                versionName = versionName
            )
        }
        return byPackage.values.sortedWith(
            compareBy<InstalledAppInfo>(
                { it.appName.lowercase() },
                { it.packageName }
            )
        )
    }

    override fun loadAppIcon(packageName: String): Drawable? {
        return try {
            packageManager.getApplicationIcon(packageName)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    override fun resolvePackageForUid(uid: Int): String? {
        if (uid <= 0) return null
        return try {
            packageManager.getPackagesForUid(uid)?.firstOrNull()
        } catch (_: RuntimeException) {
            null
        }
    }
}

/**
 * Pure discovery, search, and filter utilities shared between ViewModel and tests.
 */
object InstalledAppFilter {
    fun filterAndSort(
        apps: List<InstalledAppInfo>,
        query: String,
        filterMode: AppFilterMode
    ): List<InstalledAppInfo> {
        val needle = query.trim().lowercase()
        return apps
            .asSequence()
            .filter { app ->
                when (filterMode) {
                    AppFilterMode.ALL -> true
                    AppFilterMode.USER -> !app.isSystemApp
                    AppFilterMode.SYSTEM -> app.isSystemApp
                }
            }
            .filter { app ->
                needle.isEmpty() ||
                    app.appName.lowercase().contains(needle) ||
                    app.packageName.lowercase().contains(needle)
            }
            .sortedWith(
                compareBy<InstalledAppInfo>(
                    { !it.isSelfApp },
                    { it.appName.lowercase() },
                    { it.packageName }
                )
            )
            .toList()
    }
}
