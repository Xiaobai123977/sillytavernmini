package com.stmini.core.model

/** AI 世界书推荐动作：新增条目或修订既有条目。 */
enum class WiRecommendAction { ADD, UPDATE }

data class WiEntryDraft(
    val uid: Int? = null,
    val comment: String = "",
    val keys: List<String> = emptyList(),
    val secondaryKeys: List<String> = emptyList(),
    val content: String = "",
    val constant: Boolean = false,
    val selective: Boolean = false,
    val position: Int = 0,
    val order: Int = 100,
    val enabled: Boolean = true,
)

data class WiEntryDiffField(
    val fieldLabel: String,
    val beforeValue: String,
    val afterValue: String,
)

data class WiRecommendationCard(
    val id: String,
    val action: WiRecommendAction,
    val targetUid: Int?,
    val rationale: String,
    val proposed: WiEntryDraft,
    val existingSnapshot: WiEntryDraft?,
    val diffs: List<WiEntryDiffField>,
    val selected: Boolean = true,
)

data class WiRecommendRequest(
    val worldbookId: String,
    val worldbookName: String,
    val rawWorldbookJson: String,
    val storyExcerpt: String,
    val userFocus: String = "",
    val maxSuggestions: Int = 6,
)

data class WiRevisionTurn(
    val role: String,
    val message: String,
    val timestampEpochMs: Long,
)

data class WiRevisionSession(
    val card: WiRecommendationCard,
    val history: List<WiRevisionTurn> = emptyList(),
)

data class WiApplyResult(
    val updatedWorldbookJson: String,
    val addedCount: Int,
    val updatedCount: Int,
    val appliedUids: List<Int>,
)
