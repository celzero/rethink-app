/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.celzero.bravedns.util

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.Process
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PermissionInfoCompat

/**
 * Handles the regional OEM permission (`com.android.permission.GET_INSTALLED_APPS`) enforced by
 * Chinese Android ROMs (e.g., MIUI/HyperOS, ColorOS, MagicOS, OriginOS) even when
 * `QUERY_ALL_PACKAGES` is declared.
 *
 * On standard AOSP / Play devices where this permission is not defined by the system,
 * [isOemPermissionSupported] returns `false` and all checks treat access as unrestricted.
 */
object InstalledAppsPermission {

    const val PERMISSION_GET_INSTALLED_APPS = "com.android.permission.GET_INSTALLED_APPS"

    /**
     * Returns `true` when the device OS defines [PERMISSION_GET_INSTALLED_APPS] as a runtime
     * (dangerous) permission.
     */
    fun isOemPermissionSupported(context: Context): Boolean {
        return try {
            val pm = context.packageManager ?: return false
            val info = pm.getPermissionInfo(PERMISSION_GET_INSTALLED_APPS, 0)
            PermissionInfoCompat.getProtection(info) == PermissionInfo.PROTECTION_DANGEROUS
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns `true` if the standard Android runtime permission check passes (or the OEM
     * permission is not defined on this device). Does not inspect OEM AppOps overrides.
     */
    fun isRuntimePermissionGranted(context: Context): Boolean {
        return !isOemPermissionSupported(context) ||
            ContextCompat.checkSelfPermission(context, PERMISSION_GET_INSTALLED_APPS) ==
                PackageManager.PERMISSION_GRANTED
    }

    /**
     * Returns `true` when [PERMISSION_GET_INSTALLED_APPS] maps to an AppOps entry whose mode is
     * actively denied (i.e. neither [AppOpsManager.MODE_ALLOWED] nor [AppOpsManager.MODE_DEFAULT];
     * common on MIUI/HyperOS where `checkSelfPermission` can report granted while AppOps is
     * `MODE_IGNORED` or `MODE_ASK`).
     */
    fun isAppOpsDenied(context: Context): Boolean {
        return try {
            val op = AppOpsManager.permissionToOp(PERMISSION_GET_INSTALLED_APPS) ?: return false
            val appOps =
                (context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager)
                    ?: return false
            val mode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    appOps.unsafeCheckOpNoThrow(op, Process.myUid(), context.packageName)
                } else {
                    @Suppress("DEPRECATION")
                    appOps.checkOpNoThrow(op, Process.myUid(), context.packageName)
                }
            mode != AppOpsManager.MODE_ALLOWED && mode != AppOpsManager.MODE_DEFAULT
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns `true` if the OEM permission is granted at both the runtime permission layer and the
     * AppOps layer (or if the OEM permission is not present on this device).
     */
    fun isPermissionGranted(context: Context): Boolean {
        if (!isOemPermissionSupported(context)) return true
        if (!isRuntimePermissionGranted(context)) return false
        return !isAppOpsDenied(context)
    }

    /**
     * Returns `true` if [installedPackages] contains at least one non-system package other than
     * this app itself.
     */
    fun hasVisibleThirdPartyApps(context: Context, installedPackages: List<PackageInfo>): Boolean {
        val selfPkg = context.packageName
        return installedPackages.any { pkg ->
            val ai = pkg.applicationInfo
            ai != null &&
                pkg.packageName != selfPkg &&
                (ai.flags and ApplicationInfo.FLAG_SYSTEM) == 0
        }
    }

    /**
     * Returns `true` when the OEM permission is supported on the device AND either the permission/
     * AppOps check is denied or `PackageManager` returned zero non-system apps besides Rethink.
     */
    fun isPackageQueryRestricted(
        context: Context,
        installedPackages: List<PackageInfo>,
    ): Boolean {
        if (!isOemPermissionSupported(context)) return false
        if (!isPermissionGranted(context)) return true
        return !hasVisibleThirdPartyApps(context, installedPackages)
    }

    enum class GrantAction {
        REQUEST_RUNTIME_PERMISSION,
        OPEN_SETTINGS_DIALOG
    }

    /**
     * Determines whether the permission banner in AppListActivity should be shown.
     */
    fun shouldShowBanner(
        context: Context,
        isPackageQueryRestricted: Boolean,
        dismissed: Boolean,
    ): Boolean {
        if (dismissed || !isOemPermissionSupported(context)) return false
        return !isPermissionGranted(context) || isPackageQueryRestricted
    }

    /**
     * Determines whether `onResume` should trigger a forced DB refresh after returning from
     * settings or after the permission became granted externally.
     */
    fun shouldRefreshOnResume(
        context: Context,
        openedSettingsForPerm: Boolean,
        isPackageQueryRestricted: Boolean,
    ): Boolean {
        return openedSettingsForPerm ||
            (isPackageQueryRestricted && isPermissionGranted(context))
    }

    /**
     * Determines whether clicking "Grant" should launch the runtime permission prompt or jump
     * straight to the App Info Settings guide (when Android reports granted but AppOps/ROM blocks).
     */
    fun resolveGrantAction(context: Context): GrantAction {
        return if (!isRuntimePermissionGranted(context)) {
            GrantAction.REQUEST_RUNTIME_PERMISSION
        } else {
            GrantAction.OPEN_SETTINGS_DIALOG
        }
    }
}
