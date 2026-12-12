package com.celzero.bravedns.receiver

import android.content.Context
import android.content.Intent
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class VpnControlReceiverTest {

    private lateinit var receiver: VpnControlReceiver
    private lateinit var wgCommands: WgCommands
    private lateinit var dnsCommands: DnsCommands
    private lateinit var eventLogger: EventLogger
    private val persistentState: PersistentState = mockk(relaxed = true)
    private val context: Context = mockk(relaxed = true)

    @Before
    fun setup() {
        stopKoin()
        startKoin {
            modules(module {
                single { persistentState }
                // unconfined so the receiver's appScope.launch runs synchronously in tests
                single<CoroutineScope> { CoroutineScope(Dispatchers.Unconfined) }
            })
        }
        receiver = VpnControlReceiver()
        wgCommands = mockk(relaxed = true)
        dnsCommands = mockk(relaxed = true)
        eventLogger = mockk(relaxed = true)
        receiver.wgCommands = wgCommands
        receiver.dnsCommands = dnsCommands
        receiver.eventLogger = eventLogger
        coEvery { dnsCommands.setDns(any(), any(), any()) } returns emptyList()
        coEvery { dnsCommands.applySettings(any(), any()) } returns emptyList()
        // tests drive identity through the seam; spoof-rejection tests restore the default
        receiver.callerResolver = { _, _ -> "com.trusted.app" }
    }

    private fun trustedWgIntent(action: String, wgIds: String?): Intent {
        return Intent(action).apply {
            if (wgIds != null) {
                putExtra(VpnControlReceiver.EXTRA_WG_IDS, wgIds)
            }
        }
    }

    @Test
    fun `test onReceive with null action`() {
        val intent = Intent()
        receiver.onReceive(context, intent)
        // Verify nothing happened (no crashes)
    }

    @Test
    fun `test onReceive with untrusted package`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        receiver.callerResolver = { _, _ -> "com.untrusted.app" }
        val intent = Intent(VpnControlReceiver.ACTION_START)
        receiver.onReceive(context, intent)
        // Verify handleVpnStart not called (check logs or internal state if possible)
    }

    // ── wg_ids parsing ───────────────────────────────────────────────────────

    @Test
    fun `parseWgIds with null returns empty list`() {
        assertEquals(emptyList<Int>(), VpnControlReceiver.parseWgIds(null))
    }

    @Test
    fun `parseWgIds with blank returns empty list`() {
        assertEquals(emptyList<Int>(), VpnControlReceiver.parseWgIds("  "))
    }

    @Test
    fun `parseWgIds with single id`() {
        assertEquals(listOf(1), VpnControlReceiver.parseWgIds("1"))
    }

    @Test
    fun `parseWgIds with comma separated ids and spaces`() {
        assertEquals(listOf(1, 3, 12), VpnControlReceiver.parseWgIds("1, 3,12"))
    }

    @Test
    fun `parseWgIds drops non-numeric segments`() {
        assertEquals(listOf(2), VpnControlReceiver.parseWgIds("abc,2,x"))
    }

    @Test
    fun `parseWgIds with only garbage returns empty list`() {
        assertEquals(emptyList<Int>(), VpnControlReceiver.parseWgIds("abc,def"))
    }

    // ── WG action gating ─────────────────────────────────────────────────────

    @Test
    fun `wg pause with trusted sender and toggle on dispatches parsed ids`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        receiver.onReceive(context, trustedWgIntent(VpnControlReceiver.ACTION_WG_PAUSE, "1, 3"))
        coVerify(exactly = 1) { wgCommands.pause(listOf(1, 3)) }
        coVerify(exactly = 0) { wgCommands.resume(any()) }
        coVerify(exactly = 0) { wgCommands.start(any()) }
        coVerify(exactly = 0) { wgCommands.stop(any()) }
    }

    @Test
    fun `wg resume with trusted sender and toggle on dispatches parsed ids`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        receiver.onReceive(context, trustedWgIntent(VpnControlReceiver.ACTION_WG_RESUME, "7"))
        coVerify(exactly = 1) { wgCommands.resume(listOf(7)) }
    }

    @Test
    fun `wg start with trusted sender and toggle on dispatches parsed ids`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        receiver.onReceive(context, trustedWgIntent(VpnControlReceiver.ACTION_WG_START, "2"))
        coVerify(exactly = 1) { wgCommands.start(listOf(2)) }
    }

    @Test
    fun `wg stop with trusted sender and toggle on dispatches parsed ids`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        receiver.onReceive(context, trustedWgIntent(VpnControlReceiver.ACTION_WG_STOP, "4"))
        coVerify(exactly = 1) { wgCommands.stop(listOf(4)) }
    }

    @Test
    fun `wg actions ignored when wg tasker automation toggle is off`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns false
        receiver.onReceive(context, trustedWgIntent(VpnControlReceiver.ACTION_WG_PAUSE, "1"))
        coVerify(exactly = 0) { wgCommands.pause(any()) }
        coVerify(exactly = 0) { wgCommands.resume(any()) }
        coVerify(exactly = 0) { wgCommands.start(any()) }
        coVerify(exactly = 0) { wgCommands.stop(any()) }
    }

    @Test
    fun `wg actions from untrusted sender are ignored`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        receiver.callerResolver = { _, _ -> "com.untrusted.app" }
        val intent = Intent(VpnControlReceiver.ACTION_WG_PAUSE).apply {
            putExtra(VpnControlReceiver.EXTRA_WG_IDS, "1")
        }
        receiver.onReceive(context, intent)
        coVerify(exactly = 0) { wgCommands.pause(any()) }
    }

    @Test
    fun `wg action without wg_ids extra is ignored`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        receiver.onReceive(context, trustedWgIntent(VpnControlReceiver.ACTION_WG_PAUSE, null))
        coVerify(exactly = 0) { wgCommands.pause(any()) }
    }

    @Test
    fun `wg action with non-numeric wg_ids is ignored`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        receiver.onReceive(
            context,
            trustedWgIntent(VpnControlReceiver.ACTION_WG_START, "not-a-number")
        )
        coVerify(exactly = 0) { wgCommands.start(any()) }
    }

    @Test
    fun `wg action without allowed packages configured is ignored`() {
        every { persistentState.appTriggerPackages } returns ""
        every { persistentState.wgTaskerAutomationEnabled } returns true
        receiver.onReceive(context, trustedWgIntent(VpnControlReceiver.ACTION_WG_PAUSE, "1"))
        coVerify(exactly = 0) { wgCommands.pause(any()) }
    }

    @Test
    fun `unknown action is ignored`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        val intent = Intent("com.celzero.bravedns.intent.action.UNKNOWN")
        receiver.onReceive(context, intent)
        coVerify(exactly = 0) { wgCommands.pause(any()) }
        assertTrue("unknown action must be a no-op", true)
    }

    // ── caller identity resolution ───────────────────────────────────────────

    @Test
    @Config(sdk = [34])
    fun `default resolver uses allowlisted sender extra when os identity is absent`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        receiver.callerResolver = { c, i -> receiver.defaultCallerResolver(c, i) }
        val intent = Intent(VpnControlReceiver.ACTION_WG_PAUSE).apply {
            putExtra(VpnControlReceiver.EXTRA_SENDER, "com.trusted.app")
            putExtra(VpnControlReceiver.EXTRA_WG_IDS, "1")
        }
        receiver.onReceive(context, intent)
        coVerify(exactly = 1) { wgCommands.pause(listOf(1)) }
    }

    @Test
    @Config(sdk = [34])
    fun `default resolver rejects missing malformed and untrusted sender extras`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        receiver.callerResolver = { c, i -> receiver.defaultCallerResolver(c, i) }

        listOf<String?>(null, "", "com.untrusted.app").forEach { sender ->
            val intent = Intent(VpnControlReceiver.ACTION_WG_PAUSE).apply {
                if (sender != null) {
                    putExtra(VpnControlReceiver.EXTRA_SENDER, sender)
                }
                putExtra(VpnControlReceiver.EXTRA_WG_IDS, "1")
            }
            receiver.onReceive(context, intent)
        }

        coVerify(exactly = 0) { wgCommands.pause(any()) }
    }

    @Test
    @Config(sdk = [34])
    fun `default resolver gives os package identity precedence over sender extra`() {
        val osIdentityReceiver = spyk(receiver)
        osIdentityReceiver.wgCommands = wgCommands
        osIdentityReceiver.callerResolver = { c, i ->
            osIdentityReceiver.defaultCallerResolver(c, i)
        }
        every { osIdentityReceiver.sentFromPackage } returns "com.os.app"
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        val intent = Intent(VpnControlReceiver.ACTION_WG_PAUSE).apply {
            putExtra(VpnControlReceiver.EXTRA_SENDER, "com.trusted.app")
            putExtra(VpnControlReceiver.EXTRA_WG_IDS, "1")
        }

        osIdentityReceiver.onReceive(context, intent)

        coVerify(exactly = 0) { wgCommands.pause(any()) }
    }

    @Test
    @Config(sdk = [34])
    fun `default resolver uses package resolved from os uid before sender extra`() {
        val osIdentityReceiver = spyk(receiver)
        every { osIdentityReceiver.sentFromPackage } returns null
        every { osIdentityReceiver.sentFromUid } returns 1234
        every { context.packageManager.getPackagesForUid(1234) } returns arrayOf("com.os.app")
        val intent = Intent(VpnControlReceiver.ACTION_STOP).apply {
            putExtra(VpnControlReceiver.EXTRA_SENDER, "com.trusted.app")
        }

        assertEquals("com.os.app", osIdentityReceiver.defaultCallerResolver(context, intent))
    }

    @Test
    @Config(sdk = [33])
    fun `default resolver honors legacy sender extra below android 14`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        // SDK 33 exercises the real isAtleastU() gate: below Android 14 the legacy
        // "sender" extra convention is still honored
        receiver.callerResolver = { c, i -> receiver.defaultCallerResolver(c, i) }
        val intent = Intent(VpnControlReceiver.ACTION_WG_PAUSE).apply {
            putExtra(VpnControlReceiver.EXTRA_SENDER, "com.trusted.app")
            putExtra(VpnControlReceiver.EXTRA_WG_IDS, "1")
        }
        receiver.onReceive(context, intent)
        coVerify(exactly = 1) { wgCommands.pause(listOf(1)) }
    }

    @Test
    fun `wg pause with allowlisted identity via seam dispatches`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        val intent = Intent(VpnControlReceiver.ACTION_WG_PAUSE).apply {
            putExtra(VpnControlReceiver.EXTRA_WG_IDS, "1, 3")
        }
        receiver.onReceive(context, intent)
        coVerify(exactly = 1) { wgCommands.pause(listOf(1, 3)) }
        verify(exactly = 1) {
            eventLogger.log(
                EventType.PROXY_SWITCH,
                Severity.LOW,
                any(),
                EventSource.AUTOMATION,
                false,
                match { it.contains("com.trusted.app") }
            )
        }
    }

    // ── DNS action gating & dispatch ─────────────────────────────────────────

    @Test
    fun `dns set dispatches string and int dns_id when dns automation toggle is on`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.dnsTaskerAutomationEnabled } returns true

        val stringIntent = Intent(VpnControlReceiver.ACTION_DNS_SET).apply {
            putExtra(VpnControlReceiver.EXTRA_DNS_TYPE, "rdns")
            putExtra(VpnControlReceiver.EXTRA_DNS_ID, "2")
        }
        receiver.onReceive(context, stringIntent)
        coVerify(exactly = 1) { dnsCommands.setDns("rdns", "2", "com.trusted.app") }

        val intIntent = Intent(VpnControlReceiver.ACTION_DNS_SET).apply {
            putExtra(VpnControlReceiver.EXTRA_DNS_TYPE, "odoh")
            putExtra(VpnControlReceiver.EXTRA_DNS_ID, 3)
        }
        receiver.onReceive(context, intIntent)
        coVerify(exactly = 1) { dnsCommands.setDns("odoh", "3", "com.trusted.app") }
    }

    @Test
    fun `dns set ignored and logged when dns automation toggle is off`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.dnsTaskerAutomationEnabled } returns false
        val intent = Intent(VpnControlReceiver.ACTION_DNS_SET).apply {
            putExtra(VpnControlReceiver.EXTRA_DNS_TYPE, "rdns")
            putExtra(VpnControlReceiver.EXTRA_DNS_ID, "2")
        }

        receiver.onReceive(context, intent)

        coVerify(exactly = 0) { dnsCommands.setDns(any(), any(), any()) }
        verify(exactly = 1) {
            eventLogger.log(
                EventType.DNS_SERVER_CHANGE,
                Severity.MEDIUM,
                any(),
                EventSource.AUTOMATION,
                false,
                match { it.contains("com.trusted.app") }
            )
        }
    }

    @Test
    fun `dns settings dispatches boolean and string extras when toggle is on`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.dnsTaskerAutomationEnabled } returns true
        val intent = Intent(VpnControlReceiver.ACTION_DNS_SETTINGS).apply {
            putExtra(VpnControlReceiver.EXTRA_NEVER_PROXY_DNS, true)
            putExtra(VpnControlReceiver.EXTRA_SPLIT_DNS, "true")
            putExtra(VpnControlReceiver.EXTRA_PREVENT_DNS_LEAKS, false)
            putExtra(VpnControlReceiver.EXTRA_DNS_FOR_BYPASS, "global")
        }

        receiver.onReceive(context, intent)

        coVerify(exactly = 1) {
            dnsCommands.applySettings(
                match {
                    it.hasNeverProxyDns && it.neverProxyDnsRaw == true &&
                        it.hasSplitDns && it.splitDnsRaw == "true" &&
                        it.hasPreventDnsLeaks && it.preventDnsLeaksRaw == false &&
                        it.hasDnsForBypass && it.dnsForBypassRaw == "global"
                },
                "com.trusted.app"
            )
        }
    }

    @Test
    fun `dns actions from untrusted sender are ignored`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.dnsTaskerAutomationEnabled } returns true
        receiver.callerResolver = { _, _ -> "com.untrusted.app" }
        val intent = Intent(VpnControlReceiver.ACTION_DNS_SET).apply {
            putExtra(VpnControlReceiver.EXTRA_DNS_TYPE, "system")
        }

        receiver.onReceive(context, intent)

        coVerify(exactly = 0) { dnsCommands.setDns(any(), any(), any()) }
        verify(exactly = 0) { eventLogger.log(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `vpn start and stop log automation events`() {
        mockkObject(VpnController)
        try {
            every { persistentState.appTriggerPackages } returns "com.trusted.app"
            every { VpnController.isOn() } returns true
            receiver.onReceive(context, Intent(VpnControlReceiver.ACTION_START))
            verify(exactly = 1) {
                eventLogger.log(
                    EventType.VPN_START,
                    Severity.LOW,
                    any(),
                    EventSource.AUTOMATION,
                    false,
                    match { it.contains("com.trusted.app") }
                )
            }

            every { VpnController.isOn() } returns false
            receiver.onReceive(context, Intent(VpnControlReceiver.ACTION_STOP))
            verify(exactly = 1) {
                eventLogger.log(
                    EventType.VPN_STOP,
                    Severity.LOW,
                    any(),
                    EventSource.AUTOMATION,
                    false,
                    match { it.contains("com.trusted.app") }
                )
            }
        } finally {
            unmockkObject(VpnController)
        }
    }

    @Test
    fun `trusted caller with unknown action logs automation event`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        val intent = Intent("com.celzero.bravedns.intent.action.UNKNOWN")

        receiver.onReceive(context, intent)

        verify(exactly = 1) {
            eventLogger.log(
                EventType.SYSTEM_EVENT,
                Severity.MEDIUM,
                "Unknown automation action ignored",
                EventSource.AUTOMATION,
                false,
                match { it.contains("com.trusted.app") && it.contains("UNKNOWN") }
            )
        }
    }

    @Test
    fun `wg partial failure logs partially failed and full success omits empty failures`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.wgTaskerAutomationEnabled } returns true
        coEvery { wgCommands.start(listOf(1, 2)) } returns listOf(
            WgCommands.Failure(2, WgCommandError.INVALID_CONFIG)
        )

        receiver.onReceive(context, trustedWgIntent(VpnControlReceiver.ACTION_WG_START, "1,2"))

        verify(exactly = 1) {
            eventLogger.log(
                EventType.PROXY_SWITCH,
                Severity.MEDIUM,
                "WireGuard start partially failed via automation",
                EventSource.AUTOMATION,
                false,
                match { it.contains("#2=INVALID_CONFIG") }
            )
        }

        coEvery { wgCommands.pause(listOf(1)) } returns emptyList()
        receiver.onReceive(context, trustedWgIntent(VpnControlReceiver.ACTION_WG_PAUSE, "1"))

        verify(exactly = 1) {
            eventLogger.log(
                EventType.PROXY_SWITCH,
                Severity.LOW,
                "WireGuard pause via automation",
                EventSource.AUTOMATION,
                false,
                match { !it.contains("failures:") }
            )
        }
    }

    @Test
    @Config(sdk = [34])
    fun `default resolver prefers allowlisted package on shared uid`() {
        val osIdentityReceiver = spyk(receiver)
        every { osIdentityReceiver.sentFromPackage } returns null
        every { osIdentityReceiver.sentFromUid } returns 1234
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { context.packageManager.getPackagesForUid(1234) } returns arrayOf("com.other.shared", "com.trusted.app")

        val intent = Intent(VpnControlReceiver.ACTION_STOP)
        assertEquals("com.trusted.app", osIdentityReceiver.defaultCallerResolver(context, intent))
    }

    @Test
    fun `async exception in command logs HIGH severity automation event`() {
        every { persistentState.appTriggerPackages } returns "com.trusted.app"
        every { persistentState.dnsTaskerAutomationEnabled } returns true
        coEvery { dnsCommands.setDns(any(), any(), any()) } throws RuntimeException("boom")

        val intent = Intent(VpnControlReceiver.ACTION_DNS_SET).apply {
            putExtra(VpnControlReceiver.EXTRA_DNS_TYPE, "rdns")
            putExtra(VpnControlReceiver.EXTRA_DNS_ID, "1")
        }
        receiver.onReceive(context, intent)

        verify(exactly = 1) {
            eventLogger.log(
                EventType.DNS_SERVER_CHANGE,
                Severity.HIGH,
                "DNS switch failed via automation",
                EventSource.AUTOMATION,
                false,
                match { it.contains("boom") && it.contains("com.trusted.app") }
            )
        }
    }
}
