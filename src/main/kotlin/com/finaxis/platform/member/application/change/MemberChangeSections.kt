package com.finaxis.platform.member.application.change

import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberDetails
import com.finaxis.platform.member.application.MemberDraft
import com.finaxis.platform.member.application.MemberDraftRules
import com.finaxis.platform.member.application.MemberEmploymentApplier
import com.finaxis.platform.member.application.MemberEmploymentStore
import com.finaxis.platform.member.application.MemberIdentifierApplier
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberRelatedPartyApplier
import com.finaxis.platform.member.application.MemberRelatedPartyStore
import com.finaxis.platform.member.application.MemberSignatoryApplier
import com.finaxis.platform.member.application.MemberSignatoryInput
import com.finaxis.platform.member.application.MemberSignatoryStore
import org.springframework.stereotype.Component

/** The appliers a change shares with the draft, each asked only for its plan. */
@Component
class MemberSectionPlanners(
    val identifiers: MemberIdentifierApplier,
    val relatedParties: MemberRelatedPartyApplier,
    val employments: MemberEmploymentApplier,
    val signatories: MemberSignatoryApplier,
)

/** What an admitted member holds now, opened, for the old side of a change. */
@Component
class MemberHeldSections(
    val identifiers: MemberIdentifierStore,
    val relatedParties: MemberRelatedPartyStore,
    val employments: MemberEmploymentStore,
    val signatories: MemberSignatoryStore,
)

/** The values of a proposal, and whether any section states what the member already holds. */
data class ProposedChange(
    val payload: MemberChangePayload,
    val unchanged: Boolean,
)

/** Where a change request holds its signatories: inside its `signatories` section. */
internal const val SIGNATORY_PATH = "signatories.signatories"

/** Collects the equality verdicts of the sections, which are answered only when all are built. */
private class Comparison {
    var unchanged = false
        private set

    fun note(same: Boolean) {
        unchanged = unchanged || same
    }
}

/**
 * Turns a proposal into the old and new values of each section, holding each section to the rules
 * a draft is held to (shape only: nothing is written, and whether another member holds a value is
 * decided at approval). A section equal to what the member holds is only reported, after every
 * section passed its rules: a refusal of a later section must not reveal that an earlier one
 * matched a value the caller sees masked.
 */
