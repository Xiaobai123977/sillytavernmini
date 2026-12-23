package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RuntimePersistenceContractTest {
    private class Persistence : RuntimeStatePersistencePort {
        val values = mutableMapOf<String, ByteArray>()
        override suspend fun load(key: String) = values[key]?.copyOf()
        override suspend fun save(key: String, bytes: ByteArray) { values[key] = bytes.copyOf() }
        override suspend fun delete(key: String) { values.remove(key) }
    }

    @Test fun `scoped variables reload after repository recreation`() = runBlocking {
        val disk = Persistence()
        val scope = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("room-a"))
        val first = ScopedVariableRepositoryImpl(disk)
        val saved = first.write(scope, 31, 0, RawJsonDocument.fromJsonString("{\"tone\":\"warm\"}"))
        assertTrue(saved is DomainResult.Ok)
        val restarted = ScopedVariableRepositoryImpl(disk)
        val loaded = restarted.read(scope, 32) as DomainResult.Ok
        assertEquals("warm", loaded.value.data.root.jsonObject["tone"]?.toString()?.trim('"'))
    }

    @Test fun `extension document namespaces reload after store recreation`() = runBlocking {
        val disk = Persistence()
        val first = ExtensionDocumentStoreImpl(disk)
        val written = first.write("community-card", "lwb-state3", 12, 0,
            RawJsonDocument.fromJsonString("{\"count\":7}"))
        assertTrue(written is DomainResult.Ok)
        assertTrue(first.revokeEpoch(12) > 0)

        val restarted = ExtensionDocumentStoreImpl(disk)
        val restored = restarted.read("community-card", "lwb-state3", 13) as DomainResult.Ok
        assertEquals("7", restored.value?.root?.jsonObject?.get("count")?.toString())
        val trees = restarted.readRaw("community-card", 13) as DomainResult.Ok
        assertTrue(trees.value.root.toString().contains("lwb-state3"))
    }
}
