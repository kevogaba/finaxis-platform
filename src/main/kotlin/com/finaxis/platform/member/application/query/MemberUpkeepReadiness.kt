package com.finaxis.platform.member.application.query

import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberApplicationRequirements
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberSignatoryStore
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.change.MemberChangeDrift
import com.finaxis.platform.member.application.change.MemberChangePayload
import com.finaxis.platform.member.application.change.MemberRevisionStore
import com.finaxis.platform.member.application.change.SectionChange
import com.finaxis.platform.member.application.change.SignatoryValues
import com.finaxis.platform.member.application.change.addedIdentifiers
import com.finaxis.platform.member.application.change.evidenceProblems
import com.finaxis.platform.member.application.change.personalSectionProblems
import com.finaxis.platform.member.application.change.requiredNumberProblems
import com.finaxis.platform.member.application.change.toProve
import com.finaxis.platform.member.application.relatedPartyProblems
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.ApplicationRequirement
import com.finaxis.platform.member.domain.CHANGEABLE_STATUSES
import com.finaxis.platform.member.domain.HeldIdentifier
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.PartyShare
import com.finaxis.platform.member.domain.REVIEWABLE_STATUSES
import com.finaxis.platform.member.domain.VerificationStatus
import com.finaxis.platform.member.domain.countsTowardsMandate
import com.finaxis.platform.member.domain.expiredIdentifierProblems
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.time.LocalDate

/**
 * What keeps a change from being approved, or a review from being completed: the [requirements]
 * not met, and in [blockedBy] the code of everything else that stops it (a value the pack or the
 * organisation lacks, or a state that must change first).
 */
data class UpkeepReadiness(
    val requirements: List<ApplicationProblem>,
    val blockedBy: List<String>,
)

/** Reads whether a pending change could be approved now (MG-23). It locks and writes nothing. */
@Component
class MemberChangeReadiness(
    private val members: MemberStore,
    private val signatories: MemberSignatoryStore,
    private val drift: MemberChangeDrift,
    private val businessDates: MemberBusinessDateLookup,
    private val policy: RegulatoryPolicy,
    private val surroundings: MemberChangeSurroundings,
) {
    /**
     * What [payload], with [files], still needs to be applied to [member], by the rules an
     * approval runs. Judged on the values the change states, so what other members hold, which
     * only an approval finds, is not in the answer.
     */
    fun of(
        member: MemberRecord,
        payload: MemberChangePayload,
        files: List<MemberDocument>,
    ): UpkeepReadiness {
        val blocked = mutableListOf<String>()
        if (member.status !in CHANGEABLE_STATUSES) blocked += MemberErrors.CHANGE_NOT_ALLOWED
        blockable(blocked) { drift.requireUnchanged(member, payload) }
        if (payload == MemberChangePayload() && files.isEmpty()) {
            blocked += MemberErrors.CHANGE_EMPTY
        }
        val around = surroundings.problems(member, payload, files, blocked)
        val today = businessDates.currentBusinessDate(member.organisationId)
        if (today == null) blocked += MemberErrors.BUSINESS_DATE_MISSING
        val dated = today?.let { datedProblems(member, payload, files, it, blocked) }.orEmpty()
        val parties =
            payload.relatedParties
                ?.let { change ->
                    val shares = change.after.map { PartyShare(it.kind, it.allocationPercent) }
                    relatedPartyProblems(member.memberType, shares)
                }.orEmpty()
        val signing = payload.signatories?.let { signatoryProblems(member, it) }.orEmpty()
        val requirements = around + dated + parties + signing
        return UpkeepReadiness(requirements.distinct(), blocked.distinct())
    }

    private fun datedProblems(
        member: MemberRecord,
        payload: MemberChangePayload,
        files: List<MemberDocument>,
        today: LocalDate,
        blocked: MutableList<String>,
    ): List<ApplicationProblem> {
        val personal =
            if (member.memberType == MemberType.INDIVIDUAL) {
                val identity = payload.identity
                val addresses = payload.addresses?.after ?: member.addresses.map { it.address }
                val person = if (identity == null) member.person else identity.after.person
                personalSectionProblems(payload, person, addresses, today)
            } else {
                emptyList()
            }
        return evidenceProblems(payload.toProve(), files, today) + personal +
            numberProblems(member, payload, today, blocked)
    }

    private fun numberProblems(
        member: MemberRecord,
        payload: MemberChangePayload,
        today: LocalDate,
        blocked: MutableList<String>,
    ): List<ApplicationProblem> {
        val change = payload.identifiers ?: return emptyList()
        val added = payload.addedIdentifiers().map { HeldIdentifier(it.type, it.expiresOn) }
        val held = change.after.map { HeldIdentifier(it.type, it.expiresOn) }
        val missing =
            blockable(blocked) {
                requiredNumberProblems(member.memberType, held) {
                    policy.forTenant(member.organisationId, today)
                }
            }
        return expiredIdentifierProblems(added, today) + missing.orEmpty()
    }

    /** As an approval counts them: a signatory added is `ACTIVE`, and enough still sign. */
    private fun signatoryProblems(
        member: MemberRecord,
        change: SectionChange<SignatoryValues>,
    ): List<ApplicationProblem> {
        val rule =
            change.after.mandateRule
                ?: return listOf(ApplicationProblem(ApplicationRequirement.MANDATE_RULE))
        val organisationId = member.organisationId
        val known =
            signatories
                .current(organisationId, member.id)
                .associate { it.signatoryMemberId to it.status }
        val added = change.after.signatories - change.before.signatories.toSet()
        val statuses =
            change.after.signatories.associate { signatory ->
                val id = signatory.memberId
                id to (known[id] ?: members.findSummary(organisationId, id, null)?.status)
            }
        return listOfNotNull(
            ApplicationRequirement.SIGNATORIES_ACTIVE.takeIf {
                added.any { signatory -> statuses[signatory.memberId] != MemberStatus.ACTIVE }
            },
            ApplicationRequirement.SIGNATORIES_SUFFICIENT.takeIf {
                statuses.values.count { status -> status?.countsTowardsMandate == true } <
                    rule.requiredSignatories(member.memberType)
            },
        ).map(::ApplicationProblem)
    }
}

