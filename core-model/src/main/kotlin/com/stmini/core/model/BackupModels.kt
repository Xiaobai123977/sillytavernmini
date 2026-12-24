package com.stmini.core.model

data class BackupExportOptions(
    val includeSecrets: Boolean = false,
)

enum class BackupRestoreMode {
    OVERWRITE,
    MERGE,
}

data class BackupReport(
    val restoredKeys: Int,
    val skippedKeys: Int,
    val blobsCount: Int,
    val restoredConfigs: List<String> = emptyList(),
    val includedSecrets: Boolean = false,
    val warnings: List<String> = emptyList(),
)
