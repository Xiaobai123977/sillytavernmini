package com.stmini.core.storage.codec

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ImportWarning
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Imports Backyard Archive Format files using SillyTavern's BYAF adapter semantics. */
class ByafCardCodec : CardCodec {
    override fun decode(bytes: ByteArray, fileName: String?): DomainResult<DecodedCard> = try {
        val entries = ZipSupport.read(bytes)
        val map = entries.associateBy { it.path }
        val manifestEntry = map["manifest.json"] ?: return validationError("invalid_byaf_manifest")
        val manifest = parseObject(manifestEntry.bytes, "invalid_byaf_manifest")
        val schemaVersion = (manifest["schemaVersion"] as? JsonPrimitive)?.contentOrNull
        val characters = manifest["characters"] as? JsonArray
            ?: return validationError("invalid_byaf_manifest")
        if (characters.isEmpty()) return validationError("invalid_byaf_manifest")
        val characterPath = pathFromManifest(characters.firstOrNull())
            ?: return validationError("invalid_byaf_manifest")
        val characterEntry = map[characterPath] ?: return validationError("invalid_byaf_manifest")
        val character = try {
            parseObject(characterEntry.bytes, "invalid_byaf_character")
        } catch (e: ByafValidationException) {
            return validationError("invalid_byaf_character", e.message)
        }
        val warnings = mutableListOf<ImportWarning>()
        if (schemaVersion != null && schemaVersion != "1") warnings += ImportWarning("unsupported_schema_version", "manifest.json", "BYAF schema version $schemaVersion was imported with best-effort compatibility")
        if (characters.size > 1) {
            warnings += ImportWarning("multiple_characters", "manifest.json", "Only the first BYAF character is imported")
        }
        val sourceDocument = parseJsonDocument(characterEntry.bytes)
        val explicitTavernSpec = (sourceDocument.root as? JsonObject)?.get("spec") as? JsonPrimitive
        val sourceVersion = tolerantSpecVersion(sourceDocument)
        if (explicitTavernSpec?.content in setOf("chara_card_v2", "chara_card_v3")) {
            val scenarioWarnings = mutableListOf<ImportWarning>()
            val validScenarios = readScenarios(manifest, map, scenarioWarnings)
            warnings += scenarioWarnings
            val resolvedAssets = collectAssets(characterPath, character, validScenarios, map, warnings)
            return DomainResult.Ok(
                DecodedCard(
                    sourceDocument,
                    characterEntry.bytes,
                    CardContainerFormat.BYAF,
                    sourceVersion,
                    fileName,
                    warnings,
                    bytes,
                    characterPath,
                    resolvedAssets,
                    resolvedAssets.firstOrNull { it.type == "icon" }?.zipPath,
                    sourceDocument,
                ),
            )
        }
        val characterName = string(character, "name").ifEmpty { string(character, "displayName") }.ifBlank { "Imported character" }

        val scenarioWarnings = mutableListOf<ImportWarning>()
        val validScenarios = readScenarios(manifest, map, scenarioWarnings)
        warnings += scenarioWarnings
        val card = convertCharacter(manifest, character, validScenarios)
        val resolvedAssets = collectAssets(characterPath, character, validScenarios, map, warnings)
        val raw = card.toString().toByteArray(Charsets.UTF_8)
        val document = RawJsonDocument.fromJsonString(raw.toString(Charsets.UTF_8))
        DomainResult.Ok(
            DecodedCard(
                document,
                raw,
                CardContainerFormat.BYAF,
                CardSpecVersion.V2,
                fileName,
                warnings,
                bytes,
                characterPath,
                resolvedAssets,
                resolvedAssets.firstOrNull { it.type == "icon" }?.zipPath,
                document,
            ),
        )
    } catch (e: SecurityException) {
        validationError("invalid_zip_security", e.message ?: "invalid ZIP")
    } catch (e: ByafValidationException) {
        validationError(e.code, e.message)
    } catch (e: Exception) {
        validationError("invalid_byaf_manifest", e.message ?: "invalid BYAF manifest")
    }

