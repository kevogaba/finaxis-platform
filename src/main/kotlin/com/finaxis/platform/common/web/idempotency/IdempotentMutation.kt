package com.finaxis.platform.common.web.idempotency

/** Durable replay strategy for one mutation endpoint. */
enum class IdempotencyReplayMode {
    EXACT_RESPONSE,
    REISSUE_CONTEXT_TOKEN,
}

/** Explicit server-owned namespace used when reserving an idempotency key. */
enum class IdempotencyScopeKind {
    TENANT,
    PLATFORM,
    ORGANISATION_SELECTION,
}

/**
 * The transaction an idempotent mutation, its idempotency record and its effects commit in.
 *
 * [DEFAULT] is [IdempotencyExecutor.execute]'s own `@Transactional`, at the database default
 * isolation. [SERIALIZABLE] is for a route whose service refuses to run below `SERIALIZABLE` or
 * `REPEATABLE READ` and must therefore own its transaction (an accounting posting, reversal,
 * manual-journal approval or reconciliation run): the transaction is opened by the
 * [IdempotencyTransactionBoundary] registered for that mode, which retries a serialization failure
 * by re-running the whole attempt, and the executor joins it. See ADR 0025 (amendment #358).
 */
enum class IdempotencyTransactionMode {
    DEFAULT,
    SERIALIZABLE,
}

/** Marks an HTTP mutation as governed by the durable idempotency interceptor. */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.ANNOTATION_CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class IdempotentMutation(
    val scope: IdempotencyScopeKind,
    val replayMode: IdempotencyReplayMode = IdempotencyReplayMode.EXACT_RESPONSE,
    val transaction: IdempotencyTransactionMode = IdempotencyTransactionMode.DEFAULT,
)
