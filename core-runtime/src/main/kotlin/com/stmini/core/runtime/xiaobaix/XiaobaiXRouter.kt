package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.BridgeAuthContext
import com.stmini.core.model.BridgeRequestEnvelope
import com.stmini.core.model.BridgeResponseEnvelope
import com.stmini.core.model.BridgeResponseStatus
import com.stmini.core.model.CapabilityUnsupportedError
import com.stmini.core.model.ChatId
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.LlmToolCall
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.ScopeKey
import com.stmini.core.model.VariableScopeKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Dispatches already-authenticated envelopes into the XiaobaiX protocol namespace. */
class XiaobaiXRouter(
    handlers: Map<String, suspend (BridgeRequestEnvelope) -> DomainResult<RawJsonDocument>> = emptyMap(),
    private val stateService: XiaobaiStateService? = null,
    private val state2Engine: XiaobaiState2Engine? = null,
    private val state3Engine: XiaobaiState3Engine? = null,
    private val variableUpdater: XiaobaiVariableUpdater? = null,
    private val varResolver: XiaobaiVarResolver? = null,
    private val vareventEngine: VareventEngine = VareventEngine(),
) {
    private val handlers = handlers.toMap()
    private val engine2: XiaobaiState2Engine by lazy { state2Engine ?: XiaobaiState2Engine(stateService) }
    private val engine3: XiaobaiState3Engine by lazy { state3Engine ?: XiaobaiState3Engine(stateService) }
    private val updater: XiaobaiVariableUpdater by lazy { variableUpdater ?: XiaobaiVariableUpdater() }
    private val eventLock = Any()
    private val eventResponses = object : LinkedHashMap<String, BridgeResponseEnvelope>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BridgeResponseEnvelope>?): Boolean = size > 256
    }
    private val inFlightEvents = mutableMapOf<String, CompletableDeferred<BridgeResponseEnvelope>>()

    suspend fun route(auth: BridgeAuthContext, request: BridgeRequestEnvelope): BridgeResponseEnvelope {
        if (auth.frameId != request.frameId || auth.runtimeId != request.runtimeId || auth.tokenGeneration != request.tokenGeneration) {
            return BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED, errorCode = "bridge_auth_mismatch", errorMessage = "Authenticated frame does not match XiaobaiX request")
        }
        val method = request.method.lowercase()
        val methodTail = method.removePrefix("xiaobaix.").removePrefix("xiaobai.")
        val eventId = ((request.params.root as? JsonObject)?.get("eventId") as? JsonPrimitive)?.contentOrNull
        val eventKey = eventId?.takeIf { it.isNotBlank() }?.let { auth.runtimeId + ":" + auth.frameId + ":" + it }
        val excluded = EXCLUDED.firstOrNull { methodTail == it || methodTail.startsWith("$it.") }
        if (excluded != null) {
            val error = CapabilityUnsupportedError(excluded, "Permanently excluded XiaobaiX capability: $excluded")
            return BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED, errorCode = error.code, errorMessage = error.message)
        }
        val canonicalMethod = "xiaobai.$methodTail"
        val handler = handlers[method] ?: handlers[canonicalMethod] ?: builtinHandler(methodTail)
            ?: return BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED,
                errorCode = "capability_unsupported", errorMessage = "No XiaobaiX handler is bound for " + request.method)

        var owner = true
        val shared = if (eventKey == null) null else synchronized(eventLock) {
            eventResponses[eventKey]?.let {
                owner = false
                return@synchronized CompletableDeferred(it)
            }
            inFlightEvents[eventKey]?.also { owner = false } ?: CompletableDeferred<BridgeResponseEnvelope>().also {
                inFlightEvents[eventKey] = it
            }
        }
        if (!owner) return checkNotNull(shared).await()

        try {
            val response = when (val result = handler(request)) {
                is DomainResult.Ok -> BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.OK, payload = result.value)
                is DomainResult.Err -> BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED,
                    errorCode = result.error.code, errorMessage = result.error.message)
            }
            if (eventKey != null) synchronized(eventLock) {
                eventResponses[eventKey] = response
                inFlightEvents.remove(eventKey, shared)
            }
            shared?.complete(response)
            return response
        } catch (failure: Throwable) {
            if (eventKey != null) synchronized(eventLock) { inFlightEvents.remove(eventKey, shared) }
            shared?.completeExceptionally(failure)
            throw failure
        }
    }

    // ------------------------------------------------------------- built-ins

    private fun builtinHandler(tail: String): (suspend (BridgeRequestEnvelope) -> DomainResult<RawJsonDocument>)? {
        val t = tail.lowercase()
        return when {
            t == "state2.execute" || t == "state2.apply" -> { request -> handleState2Execute(request) }
            t == "state2.parse" -> { request -> handleState2Parse(request) }
            t == "state2.rebuild" || t == "state2.preview" -> { request -> handleState2Rebuild(request) }
            t == "state2.get" -> { request -> handleStateGet(request, XiaobaiStateService.STATE2_NAMESPACE) }
            t == "state2.checkpoints" -> { request -> handleCheckpoints(request, XiaobaiStateService.STATE2_NAMESPACE) }
            t == "state2.rollback" -> { request -> handleState2Rollback(request) }
            t == "state2.align" -> { request -> handleStateAlign(request, XiaobaiStateService.STATE2_NAMESPACE) }
            t == "state3.compile" -> { request -> handleState3Compile(request) }
            t == "state3.init" || t == "state3.initialize" -> { request -> handleState3Init(request) }
            t == "state3.settle" -> { request -> handleState3Settle(request) }
            t == "state3.evaluate" || t == "state3.eval" -> { request -> handleState3Evaluate(request) }
            t == "state3.view" -> { request -> handleState3View(request) }
            t == "state3.tools" -> { request -> handleState3Tools(request) }
            t == "state3.tool" -> { request -> handleState3Tool(request) }
            t == "state3.get" -> { request -> handleStateGet(request, XiaobaiStateService.STATE3_NAMESPACE) }
            t == "state3.save" -> { request -> handleState3Save(request) }
            t == "state3.checkpoints" -> { request -> handleCheckpoints(request, XiaobaiStateService.STATE3_NAMESPACE) }
            t == "state3.align" -> { request -> handleStateAlign(request, XiaobaiStateService.STATE3_NAMESPACE) }
            t == "updater.build-prompt" || t == "updater.prompt" -> { request -> handleUpdaterPrompt(request) }
            t == "updater.diff" -> { request -> handleUpdaterDiff(request) }
            t == "updater.parse" || t == "updater.preview" -> { request -> handleUpdaterParse(request) }
            t == "updater.propose" -> { request -> handleUpdaterPropose(request) }
            t == "updater.commit" || t == "updater.apply" -> { request -> handleUpdaterCommit(request) }
            t == "updater.rollback" -> { request -> handleUpdaterRollback(request) }
            t == "updater.history" -> { request -> handleUpdaterHistory(request) }
            t == "varevent.parse" -> { request -> handleVareventParse(request) }
            t == "varevent.evaluate" || t == "varevent.dryrun" || t == "varevent.test" || t == "varevent.run" -> { request -> handleVareventEvaluate(request) }
            t == "varevent.format" || t == "varevent.serialize" -> { request -> handleVareventFormat(request) }
            t == "varevent.actions" || t == "varevent.apply" -> { request -> handleVareventActions(request) }
            t == "vars.get" -> { request -> handleVarsGet(request) }
            t == "vars.set" -> { request -> handleVarsSet(request) }
            t == "state.align" -> { request -> handleStateAlign(request, paramsOf(request).str("namespace") ?: XiaobaiStateService.STATE2_NAMESPACE) }
            else -> null
        }
    }

    private fun paramsOf(request: BridgeRequestEnvelope): JsonObject = request.params.root as? JsonObject ?: JsonObject(emptyMap())

    private fun okJson(value: JsonObject): DomainResult<RawJsonDocument> = DomainResult.Ok(RawJsonDocument.fromJsonObject(value))

    private suspend fun handleState2Execute(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val state = params["state"] as? JsonObject ?: params["initialState"] as? JsonObject ?: JsonObject(emptyMap())
        val guards = engine2.parseGuards(params["guards"])
        val operations = mutableListOf<State2Operation>()
        (params["ops"] ?: params["updates"])?.let { raw ->
            when (raw) {
                is JsonArray -> {
                    val text = JsonObject(mapOf("updates" to raw)).toString()
                    val parsed = engine2.parseBlock(text) ?: return err("state2_parse_failed", "无法解析更新操作")
                    operations += parsed
                }
                is JsonPrimitive -> {
                    val parsed = engine2.parseBlock(raw.content) ?: return err("state2_parse_failed", "无法解析更新操作")
                    operations += parsed
                }
                else -> Unit
            }
        }
        val text = params.str("text")
        if (!text.isNullOrBlank()) {
            val parsed = engine2.parseResponse(text)
            if (parsed is DomainResult.Err) return parsed
            operations += (parsed as DomainResult.Ok).value
        }
        val outcome = engine2.execute(state, operations, guards)
        return okJson(outcomeJson(outcome))
    }

    private fun handleState2Parse(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val text = params.str("text") ?: params.str("source") ?: params.str("response") ?: ""
        val parsed = engine2.parseResponse(text)
        if (parsed is DomainResult.Err) return parsed
        val ops = (parsed as DomainResult.Ok).value
        return okJson(buildJsonObject {
            put("ok", true)
            put("operations", JsonArray(ops.map { operationJson(it) }))
            put("blocks", JsonArray(engine2.extractState2Blocks(text).map { JsonPrimitive(it) }))
        })
    }

    private fun handleState2Rebuild(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val initialState = params["initialState"] as? JsonObject ?: params["state"] as? JsonObject ?: JsonObject(emptyMap())
        val guards = engine2.parseGuards(params["guards"])
        val recordsRaw = params["records"] as? JsonArray ?: params["messages"] as? JsonArray ?: JsonArray(emptyList())
        val records = recordsRaw.mapIndexedNotNull { index, item ->
            when (item) {
                is JsonObject -> {
                    val messageId = item.str("messageId") ?: item.str("id") ?: ("message-" + index)
                    val operations = (item["operations"] as? JsonArray)?.let { ops ->
                        engine2.parseBlock(JsonObject(mapOf("updates" to ops)).toString()).orEmpty()
                    } ?: emptyList()
                    State2RebuildRecord(
                        messageId = messageId,
                        swipeId = item.str("swipeId") ?: "0",
                        floor = item.int("floor") ?: -1,
                        text = item.str("text") ?: item.str("content") ?: "",
                        operations = operations,
                    )
                }
                is JsonPrimitive -> State2RebuildRecord(messageId = "message-" + index, text = item.content)
                else -> null
            }
        }
        val preview = engine2.previewRebuild(initialState, guards, records)
        if (preview is DomainResult.Err) return preview
        val value = (preview as DomainResult.Ok).value
        return okJson(buildJsonObject {
            put("ok", true)
            put("before", value.before)
            put("after", value.after)
            put("steps", JsonArray(value.steps.map { step ->
                buildJsonObject {
                    put("messageId", step.messageId)
                    put("swipeId", step.swipeId)
                    put("operationCount", step.operationCount)
                    put("appliedCount", step.appliedCount)
                    put("rejectedCount", step.rejectedCount)
                    put("changedPaths", JsonArray(step.changedPaths.map { JsonPrimitive(it) }))
                    put("diagnostics", JsonArray(step.diagnostics.map { JsonPrimitive(it) }))
                    put("after", step.after)
                }
            }))
            put("diffs", JsonArray(value.diffs.map { diffJson(it) }))
            put("diagnostics", JsonArray(value.diagnostics.map { JsonPrimitive(it) }))
        })
    }

    private suspend fun handleState2Rollback(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        stateService ?: return err("state_service_unavailable", "状态存储服务不可用")
        val scope = scopeFor(params) ?: return err("chat_required", "需要提供 chatId")
        val checkpointId = params.str("checkpointId") ?: params.str("id") ?: return err("checkpoint_required", "需要提供 checkpointId")
        val result = engine2.rollbackToCheckpoint(scope, request.scopeEpoch, checkpointId)
        if (result is DomainResult.Err) return result
        return okJson(buildJsonObject {
            put("ok", true)
            put("checkpointId", checkpointId)
            put("state", (result as DomainResult.Ok).value)
        })
    }

    private suspend fun handleStateGet(request: BridgeRequestEnvelope, namespace: String): DomainResult<RawJsonDocument> {
        val service = stateService ?: return err("state_service_unavailable", "状态存储服务不可用")
        val params = paramsOf(request)
        val scope = scopeFor(params) ?: return err("chat_required", "需要提供 chatId")
        val doc = service.readStateDocument(scope, request.scopeEpoch, namespace)
        if (doc is DomainResult.Err) return doc
        val value = (doc as DomainResult.Ok).value
        val root = value.root
        return okJson(buildJsonObject {
            put("ok", true)
            put("namespace", namespace)
            put("revision", value.revision)
            put("document", root ?: JsonNull)
            put("state", (root?.get("state") as? JsonObject) ?: (root ?: JsonNull))
        })
    }

    private suspend fun handleCheckpoints(request: BridgeRequestEnvelope, namespace: String): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val chatId = params.str("chatId")
        val service = stateService
        if (service != null && params.containsKey("chatId")) {
            val scope = scopeFor(params)!!
            val listed = service.listCheckpoints(scope, request.scopeEpoch, namespace, chatId)
            if (listed is DomainResult.Err) return listed
            return okJson(buildJsonObject {
                put("ok", true)
                put("namespace", namespace)
                put("checkpoints", JsonArray((listed as DomainResult.Ok).value.map { it }))
            })
        }
        if (params.str("source") == "memory" || params.str("source") == "in-memory" || service == null) {
            val items = if (namespace == XiaobaiStateService.STATE3_NAMESPACE) {
                if (chatId != null) engine3.checkpoints(chatId).map { cp ->
                    buildJsonObject {
                        put("id", cp.id); put("chatId", cp.chatId); put("messageId", cp.messageId); put("swipeId", cp.swipeId)
                        put("floor", cp.floor); put("definitionId", cp.definitionId); put("state", cp.state)
                    }
                } else emptyList()
            } else {
                if (chatId != null) engine2.checkpoints(chatId).map { cp -> checkpointJson(cp) } else emptyList()
            }
            return okJson(buildJsonObject {
                put("ok", true); put("namespace", namespace); put("source", "memory")
                put("checkpoints", JsonArray(items))
            })
        }
        return err("scope_required", "需要提供 chatId")
    }

    private suspend fun handleStateAlign(request: BridgeRequestEnvelope, namespace: String): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val chatId = params.str("chatId") ?: return err("chat_required", "需要提供 chatId")
        val remaining = (params["remainingMessageIds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val service = stateService
        if (service != null) {
            val scope = scopeFor(params) ?: return err("chat_required", "需要提供 chatId")
            if (remaining != null) {
                val aligned = service.alignStateAfterDeleteFloors(scope, request.scopeEpoch, namespace, chatId, remaining)
                if (aligned is DomainResult.Err) return aligned
                val v = (aligned as DomainResult.Ok).value
                return okJson(alignmentJson(v.aligned, v.restoredFromMessageId, v.restoredFromSwipeId, v.state, v.needsRebuild, v.diagnostics))
            }
            val messageId = params.str("messageId") ?: ""
            val swipeId = params.str("swipeId") ?: "0"
            val current = params["state"] as? JsonObject
            val aligned = service.alignStateToSwipe(scope, request.scopeEpoch, namespace, chatId, messageId, swipeId, current)
            if (aligned is DomainResult.Err) return aligned
            val v = (aligned as DomainResult.Ok).value
            return okJson(alignmentJson(v.aligned, v.restoredFromMessageId, v.restoredFromSwipeId, v.state, v.needsRebuild, v.diagnostics))
        }
        val current = params["state"] as? JsonObject ?: JsonObject(emptyMap())
        return if (namespace == XiaobaiStateService.STATE3_NAMESPACE) {
            val aligned = if (remaining != null) engine3.alignAfterDeleteFloors(chatId, remaining, current)
            else engine3.alignSwipe(chatId, params.str("messageId") ?: "", params.str("swipeId") ?: "0", current)
            okJson(alignmentJson(aligned.aligned, aligned.restoredFromMessageId, aligned.restoredFromSwipeId, aligned.state, aligned.needsRebuild, aligned.diagnostics))
        } else {
            val aligned = if (remaining != null) engine2.alignAfterDeleteFloors(chatId, remaining, current)
            else engine2.alignSwipe(chatId, params.str("messageId") ?: "", params.str("swipeId") ?: "0", current)
            okJson(alignmentJson(aligned.aligned, aligned.restoredFromMessageId, aligned.restoredFromSwipeId, aligned.state, aligned.needsRebuild, aligned.diagnostics))
        }
    }

    private fun handleState3Compile(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val compiled = compileDefinitionParam(paramsOf(request))
        if (compiled is DomainResult.Err) return compiled
        return okJson(definitionJson((compiled as DomainResult.Ok).value))
    }

    private fun handleState3Init(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val compiled = compileDefinitionParam(paramsOf(request))
        if (compiled is DomainResult.Err) return compiled
        val def = (compiled as DomainResult.Ok).value
        val init = engine3.initializeState(def)
        if (init is DomainResult.Err) return init
        val state = (init as DomainResult.Ok).value
        return okJson(buildJsonObject {
            put("ok", true)
            put("state", state)
            put("view", engine3.projectHostView(state, def))
        })
    }

    private fun handleState3Settle(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val compiled = compileDefinitionParam(params)
        if (compiled is DomainResult.Err) return compiled
        val def = (compiled as DomainResult.Ok).value
        val state = params["state"] as? JsonObject ?: JsonObject(emptyMap())
        val event = params.str("event") ?: "turn"
        val settled = engine3.settle(state, def, event)
        if (settled is DomainResult.Err) return settled
        return okJson(settlementJson((settled as DomainResult.Ok).value))
    }

    private fun handleState3Evaluate(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val expression = params.str("expression") ?: params.str("expr") ?: return err("expression_required", "需要提供 expression")
        val state = params["state"] as? JsonObject ?: JsonObject(emptyMap())
        val definition = if (params.containsKey("definition")) {
            val compiled = compileDefinitionParam(params)
            if (compiled is DomainResult.Err) return compiled
            (compiled as DomainResult.Ok).value
        } else null
        val evaluated = engine3.evaluateExpression(expression, state, definition)
        if (evaluated is DomainResult.Err) return evaluated
        return okJson(buildJsonObject {
            put("ok", true)
            put("expression", expression)
            put("value", (evaluated as DomainResult.Ok).value)
        })
    }

    private fun handleState3View(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val compiled = compileDefinitionParam(params)
        if (compiled is DomainResult.Err) return compiled
        val def = (compiled as DomainResult.Ok).value
        val state = (params["state"] as? JsonObject) ?: (engine3.initializeState(def) as? DomainResult.Ok)?.value ?: JsonObject(emptyMap())
        return okJson(buildJsonObject {
            put("ok", true)
            put("view", engine3.projectHostView(state, def))
        })
    }

    private fun handleState3Tools(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val definition = if (params.containsKey("definition")) {
            val compiled = compileDefinitionParam(params)
            if (compiled is DomainResult.Err) return compiled
            (compiled as DomainResult.Ok).value
        } else null
        val tools = engine3.toolDefinitions(definition)
        return okJson(buildJsonObject {
            put("ok", true)
            put("tools", JsonArray(tools.map { tool ->
                buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("parameters", tool.parameters)
                }
            }))
        })
    }

    private suspend fun handleState3Tool(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val compiled = compileDefinitionParam(params)
        if (compiled is DomainResult.Err) return compiled
        val def = (compiled as DomainResult.Ok).value
        val state = params["state"] as? JsonObject ?: JsonObject(emptyMap())
        val name = params.str("name") ?: params.str("tool") ?: return err("tool_name_required", "需要提供工具名称 name")
        val arguments = when (val raw = params["arguments"] ?: params["args"]) {
            null -> "{}"
            is JsonPrimitive -> raw.content
            else -> raw.toString()
        }
        val session = State3ToolSession(state = state, definition = def, event = params.str("event") ?: "turn")
        val call = LlmToolCall(id = params.str("id") ?: "route-tool", name = name, arguments = arguments)
        val result = engine3.dispatchToolCall(call, session)
        return okJson(buildJsonObject {
            put("ok", !result.isError)
            put("toolCallId", result.toolCallId)
            put("name", result.name)
            put("isError", result.isError)
            put("content", result.content)
            put("state", session.state)
        })
    }

    private suspend fun handleState3Save(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        stateService ?: return err("state_service_unavailable", "状态存储服务不可用")
        val scope = scopeFor(params) ?: return err("chat_required", "需要提供 chatId")
        val compiled = compileDefinitionParam(params)
        if (compiled is DomainResult.Err) return compiled
        val def = (compiled as DomainResult.Ok).value
        val state = params["state"] as? JsonObject ?: return err("state_required", "需要提供 state")
        val saved = engine3.saveState(scope, request.scopeEpoch, state, def)
        if (saved is DomainResult.Err) return saved
        return okJson(buildJsonObject { put("ok", true); put("state", (saved as DomainResult.Ok).value) })
    }

    // ------------------------------------------------------------- updater

    private fun updaterInput(params: JsonObject): VariableUpdateInput {
        val messages = (params["messages"] as? JsonArray ?: params["recentMessages"] as? JsonArray)?.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            UpdaterMessage(obj.str("role") ?: "user", obj.str("content") ?: obj.str("text") ?: "")
        }.orEmpty()
        return VariableUpdateInput(
            state2 = params["state2"] as? JsonObject ?: JsonObject(emptyMap()),
            state3 = params["state3"] as? JsonObject ?: JsonObject(emptyMap()),
            scopedVariables = (params["variables"] ?: params["scopedVariables"]) as? JsonObject ?: JsonObject(emptyMap()),
            recentMessages = messages,
            customInstructions = params.str("instructions") ?: params.str("customInstructions") ?: "",
            state3Definition = (params["state3Definition"] ?: params["definition"]) as? JsonObject,
            tools = emptyList(),
        )
    }

    private fun updaterConfig(params: JsonObject): VariableUpdaterConfig = VariableUpdaterConfig(
        includeUnchanged = (params["includeUnchanged"] as? JsonPrimitive)?.booleanOrNull ?: false,
        maxPatchOps = (params["maxPatchOps"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 256,
    )

    private fun handleUpdaterPrompt(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val prompt = updater.buildPrompt(updaterInput(params), updaterConfig(params))
        return okJson(buildJsonObject {
            put("ok", true)
            put("systemPrompt", prompt.systemPrompt)
            put("userPrompt", prompt.userPrompt)
            put("fullPrompt", prompt.fullPrompt)
            put("truncated", prompt.truncated)
            put("tools", JsonArray(prompt.tools.map { tool ->
                buildJsonObject { put("name", tool.name); put("description", tool.description); put("parameters", tool.parameters) }
            }))
        })
    }

    private fun handleUpdaterDiff(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val before = params["before"]
        val after = params["after"]
        if (before == null || after == null) return err("diff_input_required", "需要提供 before 与 after")
        val includeUnchanged = (params["includeUnchanged"] as? JsonPrimitive)?.booleanOrNull ?: false
        val diffs = XiaobaiStateDiff.compute(before, after, includeUnchanged)
        return okJson(buildJsonObject {
            put("ok", true)
            put("count", diffs.size)
            put("diffs", JsonArray(diffs.map { diffJson(it) }))
            put("lines", JsonArray(diffs.map { JsonPrimitive(XiaobaiStateDiff.describe(it)) }))
        })
    }

    private suspend fun handleUpdaterParse(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val response = params.str("response") ?: params.str("rawResponse") ?: params.str("text") ?: ""
        val input = updaterInput(params)
        val config = updaterConfig(params)
        val proposal = updater.proposeFromResponse(input, response, config)
        if (proposal is DomainResult.Err) return proposal
        return okJson(proposalJson((proposal as DomainResult.Ok).value))
    }

    private suspend fun handleUpdaterPropose(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val proposal = updater.propose(updaterInput(params), updaterConfig(params))
        if (proposal is DomainResult.Err) return proposal
        return okJson(proposalJson((proposal as DomainResult.Ok).value))
    }

    private suspend fun handleUpdaterCommit(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val chatId = params.str("chatId") ?: return err("chat_required", "需要提供 chatId")
        val response = params.str("response") ?: params.str("rawResponse") ?: params.str("text") ?: ""
        val proposal = updater.proposeFromResponse(updaterInput(params), response, updaterConfig(params))
        if (proposal is DomainResult.Err) return proposal
        val scope = if (params.containsKey("chatId")) scopeFor(params) else null
        val committed = updater.commit(
            proposal = (proposal as DomainResult.Ok).value,
            chatId = chatId,
            messageId = params.str("messageId") ?: "",
            swipeId = params.str("swipeId") ?: "0",
            scope = scope,
            epoch = request.scopeEpoch,
            stateService = stateService,
            state2Engine = engine2,
            state3Engine = engine3,
        )
        if (committed is DomainResult.Err) return committed
        return okJson(commitJson((committed as DomainResult.Ok).value))
    }

    private suspend fun handleUpdaterRollback(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val chatId = params.str("chatId") ?: return err("chat_required", "需要提供 chatId")
        val scope = if (stateService != null) scopeFor(params) else null
        val rolled = updater.rollbackLatest(chatId, scope, request.scopeEpoch, stateService)
        if (rolled is DomainResult.Err) return rolled
        val record = (rolled as DomainResult.Ok).value
        return okJson(buildJsonObject {
            put("ok", true)
            put("commitId", record.id)
            put("state2", record.beforeState2)
            put("state3", record.beforeState3)
            put("variables", record.beforeVariables)
        })
    }

    private fun handleUpdaterHistory(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val chatId = params.str("chatId") ?: return err("chat_required", "需要提供 chatId")
        val history = updater.commitHistory(chatId)
        return okJson(buildJsonObject {
            put("ok", true)
            put("count", history.size)
            put("commits", JsonArray(history.map { record ->
                buildJsonObject {
                    put("id", record.id); put("chatId", record.chatId); put("messageId", record.messageId)
                    put("swipeId", record.swipeId); put("createdAtEpochMs", record.createdAtEpochMs)
                    put("state2", record.afterState2); put("state3", record.afterState3)
                }
            }))
        })
    }

    // ------------------------------------------------------------ varevent

    private fun handleVareventParse(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val source = params.str("source") ?: params.str("text") ?: ""
        val parsed = vareventEngine.parse(source)
        return okJson(buildJsonObject {
            put("ok", true)
            put("count", parsed.size)
            put("blocks", parsed.blocks.size)
            put("events", JsonArray(parsed.map { eventJson(it) }))
        })
    }

    private fun handleVareventEvaluate(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val source = params.str("source") ?: params.str("text") ?: ""
        val values = params["values"] as? JsonObject ?: JsonObject(emptyMap())
        val dry = vareventEngine.dryRun(source) { path -> XiaobaiVarResolver.resolveInRoot(values, path) }
        if (dry is DomainResult.Err) return dry
        val result = (dry as DomainResult.Ok).value
        return okJson(buildJsonObject {
            put("ok", true)
            put("matched", result.winners.size)
            put("display", result.display ?: "")
            put("winners", JsonArray(result.winners.map { winner ->
                buildJsonObject {
                    put("eventId", winner.event.id)
                    put("blockIndex", winner.event.blockIndex)
                    put("display", winner.display ?: "")
                    put("actions", JsonArray(winner.actions.map { actionJson(it) }))
                }
            }))
            put("actions", JsonArray(result.actions.map { actionJson(it) }))
            put("diagnostics", JsonArray(result.diagnostics.map { JsonPrimitive(it) }))
        })
    }

    private fun handleVareventFormat(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val events = mutableListOf<VareventEngine.EventDescriptor>()
        val array = params["events"] as? JsonArray
        if (array != null) {
            array.forEachIndexed { index, item ->
                val obj = item as? JsonObject ?: return@forEachIndexed
                val id = obj.str("id") ?: ("event" + (index + 1))
                val condition = obj.str("condition")
                val actions = LinkedHashMap<String, String>()
                (obj["actions"] as? JsonObject)?.forEach { (key, value) ->
                    (value as? JsonPrimitive)?.contentOrNull?.let { actions[key] = it }
                }
                if (obj["display"] != null && !actions.containsKey("display")) {
                    (obj["display"] as? JsonPrimitive)?.contentOrNull?.let { actions["display"] = it }
                }
                events += VareventEngine.EventDescriptor(
                    order = obj.int("order") ?: index,
                    id = id,
                    condition = condition,
                    variableTargets = emptyList(),
                    actions = actions,
                    rawPayload = "",
                    blockIndex = obj.int("blockIndex") ?: 0,
                )
            }
        }
        val block = vareventEngine.formatVareventBlock(events)
        val reparsed = vareventEngine.parse(block)
        return okJson(buildJsonObject {
            put("ok", true)
            put("block", block)
            put("roundtripCount", reparsed.size)
        })
    }

    private fun handleVareventActions(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val source = params.str("source") ?: params.str("text") ?: ""
        val values = params["values"] as? JsonObject ?: JsonObject(emptyMap())
        val dry = vareventEngine.dryRun(source) { path -> XiaobaiVarResolver.resolveInRoot(values, path) }
        if (dry is DomainResult.Err) return dry
        val result = (dry as DomainResult.Ok).value
        val initialState = params["state"] as? JsonObject ?: JsonObject(emptyMap())
        val applied = vareventEngine.applyActions(result.actions, initialState, engine2)
        return okJson(buildJsonObject {
            put("ok", true)
            put("display", result.display ?: "")
            put("displays", JsonArray(applied.displays.map { JsonPrimitive(it) }))
            put("slashCommands", JsonArray(applied.slashCommands.map { JsonPrimitive(it) }))
            put("setvarPaths", JsonArray(applied.setvarPaths.map { JsonPrimitive(it) }))
            put("addvarPaths", JsonArray(applied.addvarPaths.map { JsonPrimitive(it) }))
            put("state2Operations", JsonArray(applied.state2Operations.map { operationJson(it) }))
            put("state3Patches", JsonArray(applied.state3Patches.map { it }))
            put("state", applied.state)
            put("diagnostics", JsonArray(applied.diagnostics.map { JsonPrimitive(it) }))
        })
    }

    // ------------------------------------------------------------- vars

    private suspend fun handleVarsGet(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val resolver = varResolver
        val scope = scopeFor(params)
        val path = params.str("path") ?: return err("path_required", "需要提供 path")
        if (resolver != null && scope != null) {
            val resolved = resolver.resolve(scope, request.scopeEpoch, path)
            if (resolved is DomainResult.Err) return resolved
            val value = (resolved as DomainResult.Ok).value
            return okJson(buildJsonObject {
                put("ok", true)
                put("path", path)
                put("value", value ?: JsonNull)
                put("text", XiaobaiVarResolver.compactValue(value))
            })
        }
        val root = params["variables"] as? JsonObject ?: JsonObject(emptyMap())
        val value = XiaobaiVarResolver.resolveInRoot(root, path)
        return okJson(buildJsonObject {
            put("ok", true)
            put("path", path)
            put("value", value ?: JsonNull)
            put("text", XiaobaiVarResolver.compactValue(value))
        })
    }

    private suspend fun handleVarsSet(request: BridgeRequestEnvelope): DomainResult<RawJsonDocument> {
        val params = paramsOf(request)
        val resolver = varResolver ?: return err("var_resolver_unavailable", "变量解析服务不可用")
        val scope = scopeFor(params) ?: return err("chat_required", "需要提供 chatId")
        val path = params.str("path") ?: return err("path_required", "需要提供 path")
        val value = params["value"] ?: params["raw"]?.let { JsonPrimitive((it as? JsonPrimitive)?.contentOrNull ?: it.toString()) } ?: JsonNull
        val result = resolver.xbsetvar(scope, request.scopeEpoch, path, value)
        if (result is DomainResult.Err) return result
        val r = (result as DomainResult.Ok).value
        return okJson(buildJsonObject {
            put("ok", true)
            put("path", r.path)
            put("previous", r.previous ?: JsonNull)
            put("current", r.current)
            put("revision", r.revision)
        })
    }

    // ------------------------------------------------------------- helpers

    private fun compileDefinitionParam(params: JsonObject): DomainResult<State3Definition> {
        val raw = params["definition"] ?: params["def"] ?: params["schema"]
            ?: return DomainResult.Err(DomainError.Validation("definition_required", "需要提供状态 3 定义 definition"))
        return when (raw) {
            is JsonObject -> engine3.compileDefinition(raw)
            is JsonPrimitive -> engine3.compileDefinition(raw.content)
            else -> DomainResult.Err(DomainError.Validation("definition_invalid", "状态 3 定义格式无效"))
        }
    }

    private fun scopeFor(params: JsonObject): ScopeKey? {
        val chatId = params.str("chatId") ?: return null
        return ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId(chatId))
    }

    private fun err(code: String, message: String): DomainResult<RawJsonDocument> =
        DomainResult.Err(DomainError.Validation(code, message))

    private fun outcomeJson(outcome: State2ExecutionOutcome): JsonObject = buildJsonObject {
        put("ok", outcome.rejected.isEmpty())
        put("state", outcome.state)
        put("applied", JsonArray(outcome.applied.map { resultJson(it) }))
        put("rejected", JsonArray(outcome.rejected.map { resultJson(it) }))
        put("diagnostics", JsonArray(outcome.diagnostics.map { JsonPrimitive(it) }))
        put("changedPaths", JsonArray(outcome.changedPaths.map { JsonPrimitive(it) }))
        put("diffs", JsonArray(outcome.diffs.map { diffJson(it) }))
    }

    private fun resultJson(result: State2OperationResult): JsonObject = buildJsonObject {
        put("index", result.index)
        put("operation", operationJson(result.operation))
        put("applied", result.applied)
        put("previous", result.previous ?: JsonNull)
        put("current", result.current ?: JsonNull)
        result.errorCode?.let { put("errorCode", it) }
        result.message?.let { put("message", it) }
    }

    private fun operationJson(op: State2Operation): JsonObject = buildJsonObject {
        put("op", op.type)
        put("path", op.path)
        op.value?.let { put("value", it) }
        op.min?.let { put("min", it) }
        op.max?.let { put("max", it) }
    }

    private fun diffJson(entry: VariableDiffEntry): JsonObject = buildJsonObject {
        put("path", entry.path)
        put("kind", entry.kind.name)
        put("oldValue", entry.oldValue ?: JsonNull)
        put("newValue", entry.newValue ?: JsonNull)
    }

    private fun diagnosticJson(d: State3Diagnostic): JsonObject = buildJsonObject {
        put("code", d.code)
        put("severity", d.severity.name.lowercase())
        put("message", d.message)
        put("path", d.path?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    private fun definitionJson(def: State3Definition): JsonObject = buildJsonObject {
        put("ok", true)
        put("id", def.id)
        put("title", def.title)
        put("version", def.version)
        put("digest", def.digest)
        put("fields", JsonArray(def.fields.map { field ->
            buildJsonObject {
                put("key", field.key)
                put("label", field.label)
                put("type", field.type.name.lowercase())
                put("computed", field.computed)
                put("mutable", field.mutable)
                field.defaultValue?.let { put("default", it) }
                field.min?.let { put("min", it) }
                field.max?.let { put("max", it) }
                field.expression?.let { put("expression", it) }
                if (field.enumValues.isNotEmpty()) put("enum", JsonArray(field.enumValues.map { JsonPrimitive(it) }))
                if (field.description.isNotBlank()) put("description", field.description)
            }
        }))
        put("settlement", buildJsonObject {
            put("enabled", def.settlement.enabled)
            put("clamp", def.settlement.clamp)
            put("maxRuleSteps", def.settlement.maxRuleSteps)
            put("rules", JsonArray(def.settlement.rules.map { rule ->
                buildJsonObject {
                    put("name", rule.name)
                    put("condition", rule.condition ?: "")
                    put("set", JsonObject(rule.set))
                    put("add", JsonObject(rule.add.mapValues { JsonPrimitive(it.value) }))
                    rule.message?.let { put("message", it) }
                }
            }))
            put("validationRules", JsonArray(def.settlement.validationRules.map { rule ->
                buildJsonObject {
                    put("name", rule.name)
                    put("path", rule.path ?: "")
                    put("expression", rule.expression ?: "")
                    put("required", rule.required)
                    rule.min?.let { put("min", it) }
                    rule.max?.let { put("max", it) }
                    rule.message?.let { put("message", it) }
                }
            }))
        })
    }

    private fun settlementJson(result: State3SettlementResult): JsonObject = buildJsonObject {
        put("ok", result.valid)
        put("definitionId", result.definitionId)
        put("event", result.event)
        put("changed", result.changed)
        put("valid", result.valid)
        put("appliedRules", JsonArray(result.appliedRules.map { JsonPrimitive(it) }))
        put("diagnostics", JsonArray(result.diagnostics.map { diagnosticJson(it) }))
        put("fields", JsonArray(result.fields.map { view ->
            buildJsonObject {
                put("key", view.key)
                put("label", view.label)
                put("type", view.type.name.lowercase())
                put("value", view.value ?: JsonNull)
                put("computed", view.computed)
                put("mutable", view.mutable)
                if (view.enumValues.isNotEmpty()) put("enum", JsonArray(view.enumValues.map { JsonPrimitive(it) }))
            }
        }))
        put("before", result.before)
        put("after", result.after)
        put("diffs", JsonArray(result.diffs.map { diffJson(it) }))
    }

    private fun checkpointJson(cp: State2Checkpoint): JsonObject = buildJsonObject {
        put("id", cp.id); put("chatId", cp.chatId); put("messageId", cp.messageId); put("swipeId", cp.swipeId)
        put("floor", cp.floor); put("sequence", cp.sequence); put("createdAtEpochMs", cp.createdAtEpochMs)
        put("label", cp.label?.let { JsonPrimitive(it) } ?: JsonNull); put("digest", cp.digest); put("state", cp.state)
    }

    private fun alignmentJson(
        aligned: Boolean,
        restoredMessageId: String?,
        restoredSwipeId: String?,
        state: JsonObject,
        needsRebuild: Boolean,
        diagnostics: List<String>,
    ): JsonObject = buildJsonObject {
        put("ok", true)
        put("aligned", aligned)
        put("restoredFromMessageId", restoredMessageId?.let { JsonPrimitive(it) } ?: JsonNull)
        put("restoredFromSwipeId", restoredSwipeId?.let { JsonPrimitive(it) } ?: JsonNull)
        put("needsRebuild", needsRebuild)
        put("state", state)
        put("diagnostics", JsonArray(diagnostics.map { JsonPrimitive(it) }))
    }

    private fun proposalJson(proposal: VariableUpdateProposal): JsonObject = buildJsonObject {
        put("ok", true)
        put("updates", JsonArray(proposal.updates.map { operationJson(it) }))
        put("beforeState2", proposal.beforeState2)
        put("beforeState3", proposal.beforeState3)
        put("beforeVariables", proposal.beforeVariables)
        put("afterState2", proposal.afterState2)
        put("afterState3", proposal.afterState3)
        put("afterVariables", proposal.afterVariables)
        put("sections", JsonArray(proposal.sectionDiffs.map { section ->
            buildJsonObject {
                put("section", section.section)
                put("diffs", JsonArray(section.diffs.map { diffJson(it) }))
            }
        }))
        put("diffs", JsonArray(proposal.diffs.map { diffJson(it) }))
        put("diagnostics", JsonArray(proposal.diagnostics.map { JsonPrimitive(it) }))
        put("reason", proposal.reason ?: "")
        put("truncated", proposal.truncated)
        put("toolCallCount", proposal.usedToolCalls.size)
    }

    private fun commitJson(result: VariableUpdateCommitResult): JsonObject = buildJsonObject {
        put("ok", true)
        put("commitId", result.commitId)
        put("previewOnly", result.previewOnly)
        put("afterState2", result.afterState2)
        put("afterState3", result.afterState3)
        put("afterVariables", result.afterVariables)
        put("diffs", JsonArray(result.diffs.map { diffJson(it) }))
        put("checkpointId", result.checkpoint?.id?.let { JsonPrimitive(it) } ?: JsonNull)
        put("committedAtEpochMs", result.committedAtEpochMs)
        put("diagnostics", JsonArray(result.diagnostics.map { JsonPrimitive(it) }))
    }

    private fun eventJson(event: VareventEngine.EventDescriptor): JsonObject = buildJsonObject {
        put("order", event.order)
        put("id", event.id)
        put("condition", event.condition ?: "")
        put("blockIndex", event.blockIndex)
        put("actions", JsonObject(event.actions.mapValues { JsonPrimitive(it.value) }))
    }

    private fun actionJson(action: VareventAction): JsonObject = buildJsonObject {
        put("kind", action.kind)
        put("value", action.value)
        put("path", action.path?.let { JsonPrimitive(it) } ?: JsonNull)
        action.payload?.let { put("payload", it) }
        if (action.operations.isNotEmpty()) put("operations", JsonArray(action.operations.map { operationJson(it) }))
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

    companion object {
        private val EXCLUDED = setOf("ebook", "os", "agent", "cloud", "xiaobai_os", "assistant_agent", "cloud_tasks")

        /** Built-in method tails registered by XiaobaiXRouter for State 2 / State 3 / Updater / Varevent. */
        val BUILTIN_METHODS: List<String> = listOf(
            "state2.execute", "state2.parse", "state2.rebuild", "state2.preview", "state2.get", "state2.checkpoints", "state2.rollback", "state2.align",
            "state3.compile", "state3.init", "state3.initialize", "state3.settle", "state3.evaluate", "state3.eval", "state3.view", "state3.tools", "state3.tool", "state3.get", "state3.save", "state3.checkpoints", "state3.align",
            "updater.build-prompt", "updater.prompt", "updater.diff", "updater.parse", "updater.preview", "updater.propose", "updater.commit", "updater.apply", "updater.rollback", "updater.history",
            "varevent.parse", "varevent.evaluate", "varevent.dryrun", "varevent.test", "varevent.run", "varevent.format", "varevent.serialize", "varevent.actions", "varevent.apply",
            "vars.get", "vars.set",
        )
    }
}
