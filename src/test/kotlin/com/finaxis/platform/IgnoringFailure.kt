package com.finaxis.platform

/**
 * Runs [block] and discards its result and any exception it throws.
 *
 * The one place a test swallows a failure on purpose: best-effort cleanup that must not mask the
 * test's own outcome, or a call driven down its failure path only to observe a side effect.
 * Anything that should be asserted uses `assertThrows` instead.
 */
fun ignoringFailure(block: () -> Any?) {
    runCatching(block).onFailure { }
}
