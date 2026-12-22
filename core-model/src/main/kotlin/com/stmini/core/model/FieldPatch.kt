package com.stmini.core.model

import kotlinx.serialization.json.*

sealed interface PatchExpected {
    data class Absent(val parentMustExist: Boolean = true) : PatchExpected
    class Present private constructor(val element: JsonElement) : PatchExpected {
        companion object { fun of(element: JsonElement) = Present(RawJsonDocument.deepFreeze(element)) }
    }
}
sealed interface PatchValue {
    class Set private constructor(val element: JsonElement) : PatchValue {
        companion object { fun of(element: JsonElement) = Set(RawJsonDocument.deepFreeze(element)) }
    }
    data object Remove : PatchValue
}
class FieldPatchOp private constructor(val path: List<String>, val expected: PatchExpected, val value: PatchValue) {
    companion object { fun of(path: List<String>, expected: PatchExpected, value: PatchValue): FieldPatchOp { require(path.isNotEmpty()); return FieldPatchOp(freezeList(path), expected, value) } }
}
class FieldPatch private constructor(val baseRevision: Long, val ops: List<FieldPatchOp>) {
    companion object {
        fun of(baseRevision: Long, ops: List<FieldPatchOp>): FieldPatch {
            require(ops.indices.none { i -> ops.indices.any { j -> i != j && (ops[i].path == ops[j].path || ops[i].path.size < ops[j].path.size && ops[j].path.take(ops[i].path.size) == ops[i].path) } })
            return FieldPatch(baseRevision, freezeList(ops))
        }
    }
}

data class RevisionedDocument(val revision: Long, val document: RawJsonDocument)
fun FieldPatch.applyTo(current: RevisionedDocument, kind: String = "document", id: String = ""): DomainResult<RevisionedDocument> {
    if (baseRevision > current.revision) return DomainResult.Err(DomainError.Conflict.of(kind, id, setOf("$"), "Base revision is newer than current revision"))
    val conflicts = LinkedHashSet<String>()
    for (op in ops) {
        var node: JsonElement = current.document.root
        var parentMissing = false
        var invalidAncestor = false
        for (key in op.path.dropLast(1)) {
            if (node !is JsonObject) {
                invalidAncestor = true
                break
            }
            val child = node[key]
            if (child == null) {
                parentMissing = true
                break
            }
            node = child
        }
        val parent = node as? JsonObject
        if (parent == null && !parentMissing) invalidAncestor = true
        val actual = parent?.get(op.path.last())
        val conflict = when (val expected = op.expected) {
            is PatchExpected.Absent -> invalidAncestor || (parentMissing && expected.parentMustExist) || (parent != null && actual != null)
            is PatchExpected.Present -> invalidAncestor || parentMissing || parent == null || actual == null || !RawJsonDocument.of(JsonObject(mapOf("v" to actual))).canonicalEquals(RawJsonDocument.of(JsonObject(mapOf("v" to expected.element))))
        }
        if (conflict) conflicts += op.path.joinToString(".")
    }
    if (conflicts.isNotEmpty()) return DomainResult.Err(DomainError.Conflict.of(kind, id, conflicts, "Patch conflict"))
    var document = current.document
    for (op in ops) {
        document = (document.patchAt(op.path, op.value) as DomainResult.Ok).value
    }
    return DomainResult.Ok(RevisionedDocument(current.revision + 1, document))
}