    override fun encode(card: DecodedCard, options: CardEncodeOptions): DomainResult<ByteArray> = try {
        val original = card.originalContainer ?: return validationError("byaf_container_missing")
        if (card.rawJsonBytes.isNotEmpty()) {
            return DomainResult.Ok(original)
        }
        val path = card.byafPrimaryCharacterPath ?: return validationError("byaf_primary_path_missing")
        val entries = ZipSupport.read(original)
        val primary = entries.firstOrNull { it.path == path }
        // Backyard character JSON is deliberately retained as-is. A BYAF card is
        // a view over that source archive, while legacy archives containing a
        // Tavern card remain patchable for compatibility with earlier exports.
        val sourceIsTavernCard = primary?.let {
            runCatching {
                val source = parseJsonDocument(it.bytes)
                val spec = (source.root as? JsonObject)?.get("spec") as? JsonPrimitive
                spec?.content in setOf("chara_card_v2", "chara_card_v3")
            }.getOrDefault(false)
        } == true
        val output = if (sourceIsTavernCard) {
            entries.map { if (it.path == path) it.copy(bytes = jsonBytes(card)) else it }
        } else {
            val manifest = entries.firstOrNull { it.path == "manifest.json" }?.let { parseObject(it.bytes, "invalid_byaf_manifest") }
                ?: return validationError("invalid_byaf_manifest")
            val data = (card.rawJson.root as? JsonObject)?.get("data") as? JsonObject
                ?: return validationError("invalid_card", "BYAF card data is missing")
            val baseline = ((card.originalJsonDocument?.root as? JsonObject)?.get("data") as? JsonObject) ?: JsonObject(emptyMap())
            val updatedCharacter = updateBackyardCharacter(primary?.let { parseObject(it.bytes, "invalid_byaf_character") } ?: return validationError("invalid_byaf_character"), data, baseline)
            val scenarioPath = selectedScenarioPath(manifest, entries)
            val updatedScenario = scenarioPath?.let { target ->
                entries.firstOrNull { it.path == target }?.let { entry -> updateBackyardScenario(parseObject(entry.bytes, "corrupt_scenario"), data, baseline) }
            }
            entries.map { entry ->
                when (entry.path) {
                    path -> entry.copy(bytes = updatedCharacter.toString().toByteArray(Charsets.UTF_8))
                    scenarioPath -> if (updatedScenario != null) entry.copy(bytes = updatedScenario.toString().toByteArray(Charsets.UTF_8)) else entry
                    else -> entry
                }
            }
        }
        DomainResult.Ok(ZipSupport.write(output))
    } catch (e: SecurityException) {
        validationError("invalid_zip_security", e.message ?: "invalid ZIP")
    } catch (e: Exception) {
        validationError("invalid_byaf", e.message ?: "invalid BYAF")
    }

