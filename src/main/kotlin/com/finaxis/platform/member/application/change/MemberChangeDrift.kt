package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import org.springframework.stereotype.Component

/**
 * Whether a member still holds the old values a change was proposed against (ADR 0062 P12). The
 * member's version is not used: a write that touches none of the change's sections does not block
 * it, and one that does is found by its values.
 */
@Component
class MemberChangeDrift(
    private val held: MemberHeldSections,
) {
    /** Refuses `member.change_stale` when any stated section's old values are no longer held. */
    fun requireUnchanged(
        member: MemberRecord,
        payload: MemberChangePayload,
    ) {
        if (!(mainDetailsHeld(member, payload) && recordsHeld(member, payload))) {
            throw ConflictException(
                code = MemberErrors.CHANGE_STALE,
                safeDetail =
                    "The member no longer holds the old values of this change. " +
                        "Withdraw it and propose it again.",
            )
        }
    }

    private fun mainDetailsHeld(
        member: MemberRecord,
        payload: MemberChangePayload,
    ): Boolean = identityHeld(member, payload) && placeHeld(member, payload)

    private fun identityHeld(
        member: MemberRecord,
        payload: MemberChangePayload,
    ): Boolean {
        val entity = member.memberType != MemberType.INDIVIDUAL
        val identity = IdentityValues(member.displayName.takeIf { entity }, member.person)
        return (payload.identity?.let { it.before == identity } ?: true) &&
            (payload.language?.let { it.before == member.preferredLanguage } ?: true)
    }

    private fun placeHeld(
        member: MemberRecord,
        payload: MemberChangePayload,
    ): Boolean =
        (payload.homeBranch?.let { it.before == member.homeBranchId } ?: true) &&
            (
                payload.addresses?.let {
                    same(it.before, member.addresses.map { held -> held.address })
                } ?: true
            )

    private fun recordsHeld(
        member: MemberRecord,
        payload: MemberChangePayload,
    ): Boolean = identifiersHeld(member, payload) && otherRecordsHeld(member, payload)

    private fun identifiersHeld(
        member: MemberRecord,
        payload: MemberChangePayload,
    ): Boolean {
        val stated = payload.identifiers ?: return true
        val current =
            held.identifiers
                .current(member.organisationId, member.id)
                .map { IdentifierValues(it.type, it.value, it.expiresOn) }
        return same(stated.before, current)
    }

    private fun otherRecordsHeld(
        member: MemberRecord,
        payload: MemberChangePayload,
    ): Boolean {
        val organisationId = member.organisationId
        val parties =
            payload.relatedParties?.let {
                same(
                    it.before,
                    held.relatedParties.current(organisationId, member.id).map { row -> row.party },
                )
            } ?: true
        val employments =
            payload.employments?.let {
                same(
                    it.before,
                    held.employments.current(organisationId, member.id).map { row ->
                        EmploymentValues(
                            row.employerId,
                            row.payrollNumber,
                            row.fromDate,
                            row.toDate,
                        )
                    },
                )
            } ?: true
        return parties && employments && signatoriesHeld(member, payload)
    }

    private fun signatoriesHeld(
        member: MemberRecord,
        payload: MemberChangePayload,
    ): Boolean {
        val stated = payload.signatories ?: return true
        val current =
            held.signatories
                .current(member.organisationId, member.id)
                .map { SignatoryValue(it.signatoryMemberId, it.role) }
        return stated.before.mandateRule == member.mandateRule &&
            same(stated.before.signatories, current)
    }

    /** The same entries, in any order, each as often. */
    private fun <T> same(
        left: List<T>,
        right: List<T>,
    ): Boolean = left.groupingBy { it }.eachCount() == right.groupingBy { it }.eachCount()
}
