package com.finaxis.platform.member.application

import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberMandate
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.MemberStandingContributor
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.StandingReason
import com.finaxis.platform.member.application.kyc.KycReviewStore
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.evidencesIdentity
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * [MemberStandings] over the register. Everything is computed as it is read, on the business date,
 * so no job has to run for an expiry to show. A date is expired the day after it.
 */
@Component
@Suppress("LongParameterList") // One store for each thing standing is computed from.
class MemberStandingReader(
    private val members: MemberStore,
    private val signatories: MemberSignatoryStore,
    private val identifiers: MemberIdentifierStore,
    private val documents: MemberDocumentStore,
    private val reviews: KycReviewStore,
    private val businessDates: MemberBusinessDateLookup,
    private val contributors: List<MemberStandingContributor>,
) : MemberStandings {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): MemberStanding? {
        val member = members.findSummary(organisationId, memberId, null) ?: return null
        return standing(
            organisationId,
            member,
            mandateOf(member) { signatories.current(organisationId, member.id) },
            businessDates.currentBusinessDate(organisationId),
        )
    }

    /**
     * Holding the member row freezes its status, identifiers, documents and signatories: every
     * write of those takes the row first. A signatory's own status is their row's, held too.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun lockForAct(
        organisationId: UUID,
        memberId: UUID,
    ): MemberStanding? {
        val member =
            members.findSummary(organisationId, memberId, null, forShare = true)
                ?: return null
        val mandate = mandateOf(member) { signatories.lockCurrent(organisationId, member.id) }
        return standing(
            organisationId,
            member,
            mandate,
            businessDates.lockCurrentBusinessDate(organisationId),
        )
    }

    private fun standing(
        organisationId: UUID,
        member: MemberSummary,
        mandate: MemberMandate?,
        today: LocalDate?,
    ): MemberStanding {
        val status = member.status.standing
        // Null while no review is open; a date is overdue the day after it.
        val reviewDueOn = reviews.openDueOn(organisationId, member.id)
        val kycCurrent =
            today != null &&
                reviewDueOn?.isBefore(today) != true &&
                !anyExpired(organisationId, member.id, today)
        val restrictions =
            buildSet {
                if (status != MemberStandingStatus.ACTIVE) add(StandingReason.NOT_ACTIVE)
                status.reason?.let(::add)
                if (!kycCurrent) add(StandingReason.KYC_EXPIRED)
                if (mandate?.satisfied == false) add(StandingReason.SIGNATORIES_INSUFFICIENT)
                if (today != null && status in STAYING) {
                    contributors.forEach { addAll(it.reasons(organisationId, member.id, today)) }
                }
            }
        return MemberStanding(
            memberId = member.id,
            status = status,
            kycCurrent = kycCurrent,
            kycDueOn = reviewDueOn,
            restrictions = restrictions,
            mandate = mandate,
        )
    }

    private fun anyExpired(
        organisationId: UUID,
        memberId: UUID,
        today: LocalDate,
    ): Boolean =
        identifiers
            .currentIndexes(organisationId, memberId)
            .any { it.expiresOn?.isBefore(today) == true } ||
            documents
                .current(organisationId, memberId)
                .any { it.type.evidencesIdentity && it.expiresOn?.isBefore(today) == true }
}

/** Admitted and not leaving: whom another module's rules still bind. */
private val STAYING =
    setOf(
        MemberStandingStatus.ACTIVE,
        MemberStandingStatus.DORMANT,
        MemberStandingStatus.SUSPENDED,
    )

/** What a product is told of this state: an application's states stay inside the module. */
private val MemberStatus.standing: MemberStandingStatus
    get() =
        when (this) {
            MemberStatus.DRAFT,
            MemberStatus.SUBMITTED,
            MemberStatus.UNDER_REVIEW,
            MemberStatus.APPROVED,
            MemberStatus.REJECTED,
            MemberStatus.WITHDRAWN,
            -> MemberStandingStatus.NOT_ADMITTED

            MemberStatus.ACTIVE -> MemberStandingStatus.ACTIVE

            MemberStatus.DORMANT -> MemberStandingStatus.DORMANT

            MemberStatus.SUSPENDED -> MemberStandingStatus.SUSPENDED

            MemberStatus.EXITING -> MemberStandingStatus.EXITING

            MemberStatus.EXITED -> MemberStandingStatus.EXITED
        }

/** The reason that says more than `NOT_ACTIVE`, when the catalogue has one. */
private val MemberStandingStatus.reason: StandingReason?
    get() =
        when (this) {
            MemberStandingStatus.DORMANT -> StandingReason.DORMANT

            MemberStandingStatus.SUSPENDED -> StandingReason.SUSPENDED

            MemberStandingStatus.EXITING -> StandingReason.EXITING

            MemberStandingStatus.NOT_ADMITTED,
            MemberStandingStatus.ACTIVE,
            MemberStandingStatus.EXITED,
            -> null
        }
