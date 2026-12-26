package com.stmini.core.runtime.xiaobaix.tasks

import com.stmini.core.model.ChatId
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ExtensionDocumentStore
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.VariableCommitResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Persistence namespaces used by the local 3-scope XiaobaiX scheduled tasks subsystem. */
object XiaobaiScheduledTasksNamespaces {
    const val EXTENSION_ID = "xiaobaix"
    const val GLOBAL = "xiaobaix_scheduled_tasks_global"
    const val RUNTIME = "xiaobaix_scheduled_tasks_runtime"
    const val CHARACTER_PREFIX = "xiaobaix_scheduled_tasks_character_"
    const val PRESET_PREFIX = "xiaobaix_scheduled_tasks_preset_"

    fun of(scope: XiaobaiScheduledTaskScope, ownerId: String): String = when (scope) {
        XiaobaiScheduledTaskScope.GLOBAL -> GLOBAL
        XiaobaiScheduledTaskScope.CHARACTER -> CHARACTER_PREFIX + ownerId.trim()
        XiaobaiScheduledTaskScope.PRESET -> PRESET_PREFIX + ownerId.trim()
    }
}

enum class XiaobaiScheduledTaskScope(val wireName: String, val labelZh: String) {
    GLOBAL("global", "全局"),
    CHARACTER("character", "角色"),
    PRESET("preset", "预设");

    companion object {
        fun parse(raw: String?): XiaobaiScheduledTaskScope? {
            val value = raw?.trim()?.lowercase() ?: return null
            return values().firstOrNull { it.wireName == value || it.name.lowercase() == value }
        }
    }
}

enum class XiaobaiScheduledTaskTrigger(val wireName: String, val labelZh: String) {
    AFTER_AI("after_ai", "回复后"),
    AFTER_USER("after_user", "用户发送后"),
    ON_CHAT_CHANGED("chat_changed", "切换会话时"),
    ON_INIT("character_init", "角色初始化时"),
    MANUAL("manual", "仅手动触发");

    companion object {
        fun parse(raw: String?): XiaobaiScheduledTaskTrigger? {
            val value = raw?.trim()?.lowercase() ?: return null
            return when (value) {
                "after_ai", "after_reply", "reply", "ai", "assistant" -> AFTER_AI
                "after_user", "before_user", "user", "message_sent" -> AFTER_USER
                "chat_changed", "chat_open", "opened", "on_chat_changed" -> ON_CHAT_CHANGED
                "character_init", "initialization", "chat_created", "created", "preset_enter", "plugin_init", "on_init", "init" -> ON_INIT
                "manual", "only_manual" -> MANUAL
                else -> values().firstOrNull { it.name.lowercase() == value }
            }
        }
    }
}

enum class XiaobaiScheduledTaskFloorType(val wireName: String, val labelZh: String) {
    ALL("all", "全部楼层"),
    USER("user", "用户楼层"),
    AI("llm", "AI 楼层");

    companion object {
        fun parse(raw: String?): XiaobaiScheduledTaskFloorType {
            val value = raw?.trim()?.lowercase().orEmpty()
            return when (value) {
                "user", "human" -> USER
                "llm", "ai", "assistant", "model" -> AI
                else -> values().firstOrNull { it.name.lowercase() == value } ?: ALL
            }
        }
    }
}

/**
 * A single local scheduled task. Fields preserve LittleWhiteBox JSON compatibility
 * (interval / commands / triggerTiming / disabled) while also exposing typed engine fields.
 */
