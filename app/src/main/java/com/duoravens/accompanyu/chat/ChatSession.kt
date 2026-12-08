package com.duoravens.accompanyu.chat

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import com.duoravens.accompanyu.character.AppDb
import com.duoravens.accompanyu.character.Character
import com.duoravens.accompanyu.character.CharacterTable
import com.duoravens.accompanyu.character.DefaultCharacter
import com.duoravens.charactermemory.CharacterMemory
import com.duoravens.charactermemory.model.FactVectorStatus
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.llm.DeepSeekClient
import com.duoravens.text.NonBlankText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal const val CHAT_HISTORY_LIMIT = 200

/** 已完成初始化的聊天会话，调用方只能发送消息和更新凭据。 */
internal class ChatSession private constructor(
    val initialMessages: List<SavedMessage>,
    private val sender: SendMessage,
    private val client: DeepSeekClient,
) {
    /**
     * 在 I/O 调度器上发送一轮聊天。
     * @param text 已验证的用户正文。
     * @param observer 本轮可选的发送观察器。
     * @return 本轮已提交的消息，或发送失败的原因。
     */
    suspend fun send(text: NonBlankText, observer: SendTurnObserver?): SendResult = withContext(Dispatchers.IO) {
        val cancellation = CancellationSignal()
        val handle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) cancellation.cancel()
        }
        try {
            runInterruptible { sender.send(text, observer, cancellation) }
        } finally {
            handle?.dispose()
        }
    }

    /**
     * 更新后续请求使用的凭据。
     * @param apiKey 已保存的 DeepSeek Key。
     */
    fun updateApiKey(apiKey: String) {
        client.apiKey = apiKey
    }

    companion object {
        /**
         * 打开指定角色的会话，并在主线程交给界面使用。
         * @param context 用于打开记忆库的应用上下文。
         * @param character 当前会话的角色配置。
         * @param apiKey 打开会话时已保存的 DeepSeek Key。
         * @param onVectorStatus 可选的向量准备状态观察器。
         * @param useSession 使用已初始化会话的操作，返回或取消时释放记忆库。
         * @return 会话正常结束，或会话打开失败的原因。
         */
        suspend fun open(
            context: Context,
            character: Character,
            apiKey: String,
            onVectorStatus: ((FactVectorStatus) -> Unit)? = null,
            useSession: suspend (ChatSession) -> Unit,
        ): Result<Unit> {
            val client = DeepSeekClient(apiKey, context)
            return withChatSession(
                ioDispatcher = Dispatchers.IO,
                openMemory = {
                    CharacterMemory.open(context, character.dbName, client, client, onVectorStatus = onVectorStatus)
                },
                initialize = { memory -> create(character, memory, client) },
                useSession = { session -> withContext(Dispatchers.Main) { useSession(session) } },
            )
        }

        /**
         * 从角色目录读取默认角色，目录中缺少该角色时写入默认配置。
         * @param context 用于打开角色目录的应用上下文。
         * @return 默认角色的配置，或角色目录读取、写入失败的原因。
         */
        internal fun loadDefaultCharacter(context: Context): Result<Character> = try {
            AppDb(context).use { db -> loadDefaultCharacter(CharacterTable(db)) }
        } catch (error: SQLiteException) {
            Result.failure(error)
        }

        /**
         * 从角色目录取得默认角色，缺失时先保存默认配置。
         * @param store 可查询和写入角色的目录。
         * @return 目录中可用的默认角色，或读取、写入失败的原因。
         */
        internal fun loadDefaultCharacter(store: CharacterTable): Result<Character> {
            val saved = store.get(DefaultCharacter.UUID).getOrElse { return Result.failure(it) }
            if (saved != null) return Result.success(saved)
            val character = DefaultCharacter.create()
            return store.save(character).map { character }
        }

        /**
         * 读取初始历史并组装会话的发送能力。
         * @param character 正在聊天的角色。
         * @param memory 当前角色已打开的记忆库。
         * @param client 供当前会话发起模型请求的客户端。
         * @return 带有初始历史且可发送消息的会话，或历史读取失败的原因。
         */
        private fun create(character: Character, memory: CharacterMemory, client: DeepSeekClient): Result<ChatSession> =
            memory.latest(CHAT_HISTORY_LIMIT).map { messages ->
                ChatSession(messages, SendMessage(memory, character, client), client)
            }
    }
}
