package com.finaxis.platform.member.application.change

import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.domain.RelatedParty
import com.finaxis.platform.member.domain.maskAllButTail
import java.util.UUID

/** One section as it is shown: both sides, and the names of what differs. */
data class SectionDiff<T>(
    val before: T,
    val after: T,
    /**
     * The fields that differ, where a section has named ones: `first_name`, `physical.line1`,
     * `national_id.value`, `mandate_rule`. A list entry also says so itself.
     */
    val changedFields: List<String> = emptyList(),
)

/** A list entry; [changed] when the other side holds no equal one. */
data class DiffEntry<T>(
    val values: T,
    val changed: Boolean,
)

/** The mandate as it is shown. */
data class SignatoryDiff(
    val mandateRule: MandateRule?,
    val signatories: List<DiffEntry<SignatoryValue>>,
)

/** A payload as it is shown: what differs is found on the whole values, then they are masked. */
data class MemberChangeDiff(
    val homeBranch: SectionDiff<UUID>?,
    val identity: SectionDiff<IdentityValues>?,
    val addresses: SectionDiff<List<DiffEntry<MemberAddress>>>?,
    val language: SectionDiff<String>?,
    val identifiers: SectionDiff<List<DiffEntry<IdentifierValues>>>?,
    val relatedParties: SectionDiff<List<DiffEntry<RelatedParty>>>?,
    val employments: SectionDiff<List<DiffEntry<EmploymentValues>>>?,
    val signatories: SectionDiff<SignatoryDiff>?,
) {
    override fun toString(): String = "MemberChangeDiff([redacted])"
}

/**
 * What one side of a change hides: [own] is the member's identifier values and payroll numbers,
 * [relatives] the contacts and identification numbers of related parties.
 */
data class ChangeMask(
    val own: Boolean,
    val relatives: Boolean,
) {
    /** The two usual masks. */
    companion object {
        /** Everything sensitive hidden. */
        val ALL = ChangeMask(own = true, relatives = true)

        /** Nothing hidden: the proposer reading the new entries they stated. */
        val NONE = ChangeMask(own = false, relatives = false)
    }
}

/** This payload as shown, with [beforeMask] on the old side and [afterMask] on the new. */
fun MemberChangePayload.diff(
    beforeMask: ChangeMask,
    afterMask: ChangeMask,
): MemberChangeDiff {
    fun side(old: Boolean) = if (old) beforeMask else afterMask
    return MemberChangeDiff(
        homeBranch =
            homeBranch?.let { SectionDiff(it.before, it.after, listOf("home_branch_id")) },
        identity = identity?.let(::identityDiff),
        addresses = addresses?.let(::addressDiff),
        language = language?.let { SectionDiff(it.before, it.after, listOf("preferred_language")) },
        identifiers =
            identifiers?.let {
                listDiff(it, keyed(it.before, it.after, ::identifierFields)) { value, old ->
                    value.masked(side(old))
                }
            },
        relatedParties =
            relatedParties?.let { change ->
                val held = change.before.flatMap(RelatedParty::hiddenValues).toSet()
                listDiff(change) { party, old -> party.masked(side(old), held) }
            },
        employments =
            employments?.let { change ->
                // What the old side hides stays hidden where it is kept; an export hides none.
                val held =
                    if (beforeMask.own) {
                        change.before.mapNotNull(EmploymentValues::payrollNumber).toSet()
                    } else {
                        emptySet()
                    }
                listDiff(change) { employment, old -> employment.masked(side(old), held) }
            },
        signatories = signatories?.let(::signatoryDiff),
    )
}

private fun identityDiff(change: SectionChange<IdentityValues>) =
    SectionDiff(
        change.before,
        change.after,
        differing(identityFields(change.before), identityFields(change.after)),
    )

private fun addressDiff(change: SectionChange<List<MemberAddress>>) =
    listDiff(change, keyed(change.before, change.after, ::addressFields)) { value, _ -> value }

/**
 * A changed entry may hold a value kept from the record, which its proposer sees masked there: one
 * the record already [held] stays masked for them here.
 */
private fun RelatedParty.masked(
    mask: ChangeMask,
    held: Set<String>,
): RelatedParty {
    val hidden = masked()
    if (mask.relatives) return hidden
    return copy(
        contact = if (contact in held) hidden.contact else contact,
        guardianContact = if (guardianContact in held) hidden.guardianContact else guardianContact,
        identificationNumber =
            if (identificationNumber in held) hidden.identificationNumber else identificationNumber,
    )
}

private fun RelatedParty.hiddenValues() =
    listOfNotNull(contact, guardianContact, identificationNumber)

private fun IdentifierValues.masked(mask: ChangeMask) =
    if (mask.own) copy(value = type.mask(value)) else this

private fun EmploymentValues.masked(
    mask: ChangeMask,
    held: Set<String>,
) = if (mask.own || payrollNumber in held) {
    copy(payrollNumber = payrollNumber?.let(::maskAllButTail))
} else {
    this
}

/** Changed entries are found on the whole values, so two that mask alike still differ. */
private fun <T> listDiff(
    change: SectionChange<List<T>>,
    changedFields: List<String> = emptyList(),
    show: (T, Boolean) -> T,
): SectionDiff<List<DiffEntry<T>>> =
    SectionDiff(
        entries(change.before, change.after).map { DiffEntry(show(it.values, true), it.changed) },
        entries(change.after, change.before).map {
            // An entry that stays may have been kept by its id: its proposer never saw it whole.
            DiffEntry(show(it.values, !it.changed), it.changed)
        },
        changedFields,
    )

/** Matched one for one, so a second identical entry counts as new. */
private fun <T> entries(
    side: List<T>,
    other: List<T>,
): List<DiffEntry<T>> {
    val unmatched = other.toMutableList()
    return side.map { DiffEntry(it, !unmatched.remove(it)) }
}

private fun signatoryDiff(change: SectionChange<SignatoryValues>): SectionDiff<SignatoryDiff> {
    val before = change.before
    val after = change.after
    return SectionDiff(
        SignatoryDiff(before.mandateRule, entries(before.signatories, after.signatories)),
        SignatoryDiff(after.mandateRule, entries(after.signatories, before.signatories)),
        listOfNotNull("mandate_rule".takeIf { before.mandateRule != after.mandateRule }),
    )
}
