package com.finaxis.platform.architecture.fixtures.callercontext.adapter.inbound

import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import java.util.UUID

/**
 * Non-compliant: an inbound adapter that builds an accounting command from whatever actor and
 * tenant its own caller names. `AccountingCallerContextRuleTests` must refuse it.
 */
class BuildsCommandFromItsCaller {
    /** Builds the command from caller-supplied identity. */
    fun approve(
        organisationId: UUID,
        accountId: UUID,
        actorId: UUID,
    ) = GlAccountTransitionCommand(organisationId, accountId, actorId)
}

/** Compliant: the actor and tenant come from the ambient request context. */
class BuildsCommandFromTheAmbientContext(
    private val contexts: AccountingContextLookup,
) {
    /** Builds the command from the request's own identity. */
    fun approve(accountId: UUID): GlAccountTransitionCommand {
        val context = contexts.require()
        return GlAccountTransitionCommand(context.organisationId, accountId, context.actorId)
    }
}
