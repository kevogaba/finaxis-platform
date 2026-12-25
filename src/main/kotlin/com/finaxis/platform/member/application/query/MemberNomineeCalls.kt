package com.finaxis.platform.member.application.query

import com.finaxis.platform.member.MemberCountryLookup
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberRelatedPartyStore
import com.finaxis.platform.member.application.exit.MemberExit
import com.finaxis.platform.member.domain.MemberExitStatus
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.RelationKind
import com.finaxis.platform.member.domain.nomineeAddress
import com.finaxis.platform.member.domain.nomineeContact
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The nominees of a completed death exit whom no message can reach (assumption 6 of #547). The
 * caller has already been let read the exit; this only decides whether they see the contact.
 */
@Component
class MemberNomineeCalls(
    private val relatedParties: MemberRelatedPartyStore,
    private val countries: MemberCountryLookup,
    private val guard: MemberPermissionGuard,
) {
    /** Empty for any other exit. */
    fun of(
        actor: MemberActor,
        exit: MemberExit,
        homeBranchId: UUID,
        today: LocalDate?,
    ): List<NomineeToCall> {
        val death =
            exit.kind == MemberExitKind.DECEASED && exit.status == MemberExitStatus.COMPLETED
        return today?.takeIf { death }?.let { unreachable(actor, exit, homeBranchId, it) }.orEmpty()
    }

    private fun unreachable(
        actor: MemberActor,
        exit: MemberExit,
        homeBranchId: UUID,
        today: LocalDate,
    ): List<NomineeToCall> {
        val country = countries.countryCode(actor.organisationId)
        val nominees =
            relatedParties
                .current(actor.organisationId, exit.memberId)
                .filter { it.party.kind == RelationKind.NOMINEE }
                .filter { nomineeAddress(it.party, today, country).unreachable }
        val follower =
            nominees.isNotEmpty() &&
                guard
                    .branchVisibility(
                        actor.actorId,
                        actor.organisationId,
                        MemberPermissions.EXIT_APPROVE,
                    ).let { it.restriction?.contains(homeBranchId) ?: true }
        return nominees.map {
            NomineeToCall(
                it.id,
                it.party.fullName,
                nomineeContact(it.party, today).takeIf { follower },
            )
        }
    }
}
