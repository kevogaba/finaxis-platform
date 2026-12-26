package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.member.application.ApplicationDecision
import com.finaxis.platform.member.application.ApplicationSecondPerson
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberImporterExclusion
import com.finaxis.platform.member.application.MemberRecord
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Who may approve a change that adds a number a document proves, since approving it verifies it.
 * Two rules, each with its own switch: the proposer only with the identity-verification switch off
 * too (#550), and an importer of the member only with the import-verification switch off.
 */
@Component
class MemberChangeVerifierRule(
    private val identity: ApplicationSecondPerson,
    private val importers: MemberImporterExclusion,
) {
    /**
     * Whether [actorId] verifies what their own import brought in, which only a switched-off
     * tenant allows. A refusal runs [deny], which records it, then throws. [ownChange] says the
     * approver proposed it. Call inside the act's write transaction.
     */
    fun requireMayVerify(
        actorId: UUID,
        member: MemberRecord,
        ownChange: Boolean,
        deny: () -> Unit,
    ): Boolean {
        if (ownChange &&
            identity.requiredBy(member.organisationId, ApplicationDecision.IDENTITY)
        ) {
            deny()
            throw ForbiddenOperationException(
                code = MemberErrors.VERIFIER_IS_MAKER,
                safeDetail =
                    "Approving verifies the numbers you proposed, which needs a second person.",
            )
        }
        return importers.requireNotImporter(actorId, member, deny)
    }
}
