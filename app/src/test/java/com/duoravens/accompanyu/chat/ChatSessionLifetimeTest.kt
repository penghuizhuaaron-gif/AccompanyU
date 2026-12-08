package com.duoravens.accompanyu.chat

import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSessionLifetimeTest {
    /** 验证记忆库打开失败时直接返回失败值，会话初始化和交付均不执行。 */
    @Test
    fun returnsOpenFailureWithoutInitializingSession() {
        runBlocking {
            val openFailure = IllegalStateException("打开失败")
            val result = withChatSession<TrackedMemory, Unit>(
                ioDispatcher = Dispatchers.IO,
                openMemory = { Result.failure(openFailure) },
                initialize = { error("记忆库尚未打开") },
                useSession = { error("会话尚未初始化") },
            )

            assertEquals(openFailure, result.exceptionOrNull())
        }
    }

    /** 验证初始化返回失败时关闭记忆库，并把失败值交给调用方。 */
    @Test
    fun closesMemoryWhenInitializationFails() {
        runBlocking {
            val memory = TrackedMemory()
            val readFailure = IllegalStateException("读取历史失败")
            val failure = withChatSession(
                ioDispatcher = Dispatchers.IO,
                openMemory = { Result.success(memory) },
                initialize = { Result.failure(readFailure) },
                useSession = { _: Unit -> error("会话尚未打开") },
            ).exceptionOrNull()

            assertTrue(failure is IllegalStateException)
            assertEquals(readFailure.message, failure?.message)
            assertEquals(1, memory.closeCount)
        }
    }

    /** 验证读取历史期间取消时关闭记忆库，且取消的会话不会交给界面。 */
    @Test
    fun closesMemoryWhenCancelledDuringInitialization() {
        runBlocking {
            val memory = TrackedMemory()
            val reading = CompletableDeferred<Unit>()
            val finishRead = CountDownLatch(1)
            var opened = false
            val opening = launch {
                withChatSession(
                    ioDispatcher = Dispatchers.IO,
                    openMemory = { Result.success(memory) },
                    initialize = {
                        reading.complete(Unit)
                        check(finishRead.await(5, TimeUnit.SECONDS))
                        Result.success(Unit)
                    },
                    useSession = { opened = true },
                )
            }

            try {
                withTimeout(5_000) { reading.await() }
                opening.cancel()
            } finally {
                finishRead.countDown()
                opening.join()
            }

            assertFalse(opened)
            assertEquals(1, memory.closeCount)
        }
    }

    /** 验证取消已打开的会话时，发送任务的清理先于记忆库关闭。 */
    @Test
    fun waitsForSessionChildrenBeforeClosingMemory() {
        runBlocking {
            val memory = TrackedMemory()
            val sending = CompletableDeferred<Unit>()
            val closedDuringSendCleanup = CompletableDeferred<Boolean>()
            val session = launch {
                withChatSession(
                    ioDispatcher = Dispatchers.IO,
                    openMemory = { Result.success(memory) },
                    initialize = { Result.success(it) },
                    useSession = {
                        coroutineScope {
                            launch {
                                try {
                                    sending.complete(Unit)
                                    awaitCancellation()
                                } finally {
                                    closedDuringSendCleanup.complete(it.closeCount != 0)
                                }
                            }
                            awaitCancellation()
                        }
                    },
                )
            }

            try {
                withTimeout(5_000) { sending.await() }
                assertEquals(0, memory.closeCount)
            } finally {
                session.cancelAndJoin()
            }

            assertTrue(closedDuringSendCleanup.isCompleted)
            assertFalse(closedDuringSendCleanup.await())
            assertEquals(1, memory.closeCount)
        }
    }

    private class TrackedMemory : Closeable {
        @Volatile
        var closeCount: Int = 0
            private set

        /** 记录一次关闭操作。 */
        override fun close() {
            closeCount++
        }
    }
}