/** Reads whether a member's open KYC review could be done now (MG-23). It locks nothing. */
@Component
class KycReviewReadiness(
    private val requirements: MemberApplicationRequirements,
    private val identifiers: MemberIdentifierStore,
    private val revisions: MemberRevisionStore,
    private val businessDates: MemberBusinessDateLookup,
    private val policy: RegulatoryPolicy,
) {
    /**
     * What a review of [member] still needs, by the checks its submission and approval run. A
     * number of an imported member that is not verified stops the approval only.
     */
    fun of(member: MemberRecord): UpkeepReadiness {
        val blocked = mutableListOf<String>()
        if (member.status !in REVIEWABLE_STATUSES) blocked += MemberErrors.KYC_REVIEW_NOT_ALLOWED
        if (revisions.pendingId(member.organisationId, member.id) != null) {
            blocked += MemberErrors.CHANGE_PENDING
        }
        if (member.importBatchId != null && hasUnverifiedNumber(member)) {
            blocked += MemberErrors.IDENTIFIER_NOT_VERIFIED
        }
        val today = businessDates.currentBusinessDate(member.organisationId)
        if (today == null) blocked += MemberErrors.BUSINESS_DATE_MISSING
        val pack =
            today?.let { blockable(blocked) { policy.forTenant(member.organisationId, it) } }
        val found =
            if (today == null || pack == null) {
                emptyList()
            } else {
                requirements
                    .refreshChecks(member, today, pack)
                    .flatMap { check -> blockable(blocked) { check() }.orEmpty() }
            }
        return UpkeepReadiness(found.distinct(), blocked.distinct())
    }

    private fun hasUnverifiedNumber(member: MemberRecord): Boolean =
        identifiers.currentIndexes(member.organisationId, member.id).any {
            it.type.verifiable && it.verificationStatus != VerificationStatus.VERIFIED
        }
}
