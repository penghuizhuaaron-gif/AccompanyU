package com.duoravens.accompanyu.chat

import java.io.Closeable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 在 I/O 调度器上持有记忆库，直到会话及其子任务结束。初始化失败或取消时也关闭记忆库。
 *
 * @param ioDispatcher 用于打开、初始化和关闭记忆库的调度器。
 * @param openMemory 打开会话使用的记忆库。
 * @param initialize 使用已打开的记忆库初始化会话。
 * @param useSession 使用已初始化的会话。会话的并发任务须归入此调用的协程作用域。
 * @return 会话正常结束，或打开、初始化记忆库时返回的失败。
 */
internal suspend fun <Memory : Closeable, Session> withChatSession(
    ioDispatcher: CoroutineDispatcher,
    openMemory: () -> Result<Memory>,
    initialize: (Memory) -> Result<Session>,
    useSession: suspend (Session) -> Unit,
): Result<Unit> = withContext(ioDispatcher) {
    ensureActive()
    val memory = openMemory().getOrElse { return@withContext Result.failure(it) }
    memory.use {
        ensureActive()
        val session = initialize(memory).getOrElse { return@withContext Result.failure(it) }
        ensureActive()
        coroutineScope { useSession(session) }
    }
    Result.success(Unit)
}
