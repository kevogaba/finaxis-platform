package com.finaxis.platform.regulatory.adapter.outbound.persistence

import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * Fails fast when no Spring transaction is active, before a locking or row-writing statement runs.
 *
 * A row lock on an autocommit connection is released as soon as its statement returns, so a caller
 * that believes it holds the row until commit holds nothing. This mirrors
 * `accounting.adapter.outbound.persistence.requireActiveTransaction`, which is module-internal and
 * so cannot be shared across the module boundary.
 *
 * @param operation named in the failure message so the caller can tell which contract it broke.
 */
internal fun requireActiveTransaction(operation: String) {
    check(TransactionSynchronizationManager.isActualTransactionActive()) {
        "$operation requires an active transaction; on an autocommit connection the row lock it " +
            "relies on is released before the caller can act on it."
    }
}
