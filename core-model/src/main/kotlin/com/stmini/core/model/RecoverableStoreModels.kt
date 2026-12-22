package com.stmini.core.model

enum class BlobCommitState { PENDING, COMMITTED, ORPHANED }
data class BlobOperationRecord(val operationId: String, val sha256: String, val version: Long, val state: BlobCommitState, val createdAtEpochMs: Long)
data class RecoverySummary(val committedCount: Int, val orphanedCount: Int, val pendingCount: Int)
