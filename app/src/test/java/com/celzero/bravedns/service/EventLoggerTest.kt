/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.service

import com.celzero.bravedns.database.Event
import com.celzero.bravedns.database.EventDao
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class EventLoggerTest {

    private var loggerToClose: EventLogger? = null

    @After
    fun tearDown() {
        loggerToClose?.let { logger ->
            runCatching {
                val scopeField = EventLogger::class.java.getDeclaredField("scope").apply {
                    isAccessible = true
                }
                (scopeField.get(logger) as? CoroutineScope)?.cancel()
            }
            runCatching {
                val dispField = EventLogger::class.java.getDeclaredField("dispatcher").apply {
                    isAccessible = true
                }
                (dispField.get(logger) as? ExecutorCoroutineDispatcher)?.close()
            }
        }
        loggerToClose = null
    }

    @Test
    fun `default userAction derives from EventSource UI across log overloads`() {
        val inserted = Collections.synchronizedList(mutableListOf<Event>())
        val latch = CountDownLatch(6)
        val dao = mockk<EventDao>()
        coEvery { dao.insert(any()) } answers {
            inserted.add(firstArg())
            latch.countDown()
        }

        val logger = EventLogger(dao).also { loggerToClose = it }

        logger.log(EventType.UI_SETTING_CHANGED, Severity.LOW, "base ui", EventSource.UI)
        logger.logLow(EventType.UI_TOGGLE, "low ui", EventSource.UI)
        logger.logMedium(EventType.UI_SETTING_CHANGED, "med ui", EventSource.UI)
        logger.logHigh(EventType.FW_RULE_MODIFIED, "high ui", EventSource.UI)
        logger.logCritical(EventType.UI_SETTING_CHANGED, "crit ui", EventSource.UI)
        logger.logLow(EventType.VPN_RESTART, "low vpn", EventSource.VPN)

        assertTrue("Timed out waiting for async event inserts", latch.await(5, TimeUnit.SECONDS))
        assertEquals(6, inserted.size)
        assertTrue(inserted[0].userAction)
        assertTrue(inserted[1].userAction)
        assertTrue(inserted[2].userAction)
        assertTrue(inserted[3].userAction)
        assertTrue(inserted[4].userAction)
        assertFalse(inserted[5].userAction)
    }

    @Test
    fun `explicit userAction overrides source default`() {
        val inserted = Collections.synchronizedList(mutableListOf<Event>())
        val latch = CountDownLatch(2)
        val dao = mockk<EventDao>()
        coEvery { dao.insert(any()) } answers {
            inserted.add(firstArg())
            latch.countDown()
        }

        val logger = EventLogger(dao).also { loggerToClose = it }

        logger.logLow(EventType.UI_SETTING_CHANGED, "ui non user", EventSource.UI, userAction = false)
        logger.logLow(EventType.VPN_STOP, "vpn user", EventSource.VPN, userAction = true)

        assertTrue("Timed out waiting for async event inserts", latch.await(5, TimeUnit.SECONDS))
        assertEquals(2, inserted.size)
        assertFalse(inserted[0].userAction)
        assertTrue(inserted[1].userAction)
    }
}
