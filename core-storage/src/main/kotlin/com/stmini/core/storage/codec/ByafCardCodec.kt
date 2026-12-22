package com.stmini.core.storage.codec

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ImportWarning
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ByafCardCodec : CardCodec {
    override fun decode(bytes: ByteArray, fileName: String?): DomainResult<DecodedCard> = try {
        val entries = ZipSupport.read(bytes); val map = entries.associateBy { it.path }
        val manifestEntry = map["manifest.json"] ?: return validationError("invalid_byaf_manifest")
        val manifest = Json.parseToJsonElement(manifestEntry.bytes.toString(Charsets.UTF_8)) as? JsonObject ?: return validationError("invalid_byaf_manifest")
        val schema = manifest["schemaVersion"] ?: return validationError("invalid_byaf_manifest")
        val chars = manifest["characters"] as? JsonArray ?: return validationError("invalid_byaf_manifest")
        if (chars.isEmpty()) return validationError("invalid_byaf_manifest")
        val path = (chars.firstOrNull() as? JsonPrimitive)?.content?.let(ZipSupport::normalize) ?: return validationError("invalid_byaf_manifest")
        val character = map[path] ?: return validationError("invalid_byaf_manifest")
        val raw = character.bytes.copyOf(); val doc = RawJsonDocument.fromJsonString(raw.toString(Charsets.UTF_8))
        val validation = CardValidator.validate(doc)
        val version = validation.version ?: CardSpecVersion.V2
        val warnings = mutableListOf<ImportWarning>()
        val scenarios = manifest["scenarios"] as? JsonArray
        if (scenarios == null || scenarios.isEmpty()) warnings += ImportWarning("missing_scenarios", "manifest.json", "BYAF contains no scenarios")
        else for (entry in scenarios) {
            val scenarioPath = (entry as? JsonPrimitive)?.content ?: continue
            val normalized = try { ZipSupport.normalize(scenarioPath) } catch (_: Exception) { null }
            if (normalized == null || !map.containsKey(normalized)) warnings += ImportWarning("missing_scenario", scenarioPath, "Scenario entry is missing")
            else try { Json.parseToJsonElement(map[normalized]!!.bytes.toString(Charsets.UTF_8)) } catch (_: Exception) { warnings += ImportWarning("corrupt_scenario", normalized, "Scenario is not valid JSON") }
        }
        DomainResult.Ok(DecodedCard(doc, raw, CardContainerFormat.BYAF, version, fileName, warnings, bytes.copyOf(), path))
    } catch (e: SecurityException) { validationError("invalid_zip_security", e.message ?: "invalid ZIP") }
      catch (e: Exception) { validationError("invalid_byaf_manifest", e.message ?: "invalid BYAF manifest") }

    override fun encode(card: DecodedCard, options: CardEncodeOptions): DomainResult<ByteArray> = try {
        val original = card.originalContainer ?: return validationError("byaf_container_missing")
        val path = card.byafPrimaryCharacterPath ?: return validationError("byaf_primary_path_missing")
        val entries = ZipSupport.read(original).map { if (it.path == path) it.copy(bytes = jsonBytes(card)) else it }
        DomainResult.Ok(ZipSupport.write(entries))
    } catch (e: Exception) { validationError("invalid_byaf", e.message ?: "invalid BYAF") }
}