data class XiaobaiScheduledTask(
    val id: String = "",
    val name: String = "",
    val scope: XiaobaiScheduledTaskScope = XiaobaiScheduledTaskScope.GLOBAL,
    val ownerId: String = "",
    val enabled: Boolean = true,
    val commands: String = "",
    val intervalTurns: Int = 1,
    val triggerType: XiaobaiScheduledTaskTrigger = XiaobaiScheduledTaskTrigger.AFTER_AI,
    val floorType: XiaobaiScheduledTaskFloorType = XiaobaiScheduledTaskFloorType.ALL,
    val skipFirstTurn: Boolean = false,
    val maxRuns: Int? = null,
    val order: Int = 0,
    val lastTriggeredFloor: Int = -1,
    val runCount: Int = 0,
    val rawExtra: JsonObject = JsonObject(emptyMap()),
) {
    fun normalized(scope: XiaobaiScheduledTaskScope = this.scope, ownerId: String = this.ownerId): XiaobaiScheduledTask = copy(
        name = name.trim().ifEmpty { "未命名任务" }.take(MAX_TASK_NAME_CHARS),
        scope = scope,
        ownerId = if (scope == XiaobaiScheduledTaskScope.GLOBAL) "" else ownerId.trim().take(MAX_OWNER_CHARS),
        commands = commands.take(MAX_TASK_COMMANDS_CHARS),
        intervalTurns = intervalTurns.coerceIn(1, MAX_INTERVAL_TURNS),
        maxRuns = maxRuns?.coerceAtLeast(1),
        order = order.coerceIn(-100_000, 100_000),
        runCount = runCount.coerceAtLeast(0),
        lastTriggeredFloor = lastTriggeredFloor.coerceAtLeast(-1),
    )

    fun toJsonObject(): JsonObject {
        val out = LinkedHashMap<String, JsonElement>(rawExtra)
        out["id"] = JsonPrimitive(id)
        out["name"] = JsonPrimitive(name)
        out["scope"] = JsonPrimitive(scope.wireName)
        if (scope != XiaobaiScheduledTaskScope.GLOBAL && ownerId.isNotBlank()) out["ownerId"] = JsonPrimitive(ownerId)
        out["commands"] = JsonPrimitive(commands)
        out["interval"] = JsonPrimitive(intervalTurns)
        out["intervalTurns"] = JsonPrimitive(intervalTurns)
        out["triggerTiming"] = JsonPrimitive(triggerType.wireName)
        out["triggerType"] = JsonPrimitive(triggerType.name)
        out["floorType"] = JsonPrimitive(floorType.wireName)
        out["disabled"] = JsonPrimitive(!enabled)
        out["enabled"] = JsonPrimitive(enabled)
        out["skipFirstTurn"] = JsonPrimitive(skipFirstTurn)
        out["maxRuns"] = maxRuns?.let { JsonPrimitive(it) } ?: JsonNull
        out["order"] = JsonPrimitive(order)
        out["lastTriggeredFloor"] = JsonPrimitive(lastTriggeredFloor)
        out["runCount"] = JsonPrimitive(runCount)
        return JsonObject(out)
    }

    companion object {
        const val MAX_TASK_NAME_CHARS = 120
        const val MAX_TASK_COMMANDS_CHARS = 200_000
        const val MAX_INTERVAL_TURNS = 10_000
        const val MAX_OWNER_CHARS = 160

        private val KNOWN_KEYS = setOf(
            "id", "name", "title", "scope", "ownerId", "enabled", "disabled",
            "commands", "command", "interval", "intervalTurns", "triggerTiming", "triggerType", "timing",
            "floorType", "skipFirstTurn", "skipFirst", "maxRuns", "order",
            "lastTriggeredFloor", "runCount",
        )

        fun parse(
            element: JsonElement,
            scope: XiaobaiScheduledTaskScope,
            ownerId: String,
            fallbackId: String,
        ): XiaobaiScheduledTask? {
            val obj = element as? JsonObject ?: return null
            val rawTiming = obj.stringValue("triggerTiming") ?: obj.stringValue("triggerType") ?: obj.stringValue("timing")
            val parsedTrigger = XiaobaiScheduledTaskTrigger.parse(rawTiming)
            val rawInterval = obj.intValue("interval") ?: obj.intValue("intervalTurns") ?: 1
            val effectiveTrigger = if (rawInterval <= 0 && (parsedTrigger == null || parsedTrigger == XiaobaiScheduledTaskTrigger.AFTER_AI || parsedTrigger == XiaobaiScheduledTaskTrigger.AFTER_USER)) {
                XiaobaiScheduledTaskTrigger.MANUAL
            } else {
                parsedTrigger ?: XiaobaiScheduledTaskTrigger.AFTER_AI
            }
            val disabled = obj.booleanValue("disabled")
            val enabled = disabled?.let { !it } ?: obj.booleanValue("enabled") ?: true
            val extra = LinkedHashMap<String, JsonElement>()
            obj.forEach { (key, value) -> if (key !in KNOWN_KEYS) extra[key] = value }
            return XiaobaiScheduledTask(
                id = obj.stringValue("id")?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackId,
                name = obj.stringValue("name") ?: obj.stringValue("title") ?: "未命名任务",
                scope = scope,
                ownerId = ownerId,
                enabled = enabled,
                commands = obj.stringValue("commands") ?: obj.stringValue("command") ?: "",
                intervalTurns = rawInterval,
                triggerType = effectiveTrigger,
                floorType = XiaobaiScheduledTaskFloorType.parse(obj.stringValue("floorType")),
                skipFirstTurn = obj.booleanValue("skipFirstTurn") ?: obj.booleanValue("skipFirst") ?: false,
                maxRuns = obj.intValue("maxRuns")?.takeIf { it > 0 },
                order = obj.intValue("order") ?: 0,
                lastTriggeredFloor = obj.intValue("lastTriggeredFloor") ?: -1,
                runCount = obj.intValue("runCount") ?: 0,
                rawExtra = JsonObject(extra),
            ).normalized(scope, ownerId)
        }
    }
}

data class XiaobaiTaskTriggerContext(
    val chatId: ChatId,
    val trigger: XiaobaiScheduledTaskTrigger,
    val floor: Int = -1,
    val totalFloors: Int? = null,
    val userFloors: Int? = null,
    val aiFloors: Int? = null,
    val characterId: String? = null,
    val presetId: String? = null,
    val messageId: String? = null,
)

data class XiaobaiTaskExecution(
    val task: XiaobaiScheduledTask,
    val floorIndex: Int,
    val output: String? = null,
    val error: String? = null,
)

data class XiaobaiTaskTriggerReport(
    val context: XiaobaiTaskTriggerContext,
    val matchedTasks: List<XiaobaiScheduledTask> = emptyList(),
    val executions: List<XiaobaiTaskExecution> = emptyList(),
    val truncatedCount: Int = 0,
    val duplicateSkipped: Boolean = false,
    val reentrantSkipped: Boolean = false,
)

