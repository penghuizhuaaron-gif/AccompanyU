package com.duoravens.accompanyu.chat

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import com.duoravens.accompanyu.character.Character
import com.duoravens.accompanyu.character.DefaultCharacter
import com.duoravens.charactermemory.initializeMemoryFixture
import com.duoravens.charactermemory.model.FactVectorStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

/** 打开 Debug 包的独立测试角色，并报告本地向量的准备状态。 */
internal class ChatStartup {
    val canOpenWithoutKey = true
    val title = "聊天"
    private val vectorStatus = MutableStateFlow<FactVectorStatus?>(null)

    /**
     * 为聊天页显示设备端向量准备状态。
     * @return 状态文案，或测试库尚未打开时的空值。
     */
    @Composable
    fun subtitle(): String? = when (vectorStatus.collectAsState().value) {
        FactVectorStatus.BUILDING -> "向量构建中"
        FactVectorStatus.READY -> "向量已就绪"
        FactVectorStatus.UNAVAILABLE -> "向量不可用"
        null -> null
    }

    /**
     * 在后台初始化独立测试库，然后交付使用正式收发流程的会话。
     * @param context 用于打开测试角色库的应用上下文。
     * @param apiKey 后续发送使用的 DeepSeek Key，可在启动时为空。
     * @param useSession 使用已打开会话的操作。
     * @return 会话正常结束，或预置和打开失败的原因。
     */
    suspend fun open(
        context: Context,
        apiKey: String,
        useSession: suspend (ChatSession) -> Unit,
    ): Result<Unit> {
        vectorStatus.value = null
        withContext(Dispatchers.IO) { initializeMemoryFixture(context, character.dbName) }
            .getOrElse { return Result.failure(it) }
        vectorStatus.value = FactVectorStatus.BUILDING
        return ChatSession.open(context, character, apiKey, { vectorStatus.value = it }, useSession)
            .onFailure { vectorStatus.value = null }
    }

    private companion object {
        val character = checkNotNull(Character.parse(
            uuid = "00000000-0000-4000-8000-000000000002",
            name = DefaultCharacter.NAME,
            profileText = DefaultCharacter.PROFILE_TEXT,
            dbName = "memory_debug_fixture.db",
        ))
    }
}
