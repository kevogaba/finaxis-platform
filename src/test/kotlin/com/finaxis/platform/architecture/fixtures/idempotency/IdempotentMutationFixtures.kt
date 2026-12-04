package com.finaxis.platform.architecture.fixtures.idempotency

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation

/**
 * Non-compliant: an accounting-style write left on the `DEFAULT` transaction, which runs at the
 * database default isolation. `AccountingIdempotentMutationRuleTests` must refuse it. Not a
 * `@RestController`, so no context ever serves it.
 */
class DefaultTransactionWrite {
    /** Declares no transaction: the bug the rule exists for. */
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    fun post() = Unit
}

/** Compliant: the write declares the `SERIALIZABLE` boundary (ADR 0025). */
class SerializableWrite {
    /** Runs inside the posting boundary. */
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    fun post() = Unit
}
