package com.stmini.core.engine.worldinfo

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.LlmRequest
import com.stmini.core.model.WiEntryDraft
import com.stmini.core.model.WiRecommendAction
import com.stmini.core.model.WiRecommendRequest
import com.stmini.core.model.WiRecommendationCard
import com.stmini.core.model.WiRevisionSession
import com.stmini.core.model.WiRevisionTurn
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Batch11WorldInfoRecommenderTest {

    private val rawObjectBook = """
        {
          "name": "测试世界书",
          "scan_depth": 4,
          "custom_top": {"keep": true},
          "entries": {
            "0": {
              "uid": 0,
              "key": ["旧钥匙"],
              "keysecondary": ["门"],
              "comment": "古城门",
              "content": "古老的城门。",
              "constant": false,
              "selective": true,
              "order": 50,
              "position": 1,
              "disable": false,
              "unknown_entry_field": "preserved-root",
              "extensions": {"my_plugin_field": 42, "position": 3}
            },
            "5": {
              "uid": 5,
              "key": ["酒馆"],
              "comment": "月光酒馆",
              "content": "一间安静的小酒馆。",
              "constant": true,
              "selective": false,
              "order": 100,
              "position": 0,
              "disable": true
            }
          }
        }
    """.trimIndent()

    private fun serviceWith(vararg replies: String): Pair<WorldInfoRecommenderService, MutableList<LlmRequest>> {
        val requests = mutableListOf<LlmRequest>()
        var index = 0
        val svc = WorldInfoRecommenderService(executor = { req ->
            requests.add(req)
            val reply = replies[minOf(index, replies.lastIndex)]
            index++
            DomainResult.Ok(reply)
        })
        return svc to requests
    }

    @Test
    fun recommendParsesFencedJsonSkipsMalformedAndComputesDiffs() = runBlocking {
        val reply = """
            这是推荐结果：
            ```json
            {
              "suggestions": [
                {
                  "action": "ADD",
                  "rationale": "新角色登场",
                  "draft": {
                    "comment": "炼金术士艾琳",
                    "keys": ["艾琳", "炼金术士"],
                    "secondary_keys": ["药剂"],
                    "content": "住在月光酒馆后巷的炼金术士。",
                    "constant": false,
                    "selective": false,
                    "order": 120
                  }
                },
                {
                  "action": "UPDATE",
                  "target_uid": 0,
                  "rationale": "城门位置与设定更新",
                  "draft": {
                    "comment": "北境城门",
                    "keys": ["北境城门", "旧钥匙"],
                    "content": "修缮后的北境城门，由银甲守卫把守。",
                    "constant": false,
                    "selective": true,
                    "order": 80
                  }
                },
                {"action": "ADD", "draft": "not-an-object-should-be-skipped"},
                123,
                null
              ]
            }
            ```
            补充说明文字
        """.trimIndent()
        val (svc, requests) = serviceWith(reply)
        val longStory = "故事开场。" + "x".repeat(30_000) + "炼金术士艾琳推开城门。"
        val res = svc.recommend(
            WiRecommendRequest(
                worldbookId = "wb-11",
                worldbookName = "测试世界书",
                rawWorldbookJson = rawObjectBook,
                storyExcerpt = longStory,
                userFocus = "重点整理新登场人物与地点",
                maxSuggestions = 6,
            ),
        )
        assertTrue(res is DomainResult.Ok)
        val cards = (res as DomainResult.Ok).value
        assertEquals(2, cards.size)

        val add = cards[0]
        assertEquals(WiRecommendAction.ADD, add.action)
        assertEquals("炼金术士艾琳", add.proposed.comment)
        assertEquals(listOf("艾琳", "炼金术士"), add.proposed.keys)
        assertTrue(add.diffs.isNotEmpty())

        val upd = cards[1]
        assertEquals(WiRecommendAction.UPDATE, upd.action)
        assertEquals(0, upd.targetUid)
        assertNotNull(upd.existingSnapshot)
        assertEquals("古城门", upd.existingSnapshot?.comment)
        val labels = upd.diffs.map { it.fieldLabel }
        assertTrue("标题/备注" in labels, "expected comment diff in $labels")
        assertTrue("主关键词" in labels, "expected key diff in $labels")
        assertTrue("正文内容" in labels, "expected content diff in $labels")
        assertTrue("排序权重" in labels, "expected order diff in $labels")
        assertFalse("常驻" in labels, "constant unchanged should not appear in diffs")
        val orderDiff = upd.diffs.first { it.fieldLabel == "排序权重" }
        assertEquals("50", orderDiff.beforeValue)
        assertEquals("80", orderDiff.afterValue)

        assertEquals(1, requests.size)
        val sent = requests[0]
        assertTrue(sent.sessionKey?.contains("wb-11") == true, "sessionKey should be worldbook-scoped")
        val prompt = sent.messages.first().content
        assertTrue(prompt.length < 25_000, "prompt must be bounded, was ${prompt.length}")
        assertTrue(prompt.contains("重点整理新登场人物与地点"))
        assertTrue(prompt.contains("月光酒馆"))
        assertTrue(prompt.contains("炼金术士艾琳推开城门"))
    }

    @Test
    fun recommendMatchesUpdateByCommentCaseInsensitivelyAndBareArrays() = runBlocking {
        val bare = """
            [
              {"action": "UPDATE", "draft": {"comment": "moonlight", "content": "未匹配降级"}},
              {"action": "UPDATE", "comment": "月光酒馆", "draft": {"comment": "月光酒馆（新）", "content": "新的酒馆内容"}}
            ]
        """.trimIndent()
        val (svc, _) = serviceWith(bare)
        val res = svc.recommend(WiRecommendRequest("wb", "书", rawObjectBook, "月光酒馆的故事"))
        assertTrue(res is DomainResult.Ok)
        val cards = (res as DomainResult.Ok).value
        assertEquals(2, cards.size)
        assertEquals(WiRecommendAction.ADD, cards[0].action)
        assertEquals(WiRecommendAction.UPDATE, cards[1].action)
        assertEquals(5, cards[1].targetUid)
        assertEquals("月光酒馆（新）", cards[1].proposed.comment)
        assertEquals("新的酒馆内容", cards[1].proposed.content)

        val ciReply = """
            {"suggestions": [{"action": "UPDATE", "targetUid": 0, "draft": {"content": "仅改内容"}}]}
        """.trimIndent()
        val (svc2, _) = serviceWith(ciReply)
        val r2 = (svc2.recommend(WiRecommendRequest("wb", "书", rawObjectBook, "酒馆")) as DomainResult.Ok).value
        assertEquals(1, r2.size)
        assertEquals("古城门", r2[0].proposed.comment)
        assertEquals("仅改内容", r2[0].proposed.content)
        assertEquals(listOf("旧钥匙"), r2[0].proposed.keys)
    }

    @Test
    fun recommendHandlesEmptyOrMalformedOutputWithoutCrashing() = runBlocking {
        val (svc, _) = serviceWith("", "抱歉，我无法提供建议。", "{broken: [json,", "[]")
        repeat(4) {
            val res = svc.recommend(WiRecommendRequest("wb", "书", rawObjectBook, "剧情文本"))
            assertTrue(res is DomainResult.Ok, "expected Ok on malformed output #$it, got $res")
            assertTrue((res as DomainResult.Ok).value.isEmpty())
        }
        val emptyExcerpt = svc.recommend(WiRecommendRequest("wb", "书", rawObjectBook, "   "))
        assertTrue(emptyExcerpt is DomainResult.Err)
    }

    @Test
    fun reviseCardUpdatesDraftRecomputesDiffsAndAccumulatesHistory() = runBlocking {
        val (svc, requests) = serviceWith(
            """{"draft":{"comment":"月光酒馆·扩建版","keys":["酒馆","月光"],"content":"扩建后的两层酒馆。","order":70}}""",
            """{"draft":{"comment":"月光酒馆·扩建版","keys":["酒馆"],"content":"精简版客观描述。"}}""",
        )
        val original = WiRecommendationCard(
            id = "c1",
            action = WiRecommendAction.UPDATE,
            targetUid = 5,
            rationale = "扩建",
            proposed = WiEntryDraft(uid = 5, comment = "月光酒馆", keys = listOf("酒馆"), content = "旧内容"),
            existingSnapshot = WiEntryDraft(uid = 5, comment = "月光酒馆", keys = listOf("酒馆"), content = "旧内容", constant = true, order = 100),
            diffs = emptyList(),
        )
        val s1 = WiRevisionSession(card = original, history = listOf(WiRevisionTurn("user", "初始生成", 1L)))
        val r1 = svc.reviseCard(s1, "把标题加上扩建版，并把排序权重改成70", "酒馆剧情")
        assertTrue(r1 is DomainResult.Ok)
        val session1 = (r1 as DomainResult.Ok).value
        assertEquals("月光酒馆·扩建版", session1.card.proposed.comment)
        assertEquals(70, session1.card.proposed.order)
        assertEquals(3, session1.history.size)
        assertEquals("user", session1.history[1].role)
        assertEquals("assistant", session1.history[2].role)

        val r2 = svc.reviseCard(session1, "把关键词精简为1个", "")
        assertTrue(r2 is DomainResult.Ok)
        val session2 = (r2 as DomainResult.Ok).value
        assertEquals(listOf("酒馆"), session2.card.proposed.keys)
        assertEquals(5, session2.history.size)
        assertEquals(2, requests.size)
        assertTrue(requests[1].messages.first().content.contains("月光酒馆·扩建版"))
        assertTrue(requests[1].messages.first().content.contains("把关键词精简为1个"))

        val emptyFeedback = svc.reviseCard(session2, "  ", "")
        assertTrue(emptyFeedback is DomainResult.Err)
    }

    @Test
    fun reviseCardKeepsOriginalDraftWhenModelOutputIsNotJson() = runBlocking {
        val card = WiRecommendationCard("x", WiRecommendAction.ADD, null, "r", WiEntryDraft(comment = "保留"), null, emptyList())
        val (svc, _) = serviceWith("我觉得这个条目可以再写得详细一些，保持原有结构即可。")
        val res = svc.reviseCard(WiRevisionSession(card), "写详细点", "背景")
        assertTrue(res is DomainResult.Ok)
        val updated = (res as DomainResult.Ok).value
        assertEquals("保留", updated.card.proposed.comment)
        assertEquals(2, updated.history.size)
    }

    @Test
    fun applyRecommendationsIsLosslessOnObjectMap() {
        val svc = serviceWith("{}").first
        val update = WiRecommendationCard(
            id = "u0",
            action = WiRecommendAction.UPDATE,
            targetUid = 0,
            rationale = "更新城门",
            proposed = WiEntryDraft(
                uid = 0,
                comment = "北境城门",
                keys = listOf("北境城门", "城门"),
                secondaryKeys = listOf("卫兵"),
                content = "新的城门正文。",
                constant = true,
                selective = false,
                position = 0,
                order = 77,
                enabled = true,
            ),
            existingSnapshot = null,
            diffs = emptyList(),
        )
        val add = WiRecommendationCard(
            id = "a1",
            action = WiRecommendAction.ADD,
            targetUid = null,
            rationale = "新角色",
            proposed = WiEntryDraft(uid = null, comment = "艾琳", keys = listOf("艾琳"), content = "炼金术士"),
            existingSnapshot = null,
            diffs = emptyList(),
        )
        val ignored = add.copy(id = "ignored", selected = false, proposed = add.proposed.copy(comment = "不应写入"))

        val res = svc.applyRecommendationsToWorldbookJson(rawObjectBook, listOf(update, add, ignored))
        assertTrue(res is DomainResult.Ok)
        val applied = (res as DomainResult.Ok).value
        assertEquals(1, applied.addedCount)
        assertEquals(1, applied.updatedCount)
        assertTrue(6 in applied.appliedUids, "next uid should be max(0,5)+1=6, got ${applied.appliedUids}")

        val root = Json.parseToJsonElement(applied.updatedWorldbookJson).jsonObject
        assertEquals("测试世界书", root["name"]?.jsonPrimitive?.content)
        assertEquals(4, root["scan_depth"]?.jsonPrimitive?.int)
        assertTrue(root["custom_top"]?.jsonObject?.get("keep")?.jsonPrimitive?.boolean == true)
        val entries = root["entries"]!!.jsonObject
        assertEquals(3, entries.size)

        val untouched5 = entries["5"]!!.jsonObject
        assertEquals("月光酒馆", untouched5["comment"]?.jsonPrimitive?.content)
        assertEquals(true, untouched5["disable"]?.jsonPrimitive?.boolean)

        val e0 = entries["0"]!!.jsonObject
        assertEquals("北境城门", e0["comment"]?.jsonPrimitive?.content)
        assertEquals("preserved-root", e0["unknown_entry_field"]?.jsonPrimitive?.content)
        assertEquals(listOf("北境城门", "城门"), (e0["key"] as JsonArray).map { it.jsonPrimitive.content })
        val ext = e0["extensions"]!!.jsonObject
        assertEquals(42, ext["my_plugin_field"]?.jsonPrimitive?.int)
        assertEquals(0, ext["position"]?.jsonPrimitive?.int)
        assertEquals(1, e0["position"]?.jsonPrimitive?.int)
        assertEquals(true, e0["constant"]?.jsonPrimitive?.boolean)
        assertEquals(false, e0["disable"]?.jsonPrimitive?.boolean)
        assertEquals(77, e0["order"]?.jsonPrimitive?.int)

        val newEntry = entries.entries.map { it.value.jsonObject }.first { it["comment"]?.jsonPrimitive?.content == "艾琳" }
        assertEquals(6, newEntry["uid"]?.jsonPrimitive?.int)
        assertEquals(listOf("艾琳"), (newEntry["key"] as JsonArray).map { it.jsonPrimitive.content })
    }

    @Test
    fun applyRecommendationsIsLosslessOnArrayLayoutAndPreservesExtensions() {
        val rawArrayBook = """
            {
              "spec": "lorebook_v3",
              "data": {
                "name": "CCv3 Book",
                "extensions": {"lore_ext": "yes"}
              },
              "custom": [1, 2, 3],
              "entries": [
                {"id": "0", "uid": 2, "keys": ["Alpha"], "entry": "Old body", "enabled": true, "custom_k": {"a": 1}, "extensions": {"content": "ext-content", "my_ext": "keep-me"}},
                {"uid": 10, "key": ["Beta"], "content": "Second", "disable": false}
              ]
            }
        """.trimIndent()
        val svc = serviceWith("{}").first
        val card = WiRecommendationCard(
            id = "u2",
            action = WiRecommendAction.UPDATE,
            targetUid = 2,
            rationale = "",
            proposed = WiEntryDraft(uid = 2, comment = "AlphaTitle", keys = listOf("Alpha2"), content = "New body", enabled = false),
            existingSnapshot = null,
            diffs = emptyList(),
        )
        val add = WiRecommendationCard("add", WiRecommendAction.ADD, null, "", WiEntryDraft(comment = "Gamma", keys = listOf("G")), null, emptyList())
        val res = svc.applyRecommendationsToWorldbookJson(rawArrayBook, listOf(card, add))
        assertTrue(res is DomainResult.Ok)
        val applied = (res as DomainResult.Ok).value
        assertEquals(1, applied.addedCount)
        assertEquals(1, applied.updatedCount)
        assertEquals(listOf(2, 11), applied.appliedUids)

        val root = Json.parseToJsonElement(applied.updatedWorldbookJson).jsonObject
        assertEquals("lorebook_v3", root["spec"]?.jsonPrimitive?.content)
        assertEquals(3, (root["custom"] as JsonArray).size)
        assertEquals("yes", root["data"]!!.jsonObject["extensions"]!!.jsonObject["lore_ext"]?.jsonPrimitive?.content)
        val arr = root["entries"]!!.jsonArray
        assertEquals(3, arr.size)
        val first = arr[0].jsonObject
        assertEquals("New body", first["extensions"]!!.jsonObject["content"]?.jsonPrimitive?.content)
        assertEquals("keep-me", first["extensions"]!!.jsonObject["my_ext"]?.jsonPrimitive?.content)
        assertEquals("Old body", first["entry"]?.jsonPrimitive?.content)
        assertEquals(false, first["enabled"]?.jsonPrimitive?.boolean)
        assertEquals(1, first["custom_k"]!!.jsonObject["a"]!!.jsonPrimitive.int)
        assertEquals("Second", arr[1].jsonObject["content"]?.jsonPrimitive?.content)
        val third = arr[2].jsonObject
        assertEquals(11, third["uid"]?.jsonPrimitive?.int)
        assertEquals("Gamma", third["comment"]?.jsonPrimitive?.content)
    }

    @Test
    fun applyRecommendationsRejectsMalformedJsonAndHandlesMissingContainer() {
        val svc = serviceWith("{}").first
        val card = WiRecommendationCard("a", WiRecommendAction.ADD, null, "", WiEntryDraft(comment = "X"), null, emptyList())
        assertTrue(svc.applyRecommendationsToWorldbookJson("not json at all", listOf(card)) is DomainResult.Err)
        assertTrue(svc.applyRecommendationsToWorldbookJson("[1,2]", listOf(card)) is DomainResult.Err)

        val emptyRoot = """{"name":"空书","other":1}"""
        val res = svc.applyRecommendationsToWorldbookJson(emptyRoot, listOf(card))
        assertTrue(res is DomainResult.Ok)
        val applied = (res as DomainResult.Ok).value
        assertEquals(1, applied.addedCount)
        val root = Json.parseToJsonElement(applied.updatedWorldbookJson).jsonObject
        assertEquals(1, root["other"]?.jsonPrimitive?.int)
        assertEquals(1, root["entries"]!!.jsonObject.size)
    }

    @Test
    fun executorErrorsAndCancellationPropagateCleanly() = runBlocking {
        val errSvc = WorldInfoRecommenderService { DomainResult.Err(DomainError.Validation("upstream", "上游错误")) }
        val r = errSvc.recommend(WiRecommendRequest("wb", "书", rawObjectBook, "正文"))
        assertTrue(r is DomainResult.Err)
        assertEquals("upstream", (r as DomainResult.Err).error.code)

        val cancelSvc = WorldInfoRecommenderService { throw CancellationException("cancelled by user") }
        var caught = false
        try {
            cancelSvc.recommend(WiRecommendRequest("wb", "书", rawObjectBook, "正文"))
        } catch (e: CancellationException) {
            caught = true
        }
        assertTrue(caught, "CancellationException must be rethrown")
    }
}
