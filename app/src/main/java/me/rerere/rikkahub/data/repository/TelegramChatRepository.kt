package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.db.dao.TelegramChatDao
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity

class TelegramChatRepository(private val dao: TelegramChatDao) {
    suspend fun getByChatId(chatId: Long): TelegramChatEntity? = dao.getByChatId(chatId)
    suspend fun getByConversationId(conversationId: String): TelegramChatEntity? =
        dao.getByConversationId(conversationId)
    suspend fun listByConversationId(conversationId: String): List<TelegramChatEntity> =
        dao.listByConversationId(conversationId)
    suspend fun listAll(): List<TelegramChatEntity> = dao.listAll()
    suspend fun upsert(row: TelegramChatEntity) = dao.upsert(row)
    suspend fun deleteByChatId(chatId: Long) = dao.deleteByChatId(chatId)
    suspend fun deleteByConversationId(conversationId: String) =
        dao.deleteByConversationId(conversationId)
    suspend fun touch(chatId: Long, ms: Long) = dao.touch(chatId, ms)
}
