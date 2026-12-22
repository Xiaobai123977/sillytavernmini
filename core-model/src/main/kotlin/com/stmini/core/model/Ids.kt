package com.stmini.core.model

@JvmInline value class CharacterId(val value: String) { init { validateId(value) } }
@JvmInline value class WorldbookId(val value: String) { init { validateId(value) } }
@JvmInline value class PresetId(val value: String) { init { validateId(value) } }
@JvmInline value class RegexScriptId(val value: String) { init { validateId(value) } }
@JvmInline value class QuickReplySetId(val value: String) { init { validateId(value) } }
@JvmInline value class PersonaId(val value: String) { init { validateId(value) } }
@JvmInline value class GroupId(val value: String) { init { validateId(value) } }
@JvmInline value class ChatId(val value: String) { init { validateId(value) } }
@JvmInline value class MessageId(val value: String) { init { validateId(value) } }
@JvmInline value class ProviderId(val value: String) { init { validateId(value) } }
@JvmInline value class PoolEntryId(val value: String) { init { validateId(value) } }

private fun validateId(value: String) {
    require(value.isNotBlank() && value.length <= 128 && '/' !in value && '\\' !in value && ".." !in value) {
        "Invalid identifier"
    }
}
