package com.duoravens.accompanyu.chat

import android.content.Context
import androidx.compose.runtime.Composable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 打开正式聊天的默认角色。 */
internal class ChatStartup {
    val canOpenWithoutKey = false
    val title = "聊天"

    /**
     * 提供聊天页的可选副标题。
     * @return 正式聊天的副标题为空。
     */
    @Composable
    fun subtitle(): String? = null

    /**
     * 打开默认角色的会话。
     * @param context 用于读取角色目录和打开记忆库的应用上下文。
     * @param apiKey 已保存的 DeepSeek Key。
     * @param useSession 使用已打开会话的操作。
     * @return 会话正常结束，或打开失败的原因。
     */
    suspend fun open(
        context: Context,
        apiKey: String,
        useSession: suspend (ChatSession) -> Unit,
    ): Result<Unit> {
        val character = withContext(Dispatchers.IO) { ChatSession.loadDefaultCharacter(context) }
            .getOrElse { return Result.failure(it) }
        return ChatSession.open(context, character, apiKey, useSession = useSession)
    }
}
