package com.stmini.core.model

import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class Phase2ContractTest {
    @Test fun scopesAndMessageTargetsAreExplicitAndImmutable() {
        val key = ScopeKey.of(VariableScopeKind.MESSAGE, chatId = ChatId("chat"), messageId = MessageId("msg"), swipeId = "swipe-1")
        assertEquals(VariableScopeKind.MESSAGE, key.kind)
        assertEquals(2, MessageIndexTarget.NumericIndex(-1).resolveIndex(3))
        assertEquals(0, MessageIndexTarget.NumericIndex(-3).resolveIndex(3))
        assertNull(MessageIndexTarget.LatestNonSystem.resolveIndex(3))
        assertThrows(IllegalArgumentException::class.java) { ScopeKey.of(VariableScopeKind.MESSAGE) }
    }

    @Test fun swipesStayAlignedAndDeletionReindexesAllPerSwipeData() {
        val message = ChatMessage.of(MessageId("m"), "assistant", "A", null, "two", listOf("one", "two", "three"), 1, false, 0, RawJsonDocument.empty(), listOf(RawJsonDocument.fromJsonString("{\"v\":1}")), listOf(RawJsonDocument.fromJsonString("{\"i\":1}")))
        assertEquals(3, message.swipesData.size)
        assertEquals("{}", message.swipesData[2].root.toString())
        val deleted = message.withoutSwipe(0)
        assertEquals(listOf("two", "three"), deleted.swipes)
        assertEquals(0, deleted.activeSwipeIndex)
        assertEquals("{}", deleted.swipesData[0].root.toString())
        assertEquals("{}", deleted.swipesInfo[0].root.toString())
        assertEquals("two", deleted.text)
        assertThrows(UnsupportedOperationException::class.java) { (message.swipesData as MutableList).clear() }
    }

    @Test fun bridgeContractsFreezeMapsAndCarryOpaqueOriginBinding() {
        val revisions = linkedMapOf("chat:c" to 3L)
        val envelope = BridgeRequestEnvelope.of("r", "f", "write", 4, 3, RawJsonDocument.empty(), runtimeId = "rt", targetRevisions = revisions, messageKind = BridgeMessageKind.REQUEST)
        revisions["chat:c"] = 8
        assertEquals(3L, envelope.targetRevisions.getValue("chat:c"))
        assertThrows(UnsupportedOperationException::class.java) { (envelope.targetRevisions as MutableMap).clear() }
        val frame = FrameRegistration.of("f", FrameKind.MESSAGE_FRAME, "null", 4, authMode = OriginAuthMode.OPAQUE_WINDOW_PROXY, tokenGeneration = 2)
        val handle = FrameHandle.of("f", "rotated", 4, emptySet(), authMode = frame.authMode, tokenGeneration = 3)
        assertEquals("null", frame.expectedOrigin)
        assertEquals(OriginAuthMode.OPAQUE_WINDOW_PROXY, handle.authMode)
        assertTrue(handle.tokenGeneration > frame.tokenGeneration)
        val rotated = handle.rotated("next-token")
        assertEquals(handle.tokenGeneration + 1, rotated.tokenGeneration)
        assertThrows(IllegalArgumentException::class.java) { handle.rotated(handle.frameToken) }
    }

    @Test fun recallAndEmbeddingValuesAreDeeplyFrozen() {
        val tags = linkedSetOf("fact")
        val sources = mutableListOf(MessageId("m1"))
        val atom = RecallAtom.of("a", MemoryScopeKind.CHAT, "c", "fact", "content", .8, .9, tags, ChatId("c"), sources, 1, 2, 3, RawJsonDocument.fromJsonString("{\"nested\":{\"x\":1}}"))
        tags += "changed"; sources += MessageId("m2")
        assertEquals(setOf("fact"), atom.tags)
        assertEquals(1, atom.sourceMessageIds.size)
        assertThrows(UnsupportedOperationException::class.java) { (atom.tags as MutableSet).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (atom.sourceMessageIds as MutableList).clear() }
        val input = floatArrayOf(1f, 2f); val vector = EmbeddingVector.of(input); input[0] = 9f
        val returned = vector.copyValues(); returned[1] = 8f
        assertArrayEquals(floatArrayOf(1f, 2f), vector.copyValues())
        assertEquals(CapabilityLevel.L1, CapabilityManifest.detect(RawJsonDocument.fromJsonString("{\"mvu\":true,\"regex_scripts\":[]}")).level)
    }

    @Test fun fiveCommunityCardsParseLosslesslyAndRetainStructuralMarkers() {
        val base = Path.of("D:/STmini/docs_archive/test_cards")
        val files = listOf("mvu_sample_card.json", "tavern_helper_script_card.json", "th_probe_card.json", "world_simulator_render_card.json", "xiaobaix_chicago_world.json")
        val docs = files.associateWith { name ->
            val source = Files.readString(base.resolve(name))
            val doc = RawJsonDocument.fromJsonString(source)
            assertTrue(doc.canonicalEquals(RawJsonDocument.fromJsonString(doc.root.toString())), name)
            doc
        }
        val mvu = docs.getValue("mvu_sample_card.json").root.toString()
        assertTrue(mvu.contains("regex_scripts") && mvu.contains("mvu"))
        val scriptCard = docs.getValue("tavern_helper_script_card.json").root.jsonObject["data"]!!.jsonObject["extensions"]!!.jsonObject["tavern_helper"]!!.jsonObject["scripts"]!!
        assertTrue(scriptCard.toString().contains("content") && scriptCard.toString().contains("id"))
        val legacyDoc = docs.getValue("th_probe_card.json").root.jsonObject["data"]!!.jsonObject["extensions"]!!.jsonObject["th_scripts"]!!
        assertTrue(legacyDoc.toString().contains("/setvar"))
        assertTrue(legacyDoc.toString().contains("init-bag"))
        assertTrue(legacyDoc.toString().contains("string-entry-ok"))
        val legacyManifest = CapabilityManifest.detect(docs.getValue("th_probe_card.json"))
        assertEquals("array_mixed", legacyManifest.detectedFormats["th_scripts"])
        val rendered = docs.getValue("world_simulator_render_card.json").root.toString()
        assertTrue(rendered.contains("<div") && rendered.contains("<script"))
        val world = docs.getValue("xiaobaix_chicago_world.json").root.jsonObject
        assertTrue(world.containsKey("entries") && world.containsKey("originalData"))
        assertTrue(world.toString().contains("varevent"))
    }
}
