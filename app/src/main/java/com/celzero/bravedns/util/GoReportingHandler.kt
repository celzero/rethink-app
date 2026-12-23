package com.celzero.bravedns.util

import com.celzero.bravedns.util.Logger.LOG_GO_LOGGER_V1
import com.celzero.bravedns.util.Logger.LOG_TAG_APP
import com.celzero.bravedns.util.Logger.LOG_TAG_BUG_REPORT
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.celzero.bravedns.R
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.scheduler.EnhancedBugReport
import com.celzero.bravedns.service.BraveVPNService.Companion.NW_ENGINE_NOTIFICATION_ID
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.GoCrashFileDescriptorReader
import com.celzero.bravedns.service.GoLogFileDescriptorReader
import com.celzero.bravedns.service.GoMemLogConsumer
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.UIUtils.getAccentColor
import com.celzero.bravedns.util.Utilities.isFdroidFlavour
import com.celzero.bravedns.util.Utilities.isWebsiteDegoogledFlavour
import com.celzero.firestack.backend.LogConsumer
import com.celzero.firestack.intra.Console
import com.celzero.firestack.intra.Intra
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject
import java.io.File

class GoReportingHandler private constructor(private val scope: CoroutineScope, private val ctx: Context): Console, KoinComponent {
    private val persistentState by inject<PersistentState>()

    @Volatile private var crashOutputReady = false

    companion object {
        // Safe: holds applicationContext only, not Activity/Service context
        @SuppressLint("StaticFieldLeak")
        private var instance: GoReportingHandler? = null
        private const val TAG = "GoRptHandler"
        private const val WARNING_CHANNEL_ID = "warning"

        fun initialize(scope: CoroutineScope, ctx: Context) {
            if (instance != null) {
                Logger.w(LOG_TAG_APP, "$TAG already initialized")
                return
            }

            instance = GoReportingHandler(scope, ctx.applicationContext)

            Logger.i(LOG_TAG_APP, "$TAG initialized successfully")
        }

        fun getInstance(): GoReportingHandler = instance ?: error("GoReportingHandler not initialized")
    }

    init {
        scope.launch {
            val crashFile = getCrashFile()
            if (crashFile == null) {
                Logger.e(LOG_TAG_BUG_REPORT, "$TAG init: failed to create crash file")
            } else {
                Logger.i(LOG_TAG_BUG_REPORT, "$TAG init: path: ${crashFile.absolutePath}")
                crashOutputReady =
                    Intra.setCrashOutput(crashFile.absolutePath, crashFile.absolutePath)
            }
            // setupConsole probes logFD/logMemFD; crash output must be decided first
            Intra.setupConsole(this@GoReportingHandler)
        }
    }

    fun getCrashFile(): File? {
        val crashLogFdReader = GoCrashFileDescriptorReader(ctx)
        return crashLogFdReader.start2()
    }

    // should never run in separate go-routine as msg is a bytearray in go and will be
    // released immediately
    override fun log(level: Int, m: String?) {
        val msg = m ?: return

        if (msg.isEmpty()) return

        scope.launch {
            val l = Logger.LoggerLevel.fromId(level) ?: Logger.LoggerLevel.NONE
            if (l.stacktrace()) {
                // disable crash logging for now
                if (false) Logger.crash(LOG_GO_LOGGER_V1, msg) // write to in-mem db
                val token = if (isWebsiteDegoogledFlavour()) "website-degoogled"
                            else if (isFdroidFlavour()) "fdroid"
                            else persistentState.firebaseUserToken
                val file = EnhancedBugReport.writeGoCrashToFile(ctx, token, msg)
                // report immediately; mark the tombstone as reported so the startup pass
                // does not send the same crash a second time
                if (!isFdroidFlavour() && persistentState.firebaseErrorReportingEnabled &&
                    file != null && CrashReporter.recordGoCrash(msg)
                ) {
                    persistentState.lastReportedTombstoneFile = file.name
                }
            } else if (l.user()) {
                showNwEngineNotification(msg)
                val detail = msg.replace('\n', ' ').trim().take(200)
                runCatching { get<EventLogger>() }.getOrNull()?.log(
                    EventType.VPN_ERROR,
                    Severity.CRITICAL,
                    "firestack user alert (console)",
                    EventSource.VPN,
                    userAction = false,
                    details = "msg: $detail"
                )
                // consider all the notifications from go as failure and stop the service
                VpnController.stop("goNotif(console): $detail", ctx, userInitiated = false)
            } else {
                Logger.goLog(msg, l)
            }
        }
    }

    override fun logFD(p0: Long): Boolean {
        if (!crashOutputReady) return false
        Logger.i(LOG_TAG_BUG_REPORT, "$TAG logFD: fd=$p0")
        val logger = runCatching { get<EventLogger>() }.getOrNull()
        val goLogFdReader = GoLogFileDescriptorReader(scope, eventLogger = logger)
        val started = goLogFdReader.start(ctx, p0)
        if (!started) Logger.w(LOG_TAG_BUG_REPORT, "failed to start go log fd reader for fd=$p0")
        return started
    }

    override fun logMemFD(
        fda: Long,
        fdb: Long,
        bufferSize: Long,
        size: Long
    ): LogConsumer? {
        if (!crashOutputReady) return null
        Logger.i(LOG_TAG_BUG_REPORT, "$TAG logMemFD: fd/a=$fda, fd/b=$fdb, buffer-sz=$bufferSize, sz: $size")
        // Return a GoMemLogConsumer that will drain the shared-memory buffer Go points us at.
        // Go will call drain(fd, start, end) on the returned consumer each time new data
        // is available, and onClose() when the writer is done.
        return GoMemLogConsumer.getInstance(ctx, scope, fda, fdb, size.toInt())
    }

    private fun showNwEngineNotification(msg: String) {
        if (msg.isEmpty()) {
            Logger.e(LOG_TAG_BUG_REPORT, "empty msg with log level set as user")
            return
        }

        val notificationManager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val pendingIntent =
            Utilities.getActivityPendingIntent(
                ctx,
                Utilities.getMainActivityIntent(ctx),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                mutable = false
            )
        val builder =
            NotificationCompat.Builder(ctx, WARNING_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_icon)
                .setContentTitle(msg)
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
        builder.color = ContextCompat.getColor(ctx, getAccentColor(persistentState.theme))
        notificationManager.notifySafely(NW_ENGINE_NOTIFICATION_ID, builder.build())
        Logger.w(LOG_TAG_BUG_REPORT, "nw eng notification: $msg")
    }
}
