/*
 * Copyright 2020 RethinkDNS and its authors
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

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.text.TextUtils
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.ProxyEndpoint
import com.celzero.bravedns.database.ProxyEndpoint.Companion.DEFAULT_PROXY_TYPE
import com.celzero.bravedns.receiver.NotificationActionReceiver
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.Constants.Companion.HTTP_PROXY_PORT
import com.celzero.bravedns.util.Constants.Companion.SOCKS_DEFAULT_IP
import com.celzero.bravedns.util.Constants.Companion.SOCKS_DEFAULT_PORT
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.UIUtils.getRelativeTimeSpan
import com.celzero.bravedns.util.Utilities.getActivityPendingIntent
import com.celzero.bravedns.util.Utilities.getBroadcastPendingIntent
import com.celzero.bravedns.util.Utilities.isAtleastO
import com.celzero.bravedns.util.Utilities.isAtleastT
import com.celzero.bravedns.util.Utilities.isFdroidFlavour
import com.celzero.bravedns.util.Utilities.isPlayStoreFlavour
import com.celzero.bravedns.util.Utilities.isValidPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI

/**
 * One-click Orbot setup.
 *
 * Orbot's start and install intents are adopted from:
 * github.com/guardianproject/NetCipher/blob/fee8571/libnetcipher/src/info/guardianproject/netcipher/proxy/OrbotHelper.java
 */
