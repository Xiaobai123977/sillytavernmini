package com.stmini.core.storage.repository

import com.stmini.core.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class FieldPatchRepositorySupportTest {
    @Test fun `field patch checks expected field and newer base revision`() {
        val document = RawJsonDocument.fromJsonString("{\"name\":\"before\"}")
        val staleExpected = FieldPatch.of(1, listOf(FieldPatchOp.of(listOf("name"), PatchExpected.Present.of(JsonPrimitive("else")), PatchValue.Set.of(JsonPrimitive("after")))))
        val result = staleExpected.applyTo(RevisionedDocument(4, document), "asset", "id")
        assertTrue(result is DomainResult.Err)
        assertEquals("conflict", (result as DomainResult.Err).error.code)

        val future = FieldPatch.of(5, emptyList())
        val futureResult = future.applyTo(RevisionedDocument(4, document), "asset", "id")
        assertTrue(futureResult is DomainResult.Err)
    }

    @Test fun `malformed opaque cursor returns validation error`() {
        val result = paginate(listOf("x"), PageRequest(1, "bad")) { PageKey(1, it) }
        assertTrue(result is DomainResult.Err)
        assertEquals("invalid_cursor", (result as DomainResult.Err).error.code)
    }
}
