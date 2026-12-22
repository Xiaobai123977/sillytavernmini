package com.stmini.core.model

import java.util.Collections

enum class LlmErrorCode {
    UNCONFIGURED, MISSING_POOL_ENTRY, MISSING_API_KEY,
    UNSUPPORTED_WIRE_MODE, AUTH_FAILED, RATE_LIMITED,
    SERVER_ERROR, TIMEOUT, DNS_FAILED, TLS_FAILED, PROXY_FAILED,
    PROTOCOL_ERROR, INVALID_RESPONSE_FORMAT, INCOMPLETE_STREAM,
    CONTEXT_LENGTH_EXCEEDED, BAD_REQUEST, PROVIDER_ERROR, CANCELLED
}

sealed interface DomainError {
    val code: String
    val message: String
    val userHint: String? get() = null

    data class NotFound(val kind: String, val id: String, override val message: String) : DomainError {
        override val code = "not_found"
    }

    class Conflict private constructor(val kind: String, val id: String, val fields: Set<String>, override val message: String) : DomainError {
        override val code = "conflict"
        companion object {
            fun of(kind: String, id: String, fields: Set<String>, message: String) =
                Conflict(kind, id, Collections.unmodifiableSet(LinkedHashSet(fields)), message)
        }
    }

    data class Validation(override val code: String, override val message: String) : DomainError
    data class IntegrityFailed(override val code: String, override val message: String) : DomainError
    data class AuthOrConfig(override val code: String, override val message: String, override val userHint: String? = null) : DomainError
    data class LlmFailure(
        val llmCode: LlmErrorCode,
        val httpStatus: Int? = null,
        val retryable: Boolean,
        val allowCredentialFailover: Boolean,
        override val message: String,
        override val userHint: String? = null,
    ) : DomainError {
        override val code: String get() = llmCode.name.lowercase()
    }
    data class Cancelled(override val message: String = "Cancelled") : DomainError {
        override val code = "cancelled"
    }
}

sealed interface DomainResult<out T> {
    data class Ok<T>(val value: T) : DomainResult<T>
    data class Err(val error: DomainError) : DomainResult<Nothing>
}

/** Ordering uses updatedAtEpochMs DESC and id ASC. The cursor is opaque URL-safe Base64. */
data class PageRequest(val limit: Int = 50, val cursor: String? = null) {
    init { require(limit in 1..200) }
}

class PageResult<T> private constructor(val items: List<T>, val nextCursor: String?, val totalCount: Int) {
    companion object {
        fun <T> of(items: List<T>, nextCursor: String?, totalCount: Int) = PageResult(freezeList(items), nextCursor, totalCount)
    }
}

sealed interface OptionalField<out T> {
    data object Unset : OptionalField<Nothing>

    class Explicit<T> private constructor(val value: T) : OptionalField<T> {
        companion object {
            fun ofString(v: String): Explicit<String> = Explicit(v)
            fun ofNullableString(v: String?): Explicit<String?> = Explicit(v)
            fun ofNullablePersonaId(v: PersonaId?): Explicit<PersonaId?> = Explicit(v)
            fun ofWorldbookIdList(items: List<WorldbookId>): Explicit<List<WorldbookId>> = ofList(items)
            fun <E> ofList(items: List<E>): Explicit<List<E>> = Explicit(freezeList(items))
        }
    }
}
