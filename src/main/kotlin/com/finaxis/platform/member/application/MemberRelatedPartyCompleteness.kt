package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.domain.submissionViolation
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * What submission asks of a member's related parties (ADR 0062 W2): an individual names a next of
 * kin, and nominees, when any, total exactly 100.00. The call joins the transition's transaction,
 * under the member row's lock. The first caller is #543.
 */
@Component
class MemberRelatedPartyCompleteness(
    private val parties: MemberRelatedPartyStore,
) {
    /**
     * Refuses unless the related parties of [member] allow its submission.
     *
     * @throws InvalidOperationException `member.next_of_kin_required` or
     *   `member.allocation_incomplete`
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requireComplete(member: MemberRecord) {
        submissionViolation(
            member.memberType,
            parties.currentShares(member.organisationId, member.id),
        )?.let { throw refusalOf(it) }
    }
}
