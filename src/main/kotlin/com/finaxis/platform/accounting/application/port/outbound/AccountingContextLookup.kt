package com.finaxis.platform.accounting.application.port.outbound

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.ForbiddenOperationException
import java.util.UUID

/**
 * Narrow read port over the ambient request context.
 *
 * Exactly one accounting adapter implements this, so accounting application services never touch a
 * thread-local directly and stay unit-testable with a plain fake.
 */
interface AccountingContextLookup {
    /**
     * Returns the active organisation, branch and actor, or null when no context is installed - a
     * background worker, a test, or an unauthenticated path.
     */
    fun current(): AccountingContext?

    /**
     * Returns the active context, or raises an invalid-operation failure carrying
     * [com.finaxis.platform.accounting.application.posting.PostingErrorCodes.NO_ACTIVE_CONTEXT].
     */
    fun require(): AccountingContext

    /**
     * Refuses a command whose [actorId] or [organisationId] is not the ambient request's, with
     * [PostingErrorCodes.CONTEXT_MISMATCH] (#364, SEC-06). A command is not a trust boundary: a
     * state-changing accounting service calls this first, before its permission check, so a
     * caller naming another actor or tenant learns nothing.
     *
     * With no ambient context (a background job, an in-process caller with no request) there is
     * nothing to reconcile against and the command's own identity stands; the system-actor and
     * permission checks still apply to it.
     */
    fun reconcile(
        actorId: UUID,
        organisationId: UUID,
    ) {
        val ambient = current() ?: return
        if (ambient.actorId != actorId || ambient.organisationId != organisationId) {
            throw ForbiddenOperationException(
                code = PostingErrorCodes.CONTEXT_MISMATCH,
                safeDetail = "The command's actor or organisation does not match the request.",
            )
        }
    }
}
