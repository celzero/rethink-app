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
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InstalledAppsPermissionTest {

    private lateinit var context: Context
    private lateinit var packageManager: PackageManager
    private lateinit var appOpsManager: AppOpsManager

    private val selfPkg = "com.celzero.bravedns"

    @Before
    fun setup() {
        context = mockk(relaxed = true)
        packageManager = mockk(relaxed = true)
        appOpsManager = mockk(relaxed = true)
        every { context.packageManager } returns packageManager
        every { context.packageName } returns selfPkg
        every { context.getSystemService(Context.APP_OPS_SERVICE) } returns appOpsManager
        mockkStatic(AppOpsManager::class)
        every {
            AppOpsManager.permissionToOp(InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS)
        } returns null
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun dangerousPermissionInfo(): PermissionInfo {
        return PermissionInfo().apply {
            name = InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS
            @Suppress("DEPRECATION")
            protectionLevel = PermissionInfo.PROTECTION_DANGEROUS
        }
    }

    private fun makePackage(pkg: String, isSystem: Boolean): PackageInfo {
        return PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                uid = if (isSystem) 1000 else 10123
                flags = if (isSystem) ApplicationInfo.FLAG_SYSTEM else 0
            }
        }
    }

    @Test
    fun `isOemPermissionSupported returns false when permission is not defined`() {
        every {
            packageManager.getPermissionInfo(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                0
            )
        } throws PackageManager.NameNotFoundException()

        assertFalse(InstalledAppsPermission.isOemPermissionSupported(context))
        assertTrue(InstalledAppsPermission.isPermissionGranted(context))
        assertFalse(
            InstalledAppsPermission.isPackageQueryRestricted(
                context,
                listOf(makePackage("com.android.settings", isSystem = true))
            )
        )
    }

    @Test
    fun `isOemPermissionSupported returns false for non-dangerous permission`() {
        val normalInfo = PermissionInfo().apply {
            name = InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS
            @Suppress("DEPRECATION")
            protectionLevel = PermissionInfo.PROTECTION_NORMAL
        }
        every {
            packageManager.getPermissionInfo(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                0
            )
        } returns normalInfo

        assertFalse(InstalledAppsPermission.isOemPermissionSupported(context))
    }

    @Test
    fun `isPermissionGranted returns false when OEM permission is supported and runtime check denied`() {
        every {
            packageManager.getPermissionInfo(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                0
            )
        } returns dangerousPermissionInfo()
        every {
            context.checkPermission(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                any(),
                any()
            )
        } returns PackageManager.PERMISSION_DENIED

        assertTrue(InstalledAppsPermission.isOemPermissionSupported(context))
        assertFalse(InstalledAppsPermission.isRuntimePermissionGranted(context))
        assertFalse(InstalledAppsPermission.isPermissionGranted(context))
        assertTrue(
            InstalledAppsPermission.isPackageQueryRestricted(
                context,
                listOf(makePackage("com.example.user", isSystem = false))
            )
        )
    }

    @Test
    fun `isPermissionGranted returns false when runtime granted but AppOps is ignored`() {
        every {
            packageManager.getPermissionInfo(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                0
            )
        } returns dangerousPermissionInfo()
        every {
            context.checkPermission(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                any(),
                any()
            )
        } returns PackageManager.PERMISSION_GRANTED
        every {
            AppOpsManager.permissionToOp(InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS)
        } returns "android:get_installed_apps"
        every {
            appOpsManager.unsafeCheckOpNoThrow("android:get_installed_apps", any(), selfPkg)
        } returns AppOpsManager.MODE_IGNORED

        assertTrue(InstalledAppsPermission.isRuntimePermissionGranted(context))
        assertTrue(InstalledAppsPermission.isAppOpsDenied(context))
        assertFalse(InstalledAppsPermission.isPermissionGranted(context))
        assertTrue(
            InstalledAppsPermission.isPackageQueryRestricted(
                context,
                listOf(makePackage("com.example.user", isSystem = false))
            )
        )
    }

    @Test
    fun `isAppOpsDenied returns false when AppOps mode is MODE_DEFAULT`() {
        every {
            packageManager.getPermissionInfo(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                0
            )
        } returns dangerousPermissionInfo()
        every {
            context.checkPermission(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                any(),
                any()
            )
        } returns PackageManager.PERMISSION_GRANTED
        every {
            AppOpsManager.permissionToOp(InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS)
        } returns "android:get_installed_apps"
        every {
            appOpsManager.unsafeCheckOpNoThrow("android:get_installed_apps", any(), selfPkg)
        } returns AppOpsManager.MODE_DEFAULT

        assertFalse(InstalledAppsPermission.isAppOpsDenied(context))
        assertTrue(InstalledAppsPermission.isPermissionGranted(context))
    }

    @Test
    fun `isPackageQueryRestricted returns true when OEM permission granted but only system and self apps returned`() {
        every {
            packageManager.getPermissionInfo(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                0
            )
        } returns dangerousPermissionInfo()
        every {
            context.checkPermission(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                any(),
                any()
            )
        } returns PackageManager.PERMISSION_GRANTED

        val onlySystemAndSelf = listOf(
            makePackage("com.android.systemui", isSystem = true),
            makePackage(selfPkg, isSystem = false)
        )
        assertFalse(InstalledAppsPermission.hasVisibleThirdPartyApps(context, onlySystemAndSelf))
        assertTrue(InstalledAppsPermission.isPackageQueryRestricted(context, onlySystemAndSelf))
    }

    @Test
    fun `isPackageQueryRestricted returns false when OEM permission granted and third party apps are visible`() {
        every {
            packageManager.getPermissionInfo(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                0
            )
        } returns dangerousPermissionInfo()
        every {
            context.checkPermission(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                any(),
                any()
            )
        } returns PackageManager.PERMISSION_GRANTED

        val withThirdParty = listOf(
            makePackage("com.android.systemui", isSystem = true),
            makePackage(selfPkg, isSystem = false),
            makePackage("org.mozilla.firefox", isSystem = false)
        )
        assertTrue(InstalledAppsPermission.hasVisibleThirdPartyApps(context, withThirdParty))
        assertFalse(InstalledAppsPermission.isPackageQueryRestricted(context, withThirdParty))
    }

    @Test
    fun `shouldShowBanner respects dismissal, OEM support, permission state, and restriction`() {
        // Unsupported device -> never shown
        every {
            packageManager.getPermissionInfo(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                0
            )
        } throws PackageManager.NameNotFoundException()
        assertFalse(
            InstalledAppsPermission.shouldShowBanner(
                context,
                isPackageQueryRestricted = true,
                dismissed = false
            )
        )

        // OEM supported & denied -> shown unless dismissed
        every {
            packageManager.getPermissionInfo(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                0
            )
        } returns dangerousPermissionInfo()
        every {
            context.checkPermission(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                any(),
                any()
            )
        } returns PackageManager.PERMISSION_DENIED
        assertTrue(
            InstalledAppsPermission.shouldShowBanner(
                context,
                isPackageQueryRestricted = false,
                dismissed = false
            )
        )
        assertFalse(
            InstalledAppsPermission.shouldShowBanner(
                context,
                isPackageQueryRestricted = true,
                dismissed = true
            )
        )

        // OEM supported & granted, not restricted -> hidden
        every {
            context.checkPermission(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                any(),
                any()
            )
        } returns PackageManager.PERMISSION_GRANTED
        assertFalse(
            InstalledAppsPermission.shouldShowBanner(
                context,
                isPackageQueryRestricted = false,
                dismissed = false
            )
        )
        // OEM supported & runtime granted, but refresh saw restriction -> shown
        assertTrue(
            InstalledAppsPermission.shouldShowBanner(
                context,
                isPackageQueryRestricted = true,
                dismissed = false
            )
        )
    }

    @Test
    fun `resolveGrantAction selects runtime request when denied and settings dialog when runtime granted`() {
        every {
            packageManager.getPermissionInfo(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                0
            )
        } returns dangerousPermissionInfo()
        every {
            context.checkPermission(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                any(),
                any()
            )
        } returns PackageManager.PERMISSION_DENIED

        assertEquals(
            InstalledAppsPermission.GrantAction.REQUEST_RUNTIME_PERMISSION,
            InstalledAppsPermission.resolveGrantAction(context)
        )

        every {
            context.checkPermission(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                any(),
                any()
            )
        } returns PackageManager.PERMISSION_GRANTED

        assertEquals(
            InstalledAppsPermission.GrantAction.OPEN_SETTINGS_DIALOG,
            InstalledAppsPermission.resolveGrantAction(context)
        )
    }

    @Test
    fun `shouldRefreshOnResume triggers when returning from settings or permission becomes granted`() {
        every {
            packageManager.getPermissionInfo(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                0
            )
        } returns dangerousPermissionInfo()
        every {
            context.checkPermission(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                any(),
                any()
            )
        } returns PackageManager.PERMISSION_DENIED

        assertFalse(
            InstalledAppsPermission.shouldRefreshOnResume(
                context,
                openedSettingsForPerm = false,
                isPackageQueryRestricted = true
            )
        )
        assertTrue(
            InstalledAppsPermission.shouldRefreshOnResume(
                context,
                openedSettingsForPerm = true,
                isPackageQueryRestricted = true
            )
        )

        every {
            context.checkPermission(
                InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS,
                any(),
                any()
            )
        } returns PackageManager.PERMISSION_GRANTED

        assertTrue(
            InstalledAppsPermission.shouldRefreshOnResume(
                context,
                openedSettingsForPerm = false,
                isPackageQueryRestricted = true
            )
        )
    }
}
