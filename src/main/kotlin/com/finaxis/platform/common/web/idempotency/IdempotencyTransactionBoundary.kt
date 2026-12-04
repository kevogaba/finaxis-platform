package com.finaxis.platform.common.web.idempotency

/**
 * SPI: opens, and retries, the transaction an [IdempotentMutation] declaring a non-default
 * [IdempotencyTransactionMode] runs in.
 *
 * Declared here and implemented by the module that owns the isolation requirement (accounting, for
 * [IdempotencyTransactionMode.SERIALIZABLE]), so `common` names no domain module. The call order it
 * produces is the whole point: **boundary (transaction + retry) outermost, then
 * [IdempotencyExecutor.executeInBoundaryTransaction] joining it, then the controller body.** The
 * idempotency record is therefore written in the same transaction as the mutation's effects, and
 * commits or rolls back with them (ADR 0018); and a serialization failure rolls back the
 * attempt's own `IN_PROGRESS` row and advisory lock with everything else, so the retried attempt
 * re-runs from acquisition instead of meeting its own row and answering `409`.
 *
 * An implementation must open a *new* transaction at the isolation its [mode] names (refusing to
 * run inside one already open), retry only by re-invoking [work] from the top in a fresh
 * transaction, and propagate everything else unchanged. [work] is replayable by construction: its
 * only effects are database writes in the transaction this boundary opened.
 */
interface IdempotencyTransactionBoundary {
    /** The [IdempotencyTransactionMode] this boundary serves; at most one boundary per mode. */
    val mode: IdempotencyTransactionMode

    /**
     * The root package of the module that owns this boundary, whose every [IdempotentMutation]
     * must declare [mode]: `IdempotentMutationDeclarationCheck` refuses to start otherwise (#388).
     */
    val modulePackage: String

    /** Runs [work] in a transaction this call opens; [operation] names it in refusals and logs. */
    fun execute(
        operation: String,
        work: () -> IdempotencyResponse,
    ): IdempotencyResponse
}
