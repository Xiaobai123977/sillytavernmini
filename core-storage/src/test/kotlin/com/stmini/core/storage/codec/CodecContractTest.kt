package com.stmini.core.storage.codec

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.DomainResult
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.io.ByteArrayOutputStream

class CodecContractTest {
    private val v2 = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"N","description":"d","personality":"p","scenario":"s","first_mes":"f","mes_example":"m","creator_notes":"","system_prompt":"","post_history_instructions":"","alternate_greetings":[],"tags":[],"creator":"","character_version":"1","extensions":{}}}""".toByteArray()
    @Test fun validatorMatchesV1V2V3Rules() {
        assertEquals(com.stmini.core.model.CardSpecVersion.V2, CardValidator.validate(com.stmini.core.model.RawJsonDocument.fromJsonString(v2.toString(Charsets.UTF_8))).version)
        assertEquals(com.stmini.core.model.CardSpecVersion.V1, CardValidator.validate(com.stmini.core.model.RawJsonDocument.fromJsonString("{\"name\":1,\"description\":null,\"personality\":true,\"scenario\":[],\"first_mes\":{},\"mes_example\":\"\"}")).version)
        assertEquals(com.stmini.core.model.CardSpecVersion.V3, CardValidator.validate(com.stmini.core.model.RawJsonDocument.fromJsonString("{\"spec\":\"chara_card_v3\",\"spec_version\":\"3.1\",\"data\":{}}")).version)
    }
    @Test fun jsonPreservesOriginalBytes() {
        val decoded = JsonCardCodec().decode(v2, "x.json") as DomainResult.Ok
        val encoded = JsonCardCodec().encode(decoded.value) as DomainResult.Ok
        assertArrayEquals(v2, encoded.value)
    }
    @Test fun charxKeepsUnknownPayloads() {
        val archive = zip("card.json" to v2, "assets/a.bin" to byteArrayOf(1, 2, 3), "unknown.dat" to byteArrayOf(9))
        val decoded = CharxCardCodec().decode(archive, "x.charx") as DomainResult.Ok
        val out = CharxCardCodec().encode(decoded.value) as DomainResult.Ok
        val entries = ZipSupport.read(out.value)
        assertArrayEquals(byteArrayOf(1, 2, 3), entries.first { it.path == "assets/a.bin" }.bytes)
        assertArrayEquals(byteArrayOf(9), entries.first { it.path == "unknown.dat" }.bytes)
    }
    @Test fun zipTraversalIsRejected() {
        assertTrue((CharxCardCodec().decode(zip("../card.json" to v2), "x.charx") as DomainResult.Err).error.code == "invalid_zip_security")
    }
    @Test fun facadeDetectsJsonByFilename() {
        val result = CardCodecFacade().decode(v2, "character.json")
        assertTrue(result is DomainResult.Ok)
        assertEquals(CardContainerFormat.JSON, (result as DomainResult.Ok).value.format)
    }
    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray { val out = ByteArrayOutputStream(); ZipOutputStream(out).use { z -> files.forEach { (name, bytes) -> z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() } }; return out.toByteArray() }
    private fun duplicateZip(name: String, bytes: ByteArray): ByteArray = zip(name to bytes, name to bytes)
}