@Component
class MemberChangeSections(
    private val rules: MemberDraftRules,
    private val planners: MemberSectionPlanners,
    private val held: MemberHeldSections,
    private val kept: MemberChangeKeptEntries,
) {
    /** The values of [stated], and of the entries it keeps, against the locked [member]. */
    fun payload(
        member: MemberRecord,
        stated: MemberChangeProposal,
    ): ProposedChange {
        val proposal = kept.resolve(member, stated)
        val details = detailsOf(member, proposal)
        val compared = Comparison()
        val payload =
            MemberChangePayload(
                homeBranch =
                    proposal.homeBranchId?.let {
                        compared.changed(member.homeBranchId, checkNotNull(details).homeBranchId)
                    },
                identity =
                    proposal.identity?.let { identity(member, checkNotNull(details), compared) },
                addresses =
                    proposal.addresses?.let { addresses(member, checkNotNull(details), compared) },
                language =
                    proposal.preferredLanguage?.let {
                        compared.changed(
                            member.preferredLanguage,
                            checkNotNull(details).preferredLanguage,
                        )
                    },
                identifiers =
                    proposal.identifiers?.let { identifiers(member, proposal, compared) },
                relatedParties =
                    proposal.relatedParties?.let { relatedParties(member, proposal, compared) },
                employments =
                    proposal.employments?.let { employments(member, proposal, compared) },
                signatories = proposal.signatories?.let { signatories(member, it, compared) },
            )
        return ProposedChange(payload, compared.unchanged)
    }

    /** The register entry with the proposed main details, or null when none is proposed. */
    private fun detailsOf(
        member: MemberRecord,
        proposal: MemberChangeProposal,
    ): MemberDetails? {
        val identity = proposal.identity
        val stated =
            listOf(
                proposal.homeBranchId,
                identity,
                proposal.addresses,
                proposal.preferredLanguage,
            ).any { it != null }
        if (!stated) return null
        val entityName = member.displayName.takeIf { member.memberType != MemberType.INDIVIDUAL }
        return rules.detailsOf(
            member.organisationId,
            member.memberType,
            MemberDraft(
                homeBranchId = proposal.homeBranchId ?: member.homeBranchId,
                preferredLanguage = proposal.preferredLanguage ?: member.preferredLanguage,
                person = if (identity != null) identity.person else member.person,
                addresses = proposal.addresses ?: member.addresses.map { it.address },
                name = if (identity != null) identity.name else entityName,
            ),
            heldLanguage = member.preferredLanguage,
        )
    }

    private fun identity(
        member: MemberRecord,
        details: MemberDetails,
        compared: Comparison,
    ): SectionChange<IdentityValues> {
        val entity = member.memberType != MemberType.INDIVIDUAL
        return compared.changed(
            IdentityValues(member.displayName.takeIf { entity }, member.person),
            IdentityValues(details.displayName.takeIf { entity }, details.person),
        )
    }

    private fun addresses(
        member: MemberRecord,
        details: MemberDetails,
        compared: Comparison,
    ) = member.addresses.map { it.address }.let { before ->
        compared.note(before.toSet() == details.addresses.toSet())
        SectionChange(before, details.addresses)
    }

    private fun identifiers(
        member: MemberRecord,
        proposal: MemberChangeProposal,
        compared: Comparison,
    ): SectionChange<List<IdentifierValues>> {
        val plan = planners.identifiers.plan(member, checkNotNull(proposal.identifiers))
        compared.note(plan.ended.isEmpty() && plan.added.isEmpty())
        return SectionChange(
            held.identifiers
                .current(member.organisationId, member.id)
                .map { IdentifierValues(it.type, it.value, it.expiresOn) },
            plan.wanted.map { IdentifierValues(it.type, it.value, it.expiresOn) },
        )
    }

    private fun relatedParties(
        member: MemberRecord,
        proposal: MemberChangeProposal,
        compared: Comparison,
    ) = planners.relatedParties.plan(member, checkNotNull(proposal.relatedParties)).let { plan ->
        compared.note(plan.ended.isEmpty() && plan.added.isEmpty())
        SectionChange(
            held.relatedParties.current(member.organisationId, member.id).map { it.party },
            plan.wanted,
        )
    }

    private fun employments(
        member: MemberRecord,
        proposal: MemberChangeProposal,
        compared: Comparison,
    ): SectionChange<List<EmploymentValues>> {
        val plan = planners.employments.plan(member, checkNotNull(proposal.employments))
        compared.note(plan.ended.isEmpty() && plan.added.isEmpty())
        return SectionChange(
            held.employments
                .current(member.organisationId, member.id)
                .map { EmploymentValues(it.employerId, it.payrollNumber, it.fromDate, it.toDate) },
            plan.wanted.map {
                EmploymentValues(it.employerId, it.payrollNumber, it.fromDate, it.toDate)
            },
        )
    }

    private fun signatories(
        member: MemberRecord,
        stated: SignatoryValues,
        compared: Comparison,
    ): SectionChange<SignatoryValues> {
        val plan =
            planners.signatories.plan(
                member,
                stated.signatories.map { MemberSignatoryInput(it.memberId, it.role) },
                SIGNATORY_PATH,
            )
        compared.note(
            stated.mandateRule == member.mandateRule &&
                plan.ended.isEmpty() &&
                plan.added.isEmpty(),
        )
        return SectionChange(
            SignatoryValues(member.mandateRule, heldSignatories(member)),
            SignatoryValues(
                stated.mandateRule,
                plan.wanted.map { SignatoryValue(it.signatoryMemberId, it.role) },
            ),
        )
    }

    /**
     * The signatories held now, read again once their member rows are locked: an erasure of one
     * of them then commits first, or blanks this change's copy of their role after it commits.
     */
    private fun heldSignatories(member: MemberRecord): List<SignatoryValue> {
        val ids =
            held.signatories
                .current(member.organisationId, member.id)
                .map { it.signatoryMemberId }
        held.signatories.lockEligible(member.organisationId, ids)
        return held.signatories
            .current(member.organisationId, member.id)
            .map { SignatoryValue(it.signatoryMemberId, it.role) }
    }

    private fun <T> Comparison.changed(
        before: T,
        after: T,
    ): SectionChange<T> {
        note(before == after)
        return SectionChange(before, after)
    }
}