typealias XiaobaiTaskCommandRunner = suspend (XiaobaiScheduledTask, String) -> DomainResult<String?>

/**
 * Local global/character/preset scheduled tasks engine backed by ExtensionDocumentStore.
 * - Deterministic merge order: GLOBAL -> PRESET -> CHARACTER, then task order.
 * - Re-entrancy guard via non-reentrant Mutex.tryLock (a task command can never recursively trigger tasks).
 * - Bounded execution (maxTasksPerTrigger) and bounded per-chat runtime history.
 * - No cloud download, no network access, pure JVM.
 */
class XiaobaiScheduledTasksService(
    private val documents: ExtensionDocumentStore,
    private val extensionId: String = XiaobaiScheduledTasksNamespaces.EXTENSION_ID,
    private val scopeEpoch: Long = 0L,
    private val maxTasksPerTrigger: Int = DEFAULT_MAX_TASKS_PER_TRIGGER,
    private val maxTasksPerScope: Int = DEFAULT_MAX_TASKS_PER_SCOPE,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { "task-" + UUID.randomUUID().toString().replace("-", "").take(12) },
) {
    init {
        require(maxTasksPerTrigger > 0) { "maxTasksPerTrigger must be positive" }
        require(maxTasksPerScope > 0) { "maxTasksPerScope must be positive" }
    }

    private val triggerLock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    private data class TaskRuntimeMark(
        var lastEventKey: String = "",
        var lastFloor: Int = -1,
        var lastTrigger: String = "",
        var runs: Int = 0,
    )

    private data class ChatRuntimeState(
        var totalTurns: Int = 0,
        var userTurns: Int = 0,
        var aiTurns: Int = 0,
        var lastEventFloor: Int = Int.MIN_VALUE,
        var lastTrigger: String = "",
        val processedKeys: MutableList<String> = mutableListOf(),
        val taskStates: MutableMap<String, TaskRuntimeMark> = linkedMapOf(),
        var updatedAt: Long = 0L,
    )

    // ---- CRUD ----

    suspend fun listTasks(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String = "",
    ): DomainResult<List<XiaobaiScheduledTask>> {
        validateScopeOwner(scope, ownerId)?.let { return it }
        val namespace = XiaobaiScheduledTasksNamespaces.of(scope, ownerId)
        return when (val root = readRoot(namespace)) {
            is DomainResult.Err -> root
            is DomainResult.Ok -> DomainResult.Ok(parseTasks(root.value.first, scope, ownerId))
        }
    }

    suspend fun saveTask(task: XiaobaiScheduledTask): DomainResult<XiaobaiScheduledTask> {
        validateScopeOwner(task.scope, task.ownerId)?.let { return it }
        var saved: XiaobaiScheduledTask? = null
        val result = updateTasks(task.scope, task.ownerId) { existing ->
            val id = task.id.trim().ifEmpty { idGenerator() }
            val normalized = task.copy(id = id).normalized(task.scope, task.ownerId)
            val index = existing.indexOfFirst { it.id == id }
            val next = existing.toMutableList()
            if (index >= 0) {
                next[index] = normalized
            } else {
                if (existing.size >= maxTasksPerScope) {
                    return@updateTasks DomainResult.Err(DomainError.Validation("too_many_scheduled_tasks", "每个作用域最多保存 $maxTasksPerScope 个循环任务"))
                }
                next += normalized
            }
            saved = normalized
            DomainResult.Ok(next.toList())
        }
        return when (result) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> saved?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.Validation("scheduled_task_save_failed", "循环任务保存失败"))
        }
    }

    suspend fun deleteTask(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        taskId: String,
    ): DomainResult<Unit> {
        var removed = false
        val result = updateTasks(scope, ownerId) { existing ->
            val next = existing.filterNot { it.id == taskId }
            removed = next.size != existing.size
            DomainResult.Ok(next)
        }
        return when (result) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> if (removed) DomainResult.Ok(Unit) else DomainResult.Err(DomainError.NotFound("scheduled_task", taskId, "未找到循环任务 $taskId"))
        }
    }

    suspend fun setTaskEnabled(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        taskId: String,
        enabled: Boolean,
    ): DomainResult<XiaobaiScheduledTask> {
        var updated: XiaobaiScheduledTask? = null
        val result = updateTasks(scope, ownerId) { existing ->
            val index = existing.indexOfFirst { it.id == taskId }
            if (index < 0) return@updateTasks DomainResult.Err(DomainError.NotFound("scheduled_task", taskId, "未找到循环任务 $taskId"))
            val next = existing.toMutableList()
            val changed = existing[index].copy(enabled = enabled).normalized(scope, ownerId)
            next[index] = changed
            updated = changed
            DomainResult.Ok(next.toList())
        }
        return when (result) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> updated?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("scheduled_task", taskId, "未找到循环任务 $taskId"))
        }
    }

    suspend fun replaceTasks(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        tasks: List<XiaobaiScheduledTask>,
    ): DomainResult<List<XiaobaiScheduledTask>> {
        validateScopeOwner(scope, ownerId)?.let { return it }
        if (tasks.size > maxTasksPerScope) {
            return DomainResult.Err(DomainError.Validation("too_many_scheduled_tasks", "每个作用域最多保存 $maxTasksPerScope 个循环任务"))
        }
        val normalized = normalizeUnique(tasks, scope, ownerId)
        return updateTasks(scope, ownerId) { DomainResult.Ok(normalized) }
    }

    // ---- Trigger evaluation ----

    suspend fun trigger(
        context: XiaobaiTaskTriggerContext,
        runner: XiaobaiTaskCommandRunner = { _, _ -> DomainResult.Ok(null) },
    ): DomainResult<XiaobaiTaskTriggerReport> {
        if (context.chatId.value.isBlank()) {
            return DomainResult.Err(DomainError.Validation("blank_chat_id", "聊天 ID 不能为空"))
        }
        if (!triggerLock.tryLock()) {
            return DomainResult.Ok(
                XiaobaiTaskTriggerReport(
                    context = context,
                    reentrantSkipped = true,
                ),
            )
        }
        try {
            return executeTriggerLocked(context, runner)
        } finally {
            triggerLock.unlock()
        }
    }

    /** Hook-friendly entrypoint mapping ChatFacade event names to typed triggers. */
    suspend fun handleEvent(
        chatId: ChatId,
        event: String,
        floor: Int,
        characterId: String? = null,
        presetId: String? = null,
        messageId: String? = null,
        runner: XiaobaiTaskCommandRunner = { _, _ -> DomainResult.Ok(null) },
    ): DomainResult<XiaobaiTaskTriggerReport> {
        val trigger = when (event.trim().lowercase()) {
            "after_ai", "after_reply", "ai", "assistant" -> XiaobaiScheduledTaskTrigger.AFTER_AI
            "after_user", "before_user", "user", "message_sent" -> XiaobaiScheduledTaskTrigger.AFTER_USER
            "chat_changed", "chat_open", "opened" -> XiaobaiScheduledTaskTrigger.ON_CHAT_CHANGED
            "character_init", "chat_created", "created", "init" -> XiaobaiScheduledTaskTrigger.ON_INIT
            "manual" -> XiaobaiScheduledTaskTrigger.MANUAL
            else -> return DomainResult.Err(DomainError.Validation("unknown_scheduled_task_event", "未知的循环任务事件: $event"))
        }
        return trigger(
            XiaobaiTaskTriggerContext(
                chatId = chatId,
                trigger = trigger,
                floor = floor,
                characterId = characterId,
                presetId = presetId,
                messageId = messageId,
            ),
            runner,
        )
    }

    private suspend fun executeTriggerLocked(
        context: XiaobaiTaskTriggerContext,
        runner: XiaobaiTaskCommandRunner,
    ): DomainResult<XiaobaiTaskTriggerReport> {
        val orderedScopes = buildList {
            add(XiaobaiScheduledTaskScope.GLOBAL to "")
            context.presetId?.trim()?.takeIf { it.isNotEmpty() }?.let { add(XiaobaiScheduledTaskScope.PRESET to it) }
            context.characterId?.trim()?.takeIf { it.isNotEmpty() }?.let { add(XiaobaiScheduledTaskScope.CHARACTER to it) }
        }
        val allTasks = mutableListOf<XiaobaiScheduledTask>()
        for ((scope, ownerId) in orderedScopes) {
            when (val loaded = listTasks(scope, ownerId)) {
                is DomainResult.Err -> return loaded
                is DomainResult.Ok -> {
                    val ordered = loaded.value.withIndex()
                        .sortedWith(compareBy({ it.value.order }, { it.index }))
                        .map { it.value }
                    allTasks += ordered
                }
            }
        }

        val runtimeNamespace = XiaobaiScheduledTasksNamespaces.RUNTIME
        val runtimeRoot = when (val root = readRoot(runtimeNamespace)) {
            is DomainResult.Err -> return root
            is DomainResult.Ok -> root.value.first
        }
        val chats = runtimeRoot["chats"] as? JsonObject ?: JsonObject(emptyMap())
        val chatKey = context.chatId.value
        val state = parseChatRuntimeState(chats[chatKey] as? JsonObject, clock())
        val previousEventFloor = state.lastEventFloor
        val previousTrigger = state.lastTrigger

        val hasExplicitCounts = context.totalFloors != null
        val sameEvent = context.floor >= 0 && context.floor == previousEventFloor && context.trigger.wireName == previousTrigger
        if (hasExplicitCounts) {
            state.totalTurns = context.totalFloors!!.coerceAtLeast(0)
            if (context.userFloors != null) state.userTurns = context.userFloors.coerceAtLeast(0) else if (sameEvent) state.userTurns = state.userTurns else Unit
            if (context.aiFloors != null) state.aiTurns = context.aiFloors.coerceAtLeast(0) else if (sameEvent) state.aiTurns = state.aiTurns else Unit
        } else {
            when (context.trigger) {
                XiaobaiScheduledTaskTrigger.AFTER_USER -> if (!sameEvent) {
                    state.totalTurns += 1
                    state.userTurns += 1
                }
                XiaobaiScheduledTaskTrigger.AFTER_AI -> if (!sameEvent) {
                    state.totalTurns += 1
                    state.aiTurns += 1
                }
                else -> Unit
            }
            context.userFloors?.let { state.userTurns = maxOf(state.userTurns, it.coerceAtLeast(0)) }
            context.aiFloors?.let { state.aiTurns = maxOf(state.aiTurns, it.coerceAtLeast(0)) }
        }
        if (context.floor >= 0) {
            state.lastEventFloor = context.floor
            state.lastTrigger = context.trigger.wireName
        } else if (context.trigger == XiaobaiScheduledTaskTrigger.AFTER_USER || context.trigger == XiaobaiScheduledTaskTrigger.AFTER_AI) {
            state.lastEventFloor = maxOf(0, state.totalTurns - 1)
            state.lastTrigger = context.trigger.wireName
        }

        val floorForEvent = if (context.floor >= 0) context.floor else state.totalTurns
        val eventKey = "${context.trigger.wireName}:$floorForEvent"
        val trackedTurnTrigger = context.trigger == XiaobaiScheduledTaskTrigger.AFTER_AI || context.trigger == XiaobaiScheduledTaskTrigger.AFTER_USER
        if (trackedTurnTrigger && eventKey in state.processedKeys) {
            return DomainResult.Ok(XiaobaiTaskTriggerReport(context = context, duplicateSkipped = true))
        }

        val matched = mutableListOf<Pair<XiaobaiScheduledTask, Int>>()
        for (task in allTasks) {
            if (!task.enabled) continue
            if (task.maxRuns != null && task.runCount >= task.maxRuns) continue
            val triggerMatches = when (task.triggerType) {
                XiaobaiScheduledTaskTrigger.MANUAL -> false
                XiaobaiScheduledTaskTrigger.ON_CHAT_CHANGED -> context.trigger == XiaobaiScheduledTaskTrigger.ON_CHAT_CHANGED
                XiaobaiScheduledTaskTrigger.ON_INIT -> context.trigger == XiaobaiScheduledTaskTrigger.ON_INIT
                XiaobaiScheduledTaskTrigger.AFTER_AI -> context.trigger == XiaobaiScheduledTaskTrigger.AFTER_AI
                XiaobaiScheduledTaskTrigger.AFTER_USER -> context.trigger == XiaobaiScheduledTaskTrigger.AFTER_USER
            }
            if (!triggerMatches) continue
            val selectedFloor = floorCountFor(task.floorType, state)
            val taskKey = taskRuntimeKey(task)
            val mark = state.taskStates[taskKey]
            if (mark?.lastEventKey == eventKey) continue
            if (task.triggerType == XiaobaiScheduledTaskTrigger.AFTER_AI || task.triggerType == XiaobaiScheduledTaskTrigger.AFTER_USER) {
                val interval = task.intervalTurns.coerceAtLeast(1)
                if (selectedFloor <= 0) continue
                if (task.skipFirstTurn && selectedFloor <= 1) continue
                if (selectedFloor % interval != 0) continue
            }
            matched += task to selectedFloor
        }

        val limited = matched.take(maxTasksPerTrigger)
        val truncatedCount = (matched.size - limited.size).coerceAtLeast(0)
        val executions = mutableListOf<XiaobaiTaskExecution>()

        if (matched.isNotEmpty() || trackedTurnTrigger) {
            if (trackedTurnTrigger && eventKey !in state.processedKeys) {
                state.processedKeys += eventKey
                while (state.processedKeys.size > MAX_PROCESSED_EVENTS_PER_CHAT) {
                    state.processedKeys.removeAt(0)
                }
            }
        }

        for ((task, selectedFloor) in limited) {
            val taskKey = taskRuntimeKey(task)
            val mark = state.taskStates.getOrPut(taskKey) { TaskRuntimeMark() }
            mark.lastEventKey = eventKey
            mark.lastFloor = selectedFloor
            mark.lastTrigger = context.trigger.wireName
            mark.runs += 1
            while (state.taskStates.size > MAX_TASK_MARKS_PER_CHAT) {
                val firstKey = state.taskStates.keys.firstOrNull() ?: break
                if (firstKey == taskKey) break
                state.taskStates.remove(firstKey)
            }
            var output: String? = null
            var error: String? = null
            try {
                when (val result = runner(task, task.commands)) {
                    is DomainResult.Ok -> output = result.value
                    is DomainResult.Err -> error = result.error.message
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                error = failure.message ?: failure::class.simpleName ?: "循环任务执行失败"
            }
            executions += XiaobaiTaskExecution(task, selectedFloor, output, error)
            updateTaskRunCount(task.scope, task.ownerId, task.id, selectedFloor)
        }

        saveChatRuntimeState(chatKey, state)
        return DomainResult.Ok(
            XiaobaiTaskTriggerReport(
                context = context,
                matchedTasks = limited.map { it.first },
                executions = executions,
                truncatedCount = truncatedCount,
            ),
        )
    }

    suspend fun runTaskNow(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        taskId: String,
        chatId: ChatId,
        floor: Int = -1,
        characterId: String? = null,
        presetId: String? = null,
        messageId: String? = null,
        runner: XiaobaiTaskCommandRunner = { _, _ -> DomainResult.Ok(null) },
    ): DomainResult<XiaobaiTaskExecution> {
        if (chatId.value.isBlank()) return DomainResult.Err(DomainError.Validation("blank_chat_id", "聊天 ID 不能为空"))
        if (!triggerLock.tryLock()) {
            return DomainResult.Err(DomainError.Conflict.of("scheduled_task", taskId, setOf("running"), "循环任务正在执行中"))
        }
        try {
            val tasks = when (val result = listTasks(scope, ownerId)) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
            val task = tasks.firstOrNull { it.id == taskId }
                ?: return DomainResult.Err(DomainError.NotFound("scheduled_task", taskId, "未找到循环任务 $taskId"))
            if (task.maxRuns != null && task.runCount >= task.maxRuns) {
                return DomainResult.Err(DomainError.Validation("task_max_runs_reached", "任务已达到最大执行次数"))
            }
            val effectiveFloor = if (floor >= 0) floor else task.lastTriggeredFloor.coerceAtLeast(0)
            var output: String? = null
            var error: String? = null
            try {
                when (val result = runner(task, task.commands)) {
                    is DomainResult.Ok -> output = result.value
                    is DomainResult.Err -> error = result.error.message
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                error = failure.message ?: failure::class.simpleName ?: "循环任务执行失败"
            }
            val updatedTask = updateTaskRunCount(scope, ownerId, taskId, effectiveFloor)
            val executionTask = updatedTask ?: task
            return DomainResult.Ok(XiaobaiTaskExecution(executionTask, effectiveFloor, output, error))
        } finally {
            triggerLock.unlock()
        }
    }

    // ---- JSON export / import (LittleWhiteBox compatible field names) ----

    suspend fun exportScopeJson(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String = "",
    ): DomainResult<String> {
        return when (val tasksResult = listTasks(scope, ownerId)) {
            is DomainResult.Err -> tasksResult
            is DomainResult.Ok -> {
                val payload = buildJsonObject {
                    put("format", "xiaobaix-scheduled-tasks")
                    put("version", 1)
                    put("scope", scope.wireName)
                    if (scope != XiaobaiScheduledTaskScope.GLOBAL) put("ownerId", ownerId.trim())
                    put("exportedAtEpochMs", clock())
                    put("tasks", JsonArray(tasksResult.value.map { it.toJsonObject() }))
                }
                DomainResult.Ok(prettyJson.encodeToString(JsonElement.serializer(), payload))
            }
        }
    }

    suspend fun importScopeJson(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        jsonText: String,
        replace: Boolean = false,
    ): DomainResult<List<XiaobaiScheduledTask>> {
        validateScopeOwner(scope, ownerId)?.let { return it }
        if (jsonText.isBlank()) return DomainResult.Err(DomainError.Validation("empty_task_json", "任务 JSON 不能为空"))
        val parsedRoot = runCatching { json.parseToJsonElement(jsonText.trim()) }.getOrElse { failure ->
            return DomainResult.Err(DomainError.Validation("invalid_task_json", "任务 JSON 格式无效：${failure.message ?: "parse error"}"))
        }
        val items: List<JsonElement> = when (parsedRoot) {
            is JsonArray -> parsedRoot
            is JsonObject -> {
                val array = parsedRoot["tasks"] as? JsonArray
                    ?: parsedRoot["globalTasks"] as? JsonArray
                    ?: parsedRoot["characterTasks"] as? JsonArray
                    ?: parsedRoot["presetTasks"] as? JsonArray
                array?.toList() ?: listOf(parsedRoot)
            }
            else -> return DomainResult.Err(DomainError.Validation("invalid_task_json", "任务 JSON 必须是对象或数组"))
        }
        if (items.size > maxTasksPerScope) {
            return DomainResult.Err(DomainError.Validation("too_many_scheduled_tasks", "单次最多导入 $maxTasksPerScope 个循环任务"))
        }
        val decoded = items.mapIndexedNotNull { index, element ->
            XiaobaiScheduledTask.parse(element, scope, ownerId, "${idGenerator()}-$index")
        }
        if (decoded.isEmpty()) return DomainResult.Err(DomainError.Validation("empty_task_import", "没有可导入的循环任务"))
        val imported = normalizeUnique(decoded, scope, ownerId)
        return updateTasks(scope, ownerId) { existing ->
            if (replace) {
                DomainResult.Ok(imported)
            } else {
                val merged = LinkedHashMap<String, XiaobaiScheduledTask>()
                existing.forEach { merged[it.id] = it }
                imported.forEach { merged[it.id] = it }
                if (merged.size > maxTasksPerScope) {
                    DomainResult.Err(DomainError.Validation("too_many_scheduled_tasks", "合并后超过 $maxTasksPerScope 个循环任务上限"))
                } else {
                    DomainResult.Ok(merged.values.toList())
                }
            }
        }
    }

    suspend fun exportJson(scope: XiaobaiScheduledTaskScope, ownerId: String = ""): DomainResult<String> =
        exportScopeJson(scope, ownerId)

    suspend fun importJson(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        jsonText: String,
        replace: Boolean = false,
    ): DomainResult<List<XiaobaiScheduledTask>> = importScopeJson(scope, ownerId, jsonText, replace)

    // ---- Persistence helpers ----

    private fun validateScopeOwner(scope: XiaobaiScheduledTaskScope, ownerId: String): DomainResult.Err? {
        if (scope != XiaobaiScheduledTaskScope.GLOBAL && ownerId.trim().isEmpty()) {
            return DomainResult.Err(DomainError.Validation("missing_task_scope_owner", "${scope.labelZh}作用域任务必须绑定有效的角色或预设 ID"))
        }
        return null
    }

    private fun normalizeUnique(
        tasks: List<XiaobaiScheduledTask>,
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
    ): List<XiaobaiScheduledTask> {
        val used = mutableSetOf<String>()
        return tasks.mapIndexed { index, raw ->
            var id = raw.id.trim().ifEmpty { idGenerator() }
            var guard = 0
            while (id in used && guard++ < 8) id = idGenerator()
            if (id in used) {
                var suffix = index
                var candidate = id + "-" + suffix
                while (candidate in used) {
                    suffix += 1
                    candidate = id + "-" + suffix
                }
                id = candidate
            }
            used += id
            raw.copy(id = id).normalized(scope, ownerId)
        }
    }

    private suspend fun readRoot(namespace: String): DomainResult<Pair<JsonObject, Long>> {
        return when (val result = documents.readSnapshot(extensionId, namespace, scopeEpoch)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> {
                val root = result.value.document?.root as? JsonObject ?: JsonObject(emptyMap())
                DomainResult.Ok(root to result.value.revision)
            }
        }
    }

    private suspend fun mutateRoot(
        namespace: String,
        transform: (JsonObject) -> DomainResult<JsonObject>,
    ): DomainResult<JsonObject> {
        var attempts = 0
        while (attempts < MAX_WRITE_ATTEMPTS) {
            when (val read = readRoot(namespace)) {
                is DomainResult.Err -> return read
                is DomainResult.Ok -> {
                    val (root, revision) = read.value
                    when (val next = transform(root)) {
                        is DomainResult.Err -> return next
                        is DomainResult.Ok -> {
                            val written = documents.write(
                                extensionId = extensionId,
                                namespace = namespace,
                                scopeEpoch = scopeEpoch,
                                baseRevision = revision,
                                document = RawJsonDocument.fromJsonObject(next.value),
                            )
                            when (written) {
                                is DomainResult.Err -> return written
                                is DomainResult.Ok -> when (val commit = written.value) {
                                    is VariableCommitResult.Committed -> return DomainResult.Ok(next.value)
                                    is VariableCommitResult.Conflict -> { attempts += 1 }
                                    is VariableCommitResult.ExpiredEpoch -> return DomainResult.Err(
                                        DomainError.Conflict.of("scheduled_tasks", namespace, setOf("scopeEpoch"), "作用域代次已过期"),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        return DomainResult.Err(DomainError.Conflict.of("scheduled_tasks", namespace, setOf("revision"), "循环任务并发更新冲突"))
    }

    private suspend fun updateTasks(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        transform: (List<XiaobaiScheduledTask>) -> DomainResult<List<XiaobaiScheduledTask>>,
    ): DomainResult<List<XiaobaiScheduledTask>> {
        validateScopeOwner(scope, ownerId)?.let { return it }
        val namespace = XiaobaiScheduledTasksNamespaces.of(scope, ownerId)
        var saved: List<XiaobaiScheduledTask> = emptyList()
        val result = mutateRoot(namespace) { root ->
            val current = parseTasks(root, scope, ownerId)
            when (val next = transform(current)) {
                is DomainResult.Err -> next
                is DomainResult.Ok -> {
                    saved = next.value
                    DomainResult.Ok(buildTaskDocument(scope, ownerId, saved))
                }
            }
        }
        return when (result) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> DomainResult.Ok(saved)
        }
    }

    private fun buildTaskDocument(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        tasks: List<XiaobaiScheduledTask>,
    ): JsonObject = buildJsonObject {
        put("version", 1)
        put("scope", scope.wireName)
        if (scope != XiaobaiScheduledTaskScope.GLOBAL) put("ownerId", ownerId.trim())
        put("tasks", JsonArray(tasks.map { it.toJsonObject() }))
    }

    private fun parseTasks(
        root: JsonObject,
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
    ): List<XiaobaiScheduledTask> {
        val array = root["tasks"] as? JsonArray ?: return emptyList()
        val used = mutableSetOf<String>()
        return array.mapIndexedNotNull { index, element ->
            val parsed = XiaobaiScheduledTask.parse(element, scope, ownerId, "task-${index + 1}")
            if (parsed == null) return@mapIndexedNotNull null
            val unique = if (useUniqueId(parsed.id, used)) parsed else parsed.copy(id = "${parsed.id}-${index + 1}")
            used += unique.id
            unique.normalized(scope, ownerId)
        }.take(maxTasksPerScope)
    }

    private fun useUniqueId(id: String, used: MutableSet<String>): Boolean {
        if (id.isBlank() || id in used) return false
        return true
    }

    private suspend fun updateTaskRunCount(
        scope: XiaobaiScheduledTaskScope,
        ownerId: String,
        taskId: String,
        floor: Int,
    ): XiaobaiScheduledTask? {
        var updated: XiaobaiScheduledTask? = null
        updateTasks(scope, ownerId) { existing ->
            val index = existing.indexOfFirst { it.id == taskId }
            if (index < 0) return@updateTasks DomainResult.Ok(existing)
            val next = existing.toMutableList()
            val changed = existing[index].copy(
                runCount = existing[index].runCount + 1,
                lastTriggeredFloor = floor.coerceAtLeast(-1),
            ).normalized(scope, ownerId)
            next[index] = changed
            updated = changed
            DomainResult.Ok(next.toList())
        }
        return updated
    }

    private fun taskRuntimeKey(task: XiaobaiScheduledTask): String =
        "${task.scope.wireName}:${task.ownerId}:${task.id}"

    private fun floorCountFor(floorType: XiaobaiScheduledTaskFloorType, state: ChatRuntimeState): Int = when (floorType) {
        XiaobaiScheduledTaskFloorType.ALL -> state.totalTurns
        XiaobaiScheduledTaskFloorType.USER -> state.userTurns
        XiaobaiScheduledTaskFloorType.AI -> state.aiTurns
    }

    private suspend fun saveChatRuntimeState(chatId: String, state: ChatRuntimeState) {
        state.updatedAt = clock()
        mutateRoot(XiaobaiScheduledTasksNamespaces.RUNTIME) { root ->
            val chats = LinkedHashMap<String, JsonElement>()
            (root["chats"] as? JsonObject)?.forEach { (key, value) -> if (key != chatId) chats[key] = value }
            chats[chatId] = serializeChatRuntimeState(state)
            val bounded = boundChats(chats, MAX_CHATS_TRACKED)
            DomainResult.Ok(
                buildJsonObject {
                    put("version", 1)
                    put("chats", JsonObject(bounded))
                },
            )
        }
    }

    private fun boundChats(chats: LinkedHashMap<String, JsonElement>, limit: Int): LinkedHashMap<String, JsonElement> {
        if (chats.size <= limit) return chats
        val sorted = chats.entries.sortedByDescending { entry ->
            ((entry.value as? JsonObject)?.get("updatedAtEpochMs") as? JsonPrimitive)?.let { primitive ->
                primitive.contentOrNull?.toLongOrNull() ?: 0L
            } ?: 0L
        }.take(limit)
        val result = LinkedHashMap<String, JsonElement>()
        sorted.forEach { result[it.key] = it.value }
        return result
    }

    private fun serializeChatRuntimeState(state: ChatRuntimeState): JsonObject = buildJsonObject {
        put("totalTurns", state.totalTurns)
        put("userTurns", state.userTurns)
        put("aiTurns", state.aiTurns)
        put("lastEventFloor", if (state.lastEventFloor == Int.MIN_VALUE) -2 else state.lastEventFloor)
        put("lastTrigger", state.lastTrigger)
        put("updatedAtEpochMs", state.updatedAt)
        put("processedKeys", JsonArray(state.processedKeys.map { JsonPrimitive(it) }))
        put(
            "taskStates",
            JsonObject(
                state.taskStates.mapValues { (_, mark) ->
                    buildJsonObject {
                        put("lastEventKey", mark.lastEventKey)
                        put("lastFloor", mark.lastFloor)
                        put("lastTrigger", mark.lastTrigger)
                        put("runs", mark.runs)
                    }
                },
            ),
        )
    }

    private fun parseChatRuntimeState(obj: JsonObject?, nowMs: Long): ChatRuntimeState {
        if (obj == null) return ChatRuntimeState(updatedAt = nowMs)
        val keys = (obj["processedKeys"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val taskStates = LinkedHashMap<String, TaskRuntimeMark>()
        (obj["taskStates"] as? JsonObject)?.forEach { (key, value) ->
            val markObj = value as? JsonObject ?: return@forEach
            taskStates[key] = TaskRuntimeMark(
                lastEventKey = markObj.stringValue("lastEventKey") ?: "",
                lastFloor = markObj.intValue("lastFloor") ?: -1,
                lastTrigger = markObj.stringValue("lastTrigger") ?: "",
                runs = markObj.intValue("runs") ?: 0,
            )
        }
        return ChatRuntimeState(
            totalTurns = obj.intValue("totalTurns") ?: 0,
            userTurns = obj.intValue("userTurns") ?: 0,
            aiTurns = obj.intValue("aiTurns") ?: 0,
            lastEventFloor = (obj.intValue("lastEventFloor") ?: -2).let { if (it == -2) Int.MIN_VALUE else it },
            lastTrigger = obj.stringValue("lastTrigger") ?: "",
            processedKeys = keys.takeLast(MAX_PROCESSED_EVENTS_PER_CHAT).toMutableList(),
            taskStates = taskStates,
            updatedAt = (obj["updatedAtEpochMs"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: nowMs,
        )
    }

    companion object {
        const val DEFAULT_MAX_TASKS_PER_TRIGGER = 32
        const val DEFAULT_MAX_TASKS_PER_SCOPE = 256
        private const val MAX_WRITE_ATTEMPTS = 4
        private const val MAX_PROCESSED_EVENTS_PER_CHAT = 128
        private const val MAX_TASK_MARKS_PER_CHAT = 512
        private const val MAX_CHATS_TRACKED = 64
        private val prettyJson = Json { prettyPrint = true }
    }
}

private fun JsonObject.stringValue(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
private fun JsonObject.intValue(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
private fun JsonObject.booleanValue(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
