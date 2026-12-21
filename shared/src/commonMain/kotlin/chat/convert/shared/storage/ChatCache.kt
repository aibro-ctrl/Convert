package chat.convert.shared.storage

import app.cash.sqldelight.db.SqlDriver
import chat.convert.shared.db.ConvertDatabase
import chat.convert.shared.model.Conversation
import chat.convert.shared.model.Message
import chat.convert.shared.network.convertJson
import kotlinx.datetime.Clock

/** SQLDelight-backed offline cache. Corrupt or incompatible rows are skipped, never crash the UI. */
class ChatCache(driver: SqlDriver) {
    private val database = ConvertDatabase(driver)
    private val queries get() = database.chatQueries

    fun cacheConversations(items: List<Conversation>) {
        val now = Clock.System.now().toString()
        queries.transaction {
            items.forEach { c ->
                queries.upsertConversation(
                    id = c.id,
                    type = c.type,
                    name = c.name,
                    avatar_url = c.avatarUrl,
                    last_message_text = c.lastMessage?.content,
                    last_message_at = c.lastMessageAt,
                    unread_count = c.unreadCount.toLong(),
                    is_muted = if (c.isMuted) 1 else 0,
                    is_favorites = if (c.isFavorites) 1 else 0,
                    payload = convertJson.encodeToString(Conversation.serializer(), c),
                    updated_at = now,
                )
            }
        }
    }

    fun cachedConversations(): List<Conversation> =
        queries.selectConversations().executeAsList().mapNotNull { payload ->
            runCatching { convertJson.decodeFromString(Conversation.serializer(), payload) }.getOrNull()
        }

    fun removeConversation(id: String) = queries.deleteConversation(id)

    fun cacheMessages(messages: List<Message>) {
        queries.transaction {
            messages.forEach { m ->
                queries.upsertMessage(
                    id = m.id,
                    conversation_id = m.conversationId,
                    sender_id = m.senderId,
                    content = m.content,
                    type = m.type,
                    created_at = m.createdAt,
                    reply_to_preview = m.replyToPreview,
                    payload = convertJson.encodeToString(Message.serializer(), m),
                )
            }
        }
    }

    fun cachedMessages(conversationId: String): List<Message> =
        queries.selectMessages(conversationId).executeAsList().mapNotNull { payload ->
            runCatching { convertJson.decodeFromString(Message.serializer(), payload) }.getOrNull()
        }

    fun removeMessage(id: String) = queries.deleteMessage(id)

    fun clear() = queries.clearAll()

    fun clearConversation(conversationId: String) {
        queries.clearMessages()
        queries.deleteConversation(conversationId)
    }
}
