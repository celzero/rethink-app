/*
 * Copyright 2024 RethinkDNS and its authors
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

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object Daemons {

    private fun makeExecutor(tag: String): ExecutorService = Executors.newSingleThreadExecutor(Factory(tag))

    fun make(tag: String) = makeExecutor(tag).asCoroutineDispatcher()
    fun makeThread(tag: String): ExecutorService = makeExecutor(tag)
    fun <T> ioDispatcher(tag: String, default: T, s: CoroutineScope) = CoFactory(tag, default, s, makeExecutor(tag))
}

class CoFactory<T>(
    private val tag: String,
    private val default: T,
    private val scope: CoroutineScope,
    // keep the ExecutorService reachable so it can be shut down when the scope dies;
    // ExecutorCoroutineDispatcher.close() (which shuts the executor down)
    private val executor: ExecutorService
) {
    data class Msg<T>(val m: suspend () -> T, val reply: Channel<Deferred<T>>)

    private val closed = AtomicBoolean(false)
    private val taskChannel = Channel<Msg<T>>(Channel.UNLIMITED)
    private val d: CoroutineDispatcher = executor.asCoroutineDispatcher()

    init {
        if (!scope.isActive) {
            close()
        } else {
            tasks()
            monitorCancellation()
        }
    }

    /** Idempotently stops accepting tasks and shuts down the underlying executor. */
    fun close() {
        if (closed.compareAndSet(false, true)) {
            taskChannel.close()
            while (true) {
                val pending = taskChannel.tryReceive().getOrNull() ?: break
                pending.reply.close()
            }
            executor.shutdown()
        }
    }

    internal fun isShutdown(): Boolean = executor.isShutdown

    private fun monitorCancellation() =
        scope.launch(Dispatchers.Default, start = CoroutineStart.ATOMIC) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    close()
                }
            }
        }

    private fun <T> ioAsync(f: suspend () -> T): Deferred<T> {
        return scope.async(CoroutineName(tag) + d) { f() }
    }

    private fun io(f: suspend () -> Unit) =
        scope.launch(CoroutineName(tag) + d) { f() }

    private suspend fun dispatch(f: suspend () -> T): Deferred<T> {
        val reply: Channel<Deferred<T>> = takeChannel()
        taskChannel.send(Msg(f, reply))
        val d = reply.receive()
        recycleChannel(reply)
        return d
    }

    suspend fun tryDispatch(f: suspend() -> T): T {
        if (closed.get()) return default
        return try {
            dispatch(f).await()
        } catch (e: Exception) {
            Logger.v(Logger.LOG_TAG_VPN, "err in tryDispatch: ${e.message}")
            default
        }
    }

    private fun tasks() = io {
        for (task in taskChannel) {
            var sent = false
            try {
                val d = ioAsync(task.m)
                task.reply.send(d)
                sent = true
            } finally {
                if (!sent) {
                    task.reply.close()
                }
            }
        }
    }

    // create a stack pooling for reply channels, pool for 20 channels with get and recycle
    private val channels = ArrayDeque<Channel<Deferred<T>>>(20)
    private val channelsMutex: Mutex = Mutex()

    private suspend fun takeChannel(): Channel<Deferred<T>> {
        channelsMutex.lock()
        if (channels.isEmpty()) {
            channelsMutex.unlock()
            return Channel(Channel.RENDEZVOUS)
        }
        // changes for android 15, removeLast() is replaced with removeAt(size - 1)
        val x = channels.removeAt(channels.size - 1)
        channelsMutex.unlock()
        return x
    }

    // always recycle the exhausted channel, ie., the channel that is completed all the receives
    private suspend fun recycleChannel(c: Channel<Deferred<T>>) {
        channelsMutex.lock()
        if (channels.size < 40) {
            channels.add(c)
        }
        channelsMutex.unlock()
    }

}

// adopted from: java.util.concurrent.Executors.DefaultThreadFactory
class Factory(tag: String = "d"): ThreadFactory {
    private val group: ThreadGroup?
    private val threadNumber = AtomicInteger(1)
    private val namePrefix: String

    init {
        val s = System.getSecurityManager()
        group = if ((s != null)) s.threadGroup else Thread.currentThread().threadGroup
        namePrefix = tag + poolNumber.getAndIncrement() + "t"
    }

    override fun newThread(r: Runnable): Thread {
        val t = Thread(
            group, r,
            namePrefix + threadNumber.getAndIncrement(),
            0
        )
        // this was false before, now setting it to true as we are creating only Daemon threads
        // through this call
        t.isDaemon = true
        if (t.priority != Thread.NORM_PRIORITY) t.priority = Thread.NORM_PRIORITY
        return t
    }

    companion object {
        private val poolNumber = AtomicInteger(1)
    }
}
