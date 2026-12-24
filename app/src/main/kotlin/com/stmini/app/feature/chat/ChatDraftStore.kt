package com.stmini.app.feature.chat

import com.stmini.core.model.ChatId
import java.util.concurrent.ConcurrentHashMap

object ChatDraftStore {
    private val drafts = ConcurrentHashMap<String, String>()

    fun get(chatId: ChatId): String = drafts[chatId.value].orEmpty()

    fun set(chatId: ChatId, text: String) {
        if (text.isEmpty()) drafts.remove(chatId.value) else drafts[chatId.value] = text
    }

    fun clear(chatId: ChatId) {
        drafts.remove(chatId.value)
    }
}