class OrbotHelper(
    private val context: Context,
    private val persistentState: PersistentState,
    private val appConfig: AppConfig
) {

    companion object {
        const val ORBOT_SERVICE_ID = 1111

        const val ORBOT_PACKAGE_NAME = "org.torproject.android"
        const val ORBOT_MARKET_URI = "market://details?id=$ORBOT_PACKAGE_NAME"
        const val PLAY_PACKAGE_NAME = "com.android.vending"

        private const val ACTION_START = "org.torproject.android.intent.action.START"
        private const val ACTION_STOP_VPN = "org.torproject.android.intent.action.STOP_VPN"

        private const val EXTRA_PACKAGE_NAME = "org.torproject.android.intent.extra.PACKAGE_NAME"

        private const val ORBOT = "ORBOT"

        const val ORBOT_NOTIFICATION_ACTION_TEXT = "OPEN_ORBOT_INTENT"

        // Orbot requestCode for PendingIntent.getBroadcast() for the notification action.
        private const val ORBOT_REQUEST_CODE = 200

        var selectedProxyType: String = AppConfig.ProxyType.NONE.name

        // latest Orbot endpoints, mirrored for callers without an instance reference
        @Volatile var orbotSocks5Ip: String? = null
            private set
        @Volatile var orbotSocks5Port: Int? = null
            private set
        @Volatile var orbotHttpIp: String? = null
            private set
        @Volatile var orbotHttpPort: Int? = null
            private set

        const val NOTIF_CHANNEL_ID_PROXY_ALERTS = "PROXY_ALERTS"

        fun isOrbotProxyActive(): Boolean {
            return selectedProxyType != AppConfig.ProxyType.NONE.name
        }

        // uses the selected proxy; SOCKS5 keeps .onion domains unresolved for Tor.
        fun getOrbotProxy(): Proxy? {
            val s5Ip = orbotSocks5Ip
            val s5Port = orbotSocks5Port
            val hasSocks5 = !s5Ip.isNullOrEmpty() && s5Port != null && isValidPort(s5Port)
            val httpIp = orbotHttpIp
            val httpPort = orbotHttpPort
            val hasHttp = !httpIp.isNullOrEmpty() && httpPort != null && isValidPort(httpPort)

            return when (selectedProxyType) {
                AppConfig.ProxyType.SOCKS5.name ->
                    if (hasSocks5) socks5Proxy(s5Ip, s5Port) else null
                AppConfig.ProxyType.HTTP.name ->
                    if (hasHttp) httpProxy(httpIp, httpPort) else null
                AppConfig.ProxyType.HTTP_SOCKS5.name ->
                    when {
                        hasSocks5 -> socks5Proxy(s5Ip, s5Port)
                        hasHttp -> httpProxy(httpIp, httpPort)
                        else -> null
                    }
                else -> null
            }
        }

        private fun socks5Proxy(ip: String, port: Int): Proxy {
            return Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(ip, port))
        }

        private fun httpProxy(ip: String, port: Int): Proxy {
            return Proxy(Proxy.Type.HTTP, InetSocketAddress(ip, port))
        }

        suspend fun stats(): String {
            val sb = StringBuilder()
            val stats = VpnController.getLocalProxyStatsById(ProxyManager.ID_ORBOT_BASE)
            val routerStats = stats?.routerStats
            sb.append("   ip4: ${stats?.ip4}\n")
            sb.append("   ip6: ${stats?.ip6}\n")
            sb.append("   since: ${getRelativeTimeSpan(routerStats?.since)}\n")
            sb.append("   addr: ${stats?.addr ?: "N/A"}\n\n")

            return sb.toString()
        }
    }

    private var socks5Port: Int? = null
    private var httpsPort: Int? = null
    private var socks5Ip: String? = null
    private var httpsIp: String? = null

    init {
        if (appConfig.isOrbotProxyEnabled()) {
            selectedProxyType = appConfig.getOrbotProxyType()
            syncCompanionOrbotEndpoints(selectedProxyType)
        }
    }

    private fun syncCompanionOrbotEndpoints(type: String) {
        val needsSocks5 =
            type == AppConfig.ProxyType.SOCKS5.name ||
                type == AppConfig.ProxyType.HTTP_SOCKS5.name
        val needsHttp =
            type == AppConfig.ProxyType.HTTP.name ||
                type == AppConfig.ProxyType.HTTP_SOCKS5.name
        if (needsSocks5) {
            socks5Ip = SOCKS_DEFAULT_IP
            socks5Port = SOCKS_DEFAULT_PORT
            orbotSocks5Ip = SOCKS_DEFAULT_IP
            orbotSocks5Port = SOCKS_DEFAULT_PORT
        } else {
            socks5Ip = null
            socks5Port = null
            orbotSocks5Ip = null
            orbotSocks5Port = null
        }
        if (needsHttp) {
            httpsIp = SOCKS_DEFAULT_IP
            httpsPort = HTTP_PROXY_PORT
            orbotHttpIp = SOCKS_DEFAULT_IP
            orbotHttpPort = HTTP_PROXY_PORT
        } else {
            httpsIp = null
            httpsPort = null
            orbotHttpIp = null
            orbotHttpPort = null
        }
    }

    /** Returns the intent which will initiate the Orbot in non-vpn mode. */
    private fun getOrbotStartIntent(): Intent {
        val intent = Intent(ACTION_START)
        intent.setPackage(ORBOT_PACKAGE_NAME)
        intent.putExtra(EXTRA_PACKAGE_NAME, context.packageName)
        return intent
    }

    /**
     * Returns the intent which will call the stop of the Orbot. The below intent is not stopping
     * the Orbot.
     */
    private fun getOrbotStopIntent(): Intent {
        val intent = Intent(ACTION_STOP_VPN)
        intent.setPackage(ORBOT_PACKAGE_NAME)
        intent.putExtra(EXTRA_PACKAGE_NAME, context.packageName)
        return intent
    }

    fun getIntentForDownload(): Intent? {
        if (isPlayStoreFlavour()) { // For play store
            val intent = Intent(Intent.ACTION_VIEW)
            intent.data = ORBOT_MARKET_URI.toUri()

            val pm = context.packageManager
            val resInfos =
                if (isAtleastT()) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
                } else {
                    pm.queryIntentActivities(intent, 0)
                }

            var foundPackageName: String? = null
            for (r in resInfos) {
                if (TextUtils.equals(r.activityInfo.packageName, PLAY_PACKAGE_NAME)) {
                    foundPackageName = r.activityInfo.packageName
                    break
                }
            }
            if (foundPackageName == null) {
                return null
            }

            intent.setPackage(foundPackageName)
            return intent
        } else if (isFdroidFlavour()) { // For fdroid
            // Orbot is not available in fDroid for now, So taking the user to website download
            // link.
            return Intent(
                Intent.ACTION_VIEW,
                context.resources.getString(R.string.orbot_download_link_website).toUri()
            )
        } else {
            return Intent(
                Intent.ACTION_VIEW,
                context.resources.getString(R.string.orbot_download_link_website).toUri()
            )
        }
    }

    /**
     * Routes the selected apps to Orbot's default endpoints. Orbot 17.9.6+ tells other apps
     * neither its status nor its endpoints (guardianproject/orbot-android@3ae39bc), so there is
     * nothing to wait for: if Tor is not up, their connections fail. Orbot's status broadcast
     * is not listened to, as any app could send it. ACTION_START still starts Tor on
     * Orbot < 17.9.6.
     */
    suspend fun startOrbot(type: String) {
        selectedProxyType = type
        syncCompanionOrbotEndpoints(type)
        val ok = setOrbotMode()
        if (ok) {
            context.sendBroadcast(getOrbotStartIntent())
            Logger.d(LOG_TAG_VPN, "request orbot start by broadcast")
        }
    }

    /**
     * Updates the shared preference related to Orbot Stop. Notifies the user about the Orbot
     * failure/stop. The notification will be sent if the user not initiated the stop.
     */
    fun stopOrbot(isInteractive: Boolean) {
        if (!isInteractive && selectedProxyType != AppConfig.ProxyType.NONE.name) {
            val notificationManager =
                context.getSystemService(VpnService.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.notifySafely(
                NOTIF_CHANNEL_ID_PROXY_ALERTS,
                ORBOT_SERVICE_ID,
                createNotification().build()
            )
        }
        selectedProxyType = AppConfig.ProxyType.NONE.name
        syncCompanionOrbotEndpoints(selectedProxyType)
        appConfig.removeProxy(AppConfig.ProxyType.NONE, AppConfig.ProxyProvider.ORBOT)
        persistentState.orbotConnectionStatus.postValue(false)
        context.sendBroadcast(getOrbotStopIntent())
        Logger.i(LOG_TAG_VPN, "stop orbot, remove from proxy")
    }

    /**
     * Creates notification for the failure of Orbot. Creates a new notification channel for the
     * Orbot failure update.
     */
    private fun createNotification(): NotificationCompat.Builder {

        val pendingIntent =
            getActivityPendingIntent(
                context,
                Utilities.getMainActivityIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                mutable = false
            )

        var builder: NotificationCompat.Builder
        if (isAtleastO()) {
            val name: CharSequence = context.getString(R.string.notif_channel_proxy_failure)
            val description = context.resources.getString(R.string.notif_channel_desc_proxy_failure)
            val importance = NotificationManager.IMPORTANCE_HIGH
            val channel = NotificationChannel(NOTIF_CHANNEL_ID_PROXY_ALERTS, name, importance)
            channel.description = description
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
            builder = NotificationCompat.Builder(context, NOTIF_CHANNEL_ID_PROXY_ALERTS)
        } else {
            builder = NotificationCompat.Builder(context, NOTIF_CHANNEL_ID_PROXY_ALERTS)
        }

        val contentTitle = context.resources.getString(R.string.lbl_action_required)
        val contentText = context.resources.getString(R.string.settings_orbot_notification_content)
        builder
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle(contentTitle)
            .setContentIntent(pendingIntent)
            .setContentText(contentText)
        builder.setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
        builder.color =
            ContextCompat.getColor(context, UIUtils.getAccentColor(persistentState.theme))
        val openIntent = getOrbotOpenIntent()
        val notificationAction: NotificationCompat.Action =
            NotificationCompat.Action(
                0,
                context.resources.getString(R.string.settings_orbot_notification_action),
                openIntent
            )
        builder.addAction(notificationAction)
        builder.setAutoCancel(true)

        // Secret notifications are not shown on the lock screen.  No need for this app to show
        // there.
        // Only available in API >= 21
        builder = builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        return builder
    }

    private fun getOrbotOpenIntent(): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java)
        intent.putExtra(Constants.NOTIFICATION_ACTION, ORBOT_NOTIFICATION_ACTION_TEXT)
        return getBroadcastPendingIntent(
            context,
            ORBOT_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT,
            mutable = false
        )
    }

    private suspend fun setOrbotMode(): Boolean {
        return withContext(Dispatchers.IO) {
            Logger.i(LOG_TAG_VPN, "Initiate orbot start with type: $selectedProxyType")

            var ok = true
            if (isTypeSocks5() && handleOrbotSocks5Update()) {
                appConfig.addProxy(AppConfig.ProxyType.SOCKS5, AppConfig.ProxyProvider.ORBOT)
            } else if (isTypeHttp() && handleOrbotHttpUpdate()) {
                appConfig.addProxy(AppConfig.ProxyType.HTTP, AppConfig.ProxyProvider.ORBOT)
            } else if (isTypeHttpSocks5() && handleOrbotSocks5Update() && handleOrbotHttpUpdate()) {
                appConfig.addProxy(AppConfig.ProxyType.HTTP_SOCKS5, AppConfig.ProxyProvider.ORBOT)
            } else {
                ok = false
                uiCtx { stopOrbot(isInteractive = true) }
            }
            persistentState.orbotConnectionStatus.postValue(false)
            ok
        }
    }

    private fun isTypeSocks5(): Boolean {
        return selectedProxyType == AppConfig.ProxyType.SOCKS5.name
    }

    private fun isTypeHttp(): Boolean {
        return selectedProxyType == AppConfig.ProxyType.HTTP.name
    }

    private fun isTypeHttpSocks5(): Boolean {
        return selectedProxyType == AppConfig.ProxyType.HTTP_SOCKS5.name
    }

    private suspend fun handleOrbotSocks5Update(): Boolean {
        val pMode = ProxyManager.ProxyMode.ORBOT_SOCKS5
        val endpoint = appConfig.getOrbotSocks5Endpoint()
        if (endpoint == null) {
            Logger.w(LOG_TAG_VPN, "Orbot SOCKS5 endpoint not found in database")
            return false
        }
        val id = endpoint.id
        val proxyEndpoint = constructProxy(id, pMode, socks5Ip, socks5Port)
        return if (proxyEndpoint != null) {
            appConfig.updateOrbotProxy(proxyEndpoint)
            true
        } else {
            Logger.w(LOG_TAG_VPN, "Error inserting value in proxy database")
            false
        }
    }

    private suspend fun handleOrbotHttpUpdate(): Boolean {
        if (httpsIp.isNullOrEmpty() || httpsPort == null) {
            Logger.w(LOG_TAG_VPN, "Orbot: httpsIp or httpsPort is null")
            return false
        }

        val pMode = ProxyManager.ProxyMode.ORBOT_HTTP
        // store the http address in proxyIp column of ProxyEndpoint table
        val httpAddress = constructHttpAddress(httpsIp, httpsPort)
        if (httpAddress.isNullOrEmpty()) {
            Logger.w(LOG_TAG_VPN, "Orbot: httpAddress is empty")
            return false
        }

        val endpoint = appConfig.getOrbotHttpEndpoint()
        if (endpoint == null) {
            Logger.w(LOG_TAG_VPN, "Orbot HTTP endpoint not found in database")
            return false
        }
        val id = endpoint.id
        val proxyEndpoint = constructProxy(id, pMode, httpAddress, 0)
        return if (proxyEndpoint != null) {
            appConfig.updateOrbotHttpProxy(proxyEndpoint)
            true
        } else {
            Logger.w(LOG_TAG_VPN, "Orbot: http proxy err ${httpsIp}:${httpsPort}")
            false
        }
    }

    private fun constructHttpAddress(ip: String?, port: Int?): String? {
        if (ip.isNullOrEmpty() || port == null || !isValidPort(port)) {
            Logger.w(LOG_TAG_VPN, "cannot construct http address: $ip:$port")
            return null
        }

        val proxyUrl = StringBuilder()
        // Orbot only supports http proxy
        proxyUrl.append("http://")
        proxyUrl.append(ip)
        proxyUrl.append(":")
        proxyUrl.append(port)
        return URI.create(proxyUrl.toString()).toASCIIString()
    }

    private fun constructProxy(
        id: Int,
        proxyMode: ProxyManager.ProxyMode,
        ip: String?,
        port: Int?
    ): ProxyEndpoint? {
        if (ip.isNullOrEmpty() || port == null || !isValidPort(port)) {
            Logger.w(LOG_TAG_VPN, "cannot construct proxy: $ip:$port")
            return null
        }

        return ProxyEndpoint(
            id,
            ORBOT,
            proxyMode.value,
            proxyType = DEFAULT_PROXY_TYPE,
            ORBOT_PACKAGE_NAME,
            ip,
            port,
            userName = "",
            password = "",
            isSelected = true,
            isCustom = true,
            isUDP = true,
            modifiedDataTime = 0L,
            latency = 0
        )
    }

    // Throw intent to start the Orbot application.
    fun openOrbotApp() {
        try {
            val launchIntent: Intent? =
                context.packageManager?.getLaunchIntentForPackage(ORBOT_PACKAGE_NAME)
            if (launchIntent != null) { // null pointer check in case package name was not found
                context.startActivity(launchIntent)
            } else {
                openOrbotAppInfo()
            }
        } catch (e: ActivityNotFoundException) {
            Logger.w(LOG_TAG_VPN, "Failure calling app info: ${e.message}", e)
        }
    }

    private fun openOrbotAppInfo() {
        val text = context.getString(R.string.orbot_app_issue)
        Utilities.showToastUiCentered(context, text, Toast.LENGTH_SHORT)
        try {
            val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            intent.data = Uri.fromParts("package", ORBOT_PACKAGE_NAME, null)
            // fix for AndroidRuntimeException: calling startActivity() from outside of an
            // activity context requires the FLAG_ACTIVITY_NEW_TASK flag
            // ref:
            // https://stackoverflow.com/questions/3918517/calling-startactivity-from-outside-of-an-activity-context
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Logger.w(LOG_TAG_VPN, "Failure calling app info: ${e.message}", e)
        }
    }

    private fun io(f: suspend () -> Unit) {
        CoroutineScope(Dispatchers.IO).launch { f() }
    }

    private suspend fun uiCtx(f: suspend () -> Unit) {
        withContext(Dispatchers.Main) { f() }
    }
}
