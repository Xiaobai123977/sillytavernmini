package com.stmini.app.feature.chat

import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import com.stmini.core.runtime.tavernhelper.TavernAudioSettings
import com.stmini.core.runtime.tavernhelper.TavernAudioState
import com.stmini.core.runtime.tavernhelper.TavernAudioTrack
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiMessageTemplate
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiMessageTemplateEngine
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiMessageTemplateKind
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiReplyProgressPhase
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiReplyProgressSnapshot
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTask
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTaskFloorType
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTaskScope
import com.stmini.core.runtime.xiaobaix.tasks.XiaobaiScheduledTaskTrigger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

class Batch6ReplyProgressAndTasksUiTest {
    private fun run(block: suspend () -> Unit) = runBlocking { withTimeout(20_000) { block() } }

    @Test
    fun `view model manages scoped tasks manual run chat switch trigger and json import export`() = run {
        val dir = Files.createTempDirectory("batch6-tasks-ui").toFile()
        try {
            val container = StminiAppContainer(dir)
            val character = (container.characterFacade.createCharacter("Batch6") as DomainResult.Ok).value
            val first = (container.chatFacade.createSession(character.summary.id, "first") as DomainResult.Ok).value.summary.id
            val second = (container.chatFacade.createSession(character.summary.id, "second") as DomainResult.Ok).value.summary.id
            val third = (container.chatFacade.createSession(character.summary.id, "third") as DomainResult.Ok).value.summary.id
            val vm = ChatViewModel(container)
            try {
                val switched = vm.switchChat(first)
                assertTrue(switched is DomainResult.Ok)

                val switchTask = XiaobaiScheduledTask(
                    id = "switch-ui",
                    name = "切换会话提醒",
                    scope = XiaobaiScheduledTaskScope.GLOBAL,
                    commands = "",
                    intervalTurns = 1,
                    triggerType = XiaobaiScheduledTaskTrigger.ON_CHAT_CHANGED,
                    floorType = XiaobaiScheduledTaskFloorType.ALL,
                )
                assertTrue(vm.saveXiaobaiScheduledTask(switchTask) is DomainResult.Ok)
                assertTrue(vm.state.value.xiaobaiScheduledTasks.any { it.id == "switch-ui" })

                val manualTask = XiaobaiScheduledTask(
                    id = "manual-ui",
                    name = "手动提醒",
                    scope = XiaobaiScheduledTaskScope.GLOBAL,
                    commands = "",
                    intervalTurns = 1,
                    triggerType = XiaobaiScheduledTaskTrigger.MANUAL,
                    maxRuns = 2,
                )
                assertTrue(vm.saveXiaobaiScheduledTask(manualTask) is DomainResult.Ok)
                val ran = vm.runXiaobaiScheduledTaskNow(
                    scope = XiaobaiScheduledTaskScope.GLOBAL,
                    ownerId = "",
                    taskId = "manual-ui",
                    chatId = first,
                    characterId = character.summary.id,
                )
                assertTrue(ran is DomainResult.Ok, ran.toString())
                assertEquals(1, (ran as DomainResult.Ok).value.task.runCount)
                assertTrue(vm.state.value.xiaobaiNotice?.contains("任务已执行") == true)

                assertTrue(vm.switchChat(second) is DomainResult.Ok)
                assertTrue(vm.switchChat(third) is DomainResult.Ok)
                val afterSwitches = (vm.listXiaobaiScheduledTasks(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value
                assertEquals(2, afterSwitches.first { it.id == "switch-ui" }.runCount)

                val characterTask = XiaobaiScheduledTask(
                    id = "char-ui",
                    name = "角色任务",
                    scope = XiaobaiScheduledTaskScope.CHARACTER,
                    ownerId = character.summary.id.value,
                    commands = "",
                    intervalTurns = 1,
                    triggerType = XiaobaiScheduledTaskTrigger.MANUAL,
                )
                assertTrue(vm.saveXiaobaiScheduledTask(characterTask) is DomainResult.Ok)
                val characterTasks = (vm.listXiaobaiScheduledTasks(XiaobaiScheduledTaskScope.CHARACTER, character.summary.id.value) as DomainResult.Ok).value
                assertEquals(listOf("char-ui"), characterTasks.map { it.id })
                assertTrue((vm.listXiaobaiScheduledTasks(XiaobaiScheduledTaskScope.CHARACTER, "other-character") as DomainResult.Ok).value.isEmpty())

                val exported = (vm.exportXiaobaiScheduledTasksJson(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value
                assertTrue(exported.contains("switch-ui"))
                val imported = vm.importXiaobaiScheduledTasksJson(XiaobaiScheduledTaskScope.PRESET, "preset-ui", exported, replace = true)
                assertTrue(imported is DomainResult.Ok)
                assertEquals(2, (imported as DomainResult.Ok).value.size)
                assertTrue(vm.state.value.xiaobaiNotice?.contains("已导入") == true)

                assertTrue(vm.deleteXiaobaiScheduledTask(XiaobaiScheduledTaskScope.CHARACTER, character.summary.id.value, "char-ui") is DomainResult.Ok)
                assertTrue((vm.listXiaobaiScheduledTasks(XiaobaiScheduledTaskScope.CHARACTER, character.summary.id.value) as DomainResult.Ok).value.isEmpty())
            } finally {
                vm.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `view model triggers after user task on send and exposes template preview and audio helpers`() = run {
        val dir = Files.createTempDirectory("batch6-send-ui").toFile()
        try {
            val container = StminiAppContainer(dir)
            val character = (container.characterFacade.createCharacter("Batch6Send") as DomainResult.Ok).value
            val session = (container.chatFacade.createSession(character.summary.id, "send-ui") as DomainResult.Ok).value
            val chatId = session.summary.id
            val vm = ChatViewModel(container)
            try {
                vm.switchChat(chatId)
                assertTrue(
                    vm.saveXiaobaiScheduledTask(
                        XiaobaiScheduledTask(
                            id = "after-user-ui",
                            name = "发送后任务",
                            scope = XiaobaiScheduledTaskScope.GLOBAL,
                            commands = "",
                            intervalTurns = 1,
                            triggerType = XiaobaiScheduledTaskTrigger.AFTER_USER,
                            floorType = XiaobaiScheduledTaskFloorType.USER,
                        ),
                    ) is DomainResult.Ok,
                )
                val sent = vm.send(chatId, "你好", "batch6-request")
                assertTrue(sent is DomainResult.Ok, sent.toString())
                val tasks = (vm.listXiaobaiScheduledTasks(XiaobaiScheduledTaskScope.GLOBAL) as DomainResult.Ok).value
                assertEquals(1, tasks.first { it.id == "after-user-ui" }.runCount)

                // Template detection, persistence, rendering and message preview.
                val detected = vm.detectXiaobaiTemplates("[状态]HP: [[hp]] 心情: {{mood}}[/状态]")
                assertTrue(detected.any { it.kind == XiaobaiMessageTemplateKind.STATUS_BLOCK })
                assertTrue(vm.state.value.xiaobaiDetectedTemplates.isNotEmpty())
                val saved = vm.saveXiaobaiTemplate(
                    XiaobaiMessageTemplate(
                        name = "状态栏",
                        content = "[状态]HP: [[hp]] 心情: {{mood}}[/状态]",
                        kind = XiaobaiMessageTemplateKind.STATUS_BLOCK,
                        defaultFields = mapOf("hp" to "100"),
                    ),
                )
                assertTrue(saved is DomainResult.Ok, saved.toString())
                val savedId = (saved as DomainResult.Ok).value.id
                assertEquals(1, (vm.listXiaobaiTemplates() as DomainResult.Ok).value.size)
                val rendered = vm.renderXiaobaiTemplate("[状态]HP: [[hp]] 心情: {{mood}}[/状态]", mapOf("hp" to "88", "mood" to "开心"))
                assertTrue(rendered.contains("HP: 88") && rendered.contains("心情: 开心"))
                val messagePreview = vm.previewXiaobaiMessage("<div class=\"card\">**状态** {{mood}} 第二行内容比较长一些</div>", 16)
                assertFalse(messagePreview.excerpt.contains("<div"))
                assertTrue(messagePreview.excerpt.contains("状态"))
                assertTrue(messagePreview.excerpt.endsWith("…"))
                assertNotNull(vm.state.value.xiaobaiMessagePreview)
                assertTrue(vm.deleteXiaobaiTemplate(savedId) is DomainResult.Ok)
                assertTrue((vm.listXiaobaiTemplates() as DomainResult.Ok).value.isEmpty())
            } finally {
                vm.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `view model tracks streaming progress resets strictly and emits insert input effect`() = run {
        val dir = Files.createTempDirectory("batch6-progress-ui").toFile()
        try {
            val container = StminiAppContainer(dir)
            val character = (container.characterFacade.createCharacter("Batch6Progress") as DomainResult.Ok).value
            val first = (container.chatFacade.createSession(character.summary.id, "p1") as DomainResult.Ok).value.summary.id
            val second = (container.chatFacade.createSession(character.summary.id, "p2") as DomainResult.Ok).value.summary.id
            val vm = ChatViewModel(container)
            try {
                vm.selectChat(first)
                assertFalse(vm.replyProgress.snapshot.value.active)

                vm.onStream(GenerationStreamState.Streaming("req-1", first, "", ""))
                assertEquals(first, vm.replyProgress.snapshot.value.chatId)
                assertEquals(XiaobaiReplyProgressPhase.PREPARING, vm.replyProgress.snapshot.value.phase)
                assertTrue(vm.replyProgress.snapshot.value.statusText.contains("准备中"))

                vm.onStream(GenerationStreamState.Streaming("req-1", first, "你好", "思考"))
                val streaming = vm.replyProgress.snapshot.value
                assertEquals(XiaobaiReplyProgressPhase.STREAMING, streaming.phase)
                assertEquals(2, streaming.charCount)
                assertEquals(2, streaming.thinkingCharCount)
                assertTrue(streaming.statusText.contains("已生成 2 字"))
                assertEquals(1, streaming.estimatedTokens)

                vm.onStream(GenerationStreamState.Completed("req-1", first, MessageId("done")))
                assertEquals(XiaobaiReplyProgressSnapshot(), vm.replyProgress.snapshot.value)
                assertEquals("", vm.state.value.streamingDraftText)

                vm.onStream(GenerationStreamState.Streaming("req-2", first, "第二轮", ""))
                assertTrue(vm.replyProgress.snapshot.value.active)
                vm.onStream(GenerationStreamState.Streaming("req-2", second, "别的会话", ""))
                assertEquals(first, vm.replyProgress.snapshot.value.chatId)
                vm.onStream(GenerationStreamState.Failed("req-2", first, DomainError.Validation("failed", "failed")))
                assertEquals(XiaobaiReplyProgressSnapshot(), vm.replyProgress.snapshot.value)

                vm.onStream(GenerationStreamState.Streaming("req-3", first, "第三轮", ""))
                assertTrue(vm.replyProgress.snapshot.value.active)
                vm.selectChat(second)
                assertEquals(XiaobaiReplyProgressSnapshot(), vm.replyProgress.snapshot.value)

                vm.onStream(GenerationStreamState.Streaming("req-4", second, "取消前", ""))
                vm.onStream(GenerationStreamState.Cancelled("req-4", second))
                assertEquals(XiaobaiReplyProgressSnapshot(), vm.replyProgress.snapshot.value)

                // InsertInput effect reaches the composer stream.
                coroutineScope {
                    val effect = async(start = CoroutineStart.UNDISPATCHED) { vm.effects.first() }
                    vm.emitXiaobaiInsertText("模板渲染结果")
                    val received = effect.await()
                    assertTrue(received is ChatEffect.InsertInput)
                    assertEquals("模板渲染结果", (received as ChatEffect.InsertInput).text)
                }
            } finally {
                vm.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `audio quick controls and status summaries stay consistent`() = run {
        val dir = Files.createTempDirectory("batch6-audio-ui").toFile()
        try {
            val container = StminiAppContainer(dir)
            val vm = ChatViewModel(container)
            try {
                val speechSummary = describeSpeechPlaybackState(
                    SpeechPlaybackState(MessageId("m1"), loading = false, playing = true, errorMessage = null),
                    SpeechConfig.of(engine = TtsEngineKind.SYSTEM),
                )
                assertTrue(speechSummary.contains("系统 TTS"))
                assertTrue(speechSummary.contains("就绪"))
                assertTrue(speechSummary.contains("正在播放朗读"))
                val loadingSummary = describeSpeechPlaybackState(
                    SpeechPlaybackState(MessageId("m1"), loading = true, playing = false, errorMessage = null),
                    SpeechConfig.of(engine = TtsEngineKind.OPENAI_COMPATIBLE, baseUrl = "https://example.test/v1", hasApiKey = true),
                )
                assertTrue(loadingSummary.contains("兼容语音接口"))
                assertTrue(loadingSummary.contains("正在合成语音"))

                val bgm = TavernAudioState(
                    type = "bgm",
                    playlist = listOf(TavernAudioTrack("Themes", "https://example.test/a.mp3")),
                    src = "https://example.test/a.mp3",
                    title = "Themes",
                    playing = true,
                    progress = 0.0,
                    settings = TavernAudioSettings(enabled = true, mode = "repeat_all", muted = false, volume = 80),
                )
                val bgmSummary = describeBgmState(bgm)
                assertTrue(bgmSummary.contains("播放中"))
                assertTrue(bgmSummary.contains("Themes"))
                assertTrue(bgmSummary.contains("列表 1 首"))
                assertTrue(bgmSummary.contains("音量 80"))

                val initial = vm.xiaobaiAudioQuickState()
                assertFalse(initial.bgmPlaying)
                assertEquals(0, initial.bgmTrackCount)
                assertFalse(vm.controlXiaobaiBgm("play"))
                assertFalse(vm.controlXiaobaiBgm("unknown"))

                container.tavernRuntimeApiService.appendAudioList("bgm", listOf(TavernAudioTrack("Themes", "https://example.test/a.mp3")))
                assertTrue(vm.controlXiaobaiBgm("play"))
                assertTrue(container.tavernRuntimeApiService.getCurrentAudio("bgm").playing)
                assertTrue(vm.controlXiaobaiBgm("pause"))
                assertFalse(container.tavernRuntimeApiService.getCurrentAudio("bgm").playing)
                assertTrue(vm.controlXiaobaiBgm("resume"))
                assertTrue(container.tavernRuntimeApiService.getCurrentAudio("bgm").playing)
                assertTrue(vm.controlXiaobaiBgm("stop"))
                assertTrue(container.tavernRuntimeApiService.getCurrentAudio("bgm").src.isEmpty())
                assertNull(vm.xiaobaiAudioQuickState().bgmTitle.takeIf { it.isNotBlank() })

                val summary = formatTaskScheduleSummary(
                    XiaobaiScheduledTask(
                        name = "loop",
                        intervalTurns = 3,
                        triggerType = XiaobaiScheduledTaskTrigger.AFTER_AI,
                        floorType = XiaobaiScheduledTaskFloorType.USER,
                        skipFirstTurn = true,
                        maxRuns = 9,
                        runCount = 2,
                    ),
                )
                assertTrue(summary.contains("每 3 个用户楼层"))
                assertTrue(summary.contains("跳过首轮"))
                assertTrue(summary.contains("上限 9 次"))
                assertTrue(summary.contains("已运行 2 次"))
                assertEquals("0 秒", formatReplyProgressDuration(900L))
                assertEquals("1 分 5 秒", formatReplyProgressDuration(65_000L))
                assertEquals("1 时 0 分", formatReplyProgressDuration(3_600_000L))
                assertTrue(XiaobaiMessageTemplateEngine.extractPlaceholdersStatic("[[a]] {{b}} <<c>>").containsAll(listOf("a", "b", "c")))
            } finally {
                vm.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