    private fun updateBackyardCharacter(source: JsonObject, data: JsonObject, baseline: JsonObject): JsonObject {
        val updated = LinkedHashMap(source)
        if (baseline["name"] != data["name"]) updated["name"] = JsonPrimitive(string(data, "name"))
        val extensions = data["extensions"] as? JsonObject
        if (baseline["extensions"] != data["extensions"]) {
            (extensions?.get("display_name") as? JsonPrimitive)?.let { updated["displayName"] = it }
        }
        if (baseline["description"] != data["description"]) updated["persona"] = JsonPrimitive(unreplaceMacros(string(data, "description")))
        if (baseline["tags"] != data["tags"]) {
            updated["isNSFW"] = JsonPrimitive((data["tags"] as? JsonArray)?.any { (it as? JsonPrimitive)?.contentOrNull.equals("nsfw", ignoreCase = true) } == true)
        }
        if (baseline["character_book"] != data["character_book"]) {
            val entries = ((data["character_book"] as? JsonObject)?.get("entries") as? JsonArray).orEmpty()
            val sourceItems = (source["loreItems"] as? JsonArray).orEmpty()
            updated["loreItems"] = JsonArray(entries.mapIndexedNotNull { index, element ->
                val item = element as? JsonObject ?: return@mapIndexedNotNull null
                val existing = sourceItems.getOrNull(index) as? JsonObject
                val updatedItem = LinkedHashMap(existing ?: emptyMap())
                updatedItem["key"] = JsonPrimitive(((item["keys"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()).joinToString(", "))
                updatedItem["value"] = JsonPrimitive(unreplaceMacros(string(item, "content")))
                JsonObject(updatedItem)
            })
        }
        return JsonObject(updated)
    }

    private fun updateBackyardScenario(source: JsonObject, data: JsonObject, baseline: JsonObject): JsonObject {
        val updated = LinkedHashMap(source)
        if (baseline["scenario"] != data["scenario"]) updated["narrative"] = JsonPrimitive(unreplaceMacros(string(data, "scenario")))
        if (baseline["system_prompt"] != data["system_prompt"]) updated["formattingInstructions"] = JsonPrimitive(unreplaceMacros(string(data, "system_prompt")))
        if (baseline["first_mes"] != data["first_mes"]) {
            val firstMessages = (source["firstMessages"] as? JsonArray)?.toMutableList() ?: mutableListOf()
            val firstMessageObject = (firstMessages.firstOrNull() as? JsonObject)?.toMutableMap() ?: linkedMapOf()
            firstMessageObject["text"] = JsonPrimitive(unreplaceMacros(string(data, "first_mes")))
            if (firstMessages.isEmpty()) firstMessages += JsonObject(firstMessageObject) else firstMessages[0] = JsonObject(firstMessageObject)
            updated["firstMessages"] = JsonArray(firstMessages)
        }
        return JsonObject(updated)
    }

    private fun unreplaceMacros(value: String): String = value
        .replace("{{user}}:", "#{user}:")
        .replace("{{char}}:", "#{character}:")
        .replace("{{char}}", "{character}")
        .replace("{{user}}", "{user}")

    private fun convertCharacter(manifest: JsonObject, character: JsonObject, scenarios: List<JsonObject>): JsonObject {
        val first = scenarios.firstOrNull() ?: JsonObject(emptyMap())
        val extensions = linkedMapOf<String, JsonElement>()
        string(character, "displayName").takeIf(String::isNotEmpty)?.let { extensions["display_name"] = JsonPrimitive(it) }
        val data = linkedMapOf<String, JsonElement>(
            "name" to JsonPrimitive(string(character, "name").ifEmpty { string(character, "displayName") }),
            "description" to JsonPrimitive(replaceMacros(string(character, "persona"))),
            "personality" to JsonPrimitive(""),
            "scenario" to JsonPrimitive(replaceMacros(string(first, "narrative"))),
            "first_mes" to JsonPrimitive(replaceMacros(firstMessage(first))),
            "mes_example" to JsonPrimitive(formatExamples(first["exampleMessages"])),
            "creator_notes" to JsonPrimitive(string(manifestObject(manifest, "author"), "backyardURL")),
            "system_prompt" to JsonPrimitive(replaceMacros(string(first, "formattingInstructions"))),
            "post_history_instructions" to JsonPrimitive(""),
            "alternate_greetings" to JsonArray(alternateGreetings(scenarios).map(::JsonPrimitive)),
            "tags" to JsonArray(if (boolean(character, "isNSFW")) listOf(JsonPrimitive("nsfw")) else emptyList()),
            "creator" to JsonPrimitive(string(manifestObject(manifest, "author"), "name")),
            "character_version" to JsonPrimitive(""),
            "extensions" to JsonObject(extensions),
        )
        convertBook(character["loreItems"])?.let { data["character_book"] = it }
        return JsonObject(
            linkedMapOf(
                "spec" to JsonPrimitive("chara_card_v2"),
                "spec_version" to JsonPrimitive("2.0"),
                "data" to JsonObject(data),
                "create_date" to JsonPrimitive(java.time.Instant.now().toString()),
            ),
        )
    }

    private fun readScenarios(
        manifest: JsonObject,
        map: Map<String, ZipItem>,
        warnings: MutableList<ImportWarning>,
    ): List<JsonObject> {
        val listed = manifest["scenarios"] as? JsonArray
        if (listed == null || listed.isEmpty()) {
            warnings += ImportWarning("missing_scenarios", "manifest.json", "BYAF contains no scenarios")
            return listOf(JsonObject(emptyMap()))
        }
        val result = mutableListOf<JsonObject>()
        listed.forEach { value ->
            val rawPath = (value as? JsonPrimitive)?.contentOrNull
            val normalized = rawPath?.let { safePath(it) }
            if (rawPath == null || normalized == null || map[normalized] == null) {
                warnings += ImportWarning("missing_scenario", rawPath, "Scenario entry is missing")
                return@forEach
            }
            try {
                result += parseObject(map.getValue(normalized).bytes, "corrupt_scenario")
            } catch (_: Exception) {
                warnings += ImportWarning("corrupt_scenario", normalized, "Scenario is not valid JSON")
            }
        }
        if (result.isEmpty()) {
            warnings += ImportWarning("missing_scenarios", "manifest.json", "BYAF contains no valid scenarios")
            return listOf(JsonObject(emptyMap()))
        }
        return result
    }

    private fun collectAssets(
        characterPath: String,
        character: JsonObject,
        scenarios: List<JsonObject>,
        map: Map<String, ZipItem>,
        warnings: MutableList<ImportWarning>,
    ): List<DecodedAsset> {
        val assets = mutableListOf<DecodedAsset>()
        val characterImages = character["images"] as? JsonArray
        if (characterImages == null || characterImages.isEmpty()) {
            warnings += ImportWarning("missing_asset", characterPath, "BYAF character has no images")
        }
        characterImages?.forEachIndexed { index, image ->
            val imageObject = image as? JsonObject ?: return@forEachIndexed
            val raw = string(imageObject, "path")
            val resolved = resolveRelative(characterPath, raw)
            if (resolved == null || map[resolved] == null) {
                warnings += ImportWarning("missing_asset", raw.takeIf { it.isNotEmpty() }, "BYAF character image is missing")
            } else {
                assets += DecodedAsset("icon", string(imageObject, "label"), extensionOf(resolved), resolved, index)
            }
        }
        scenarios.forEachIndexed { index, scenario ->
            val raw = string(scenario, "backgroundImage")
            if (raw.isBlank()) return@forEachIndexed
            val resolved = safePath(raw)
            if (resolved == null || map[resolved] == null) {
                warnings += ImportWarning("missing_asset", raw, "BYAF scenario background is missing")
            } else {
                assets += DecodedAsset("background", "scenario-$index", extensionOf(resolved), resolved, assets.size)
            }
        }
        return assets
    }

    private fun convertBook(element: JsonElement?): JsonObject? {
        val items = element as? JsonArray ?: return null
        if (items.isEmpty()) return null
        val entries = items.mapIndexedNotNull { index, item ->
            val obj = item as? JsonObject ?: return@mapIndexedNotNull null
            val keys = JsonArray(replaceMacros(string(obj, "key")).split(',').map(String::trim).filter(String::isNotEmpty).map(::JsonPrimitive))
            buildJsonObjectCompat(
                "keys" to keys,
                "content" to JsonPrimitive(replaceMacros(string(obj, "value"))),
                "extensions" to JsonObject(emptyMap()),
                "enabled" to JsonPrimitive(true),
                "insertion_order" to JsonPrimitive(index),
            )
        }
        return buildJsonObjectCompat("entries" to JsonArray(entries), "extensions" to JsonObject(emptyMap()))
    }

    private fun alternateGreetings(scenarios: List<JsonObject>): List<String> {
        if (scenarios.size <= 1) return emptyList()
        val firstText = firstMessage(scenarios.first())
        val result = linkedSetOf<String>()
        scenarios.drop(1).forEach { scenario ->
            val text = firstMessage(scenario)
            if (text.isNotEmpty() && text != firstText) result += replaceMacros(text)
        }
        return result.toList()
    }

    private fun formatExamples(element: JsonElement?): String {
        val examples = element as? JsonArray ?: return ""
        return examples.mapNotNull { item ->
            val text = string(item as? JsonObject ?: return@mapNotNull null, "text")
            text.takeIf(String::isNotEmpty)?.let { "<START>\n${replaceMacros(it)}\n" }
        }.joinToString("").trimEnd()
    }

    private fun firstMessage(scenario: JsonObject): String =
        ((scenario["firstMessages"] as? JsonArray)?.firstOrNull() as? JsonObject)?.let { string(it, "text") }.orEmpty()

    private fun manifestObject(manifest: JsonObject, key: String): JsonObject = manifest[key] as? JsonObject ?: JsonObject(emptyMap())
    private fun string(obj: JsonObject?, key: String): String = (obj?.get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun boolean(obj: JsonObject, key: String): Boolean = (obj[key] as? JsonPrimitive)?.booleanOrNull == true
    private fun extensionOf(path: String): String = path.substringAfterLast('.', "").lowercase()

    private fun pathFromManifest(element: JsonElement?): String? = (element as? JsonPrimitive)?.contentOrNull?.let(::safePath)
    private fun safePath(raw: String): String? = runCatching { ZipSupport.normalize(raw) }.getOrNull()
    private fun resolveRelative(baseFile: String, raw: String): String? {
        if (raw.isBlank()) return null
        val parent = baseFile.substringBeforeLast('/', "")
        return safePath(if (parent.isEmpty()) raw else "$parent/$raw")
    }

    private fun parseObject(bytes: ByteArray, code: String): JsonObject =
        (parseJsonDocument(bytes).root as? JsonObject)
            ?: throw ByafValidationException(code, code)

    private fun selectedScenarioPath(manifest: JsonObject, entries: List<ZipItem>): String? {
        val byPath = entries.associateBy { it.path }
        val listed = manifest["scenarios"] as? JsonArray ?: return null
        return listed.firstNotNullOfOrNull { value ->
            val path = (value as? JsonPrimitive)?.contentOrNull?.let(::safePath) ?: return@firstNotNullOfOrNull null
            val entry = byPath[path] ?: return@firstNotNullOfOrNull null
            runCatching { parseObject(entry.bytes, "corrupt_scenario") }.getOrNull()?.let { path }
        }
    }

    private fun replaceMacros(value: String): String = value
        .replace(USER_COLON_MACRO_REGEX, "{{user}}:")
        .replace(CHAR_COLON_MACRO_REGEX, "{{char}}:")
        .replace(CHAR_MACRO_REGEX, "{{char}}")
        .replace(USER_MACRO_REGEX, "{{user}}")

    private fun buildJsonObjectCompat(vararg fields: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*fields))
    private class ByafValidationException(val code: String, override val message: String) : Exception(message)

    private companion object {
        val USER_COLON_MACRO_REGEX = Regex("#\\{user\\}:", RegexOption.IGNORE_CASE)
        val CHAR_COLON_MACRO_REGEX = Regex("#\\{character\\}:", RegexOption.IGNORE_CASE)
        val CHAR_MACRO_REGEX = Regex("\\{character\\}(?!\\})", RegexOption.IGNORE_CASE)
        val USER_MACRO_REGEX = Regex("\\{user\\}(?!\\})", RegexOption.IGNORE_CASE)
    }
}
