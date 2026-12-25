package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.member.application.change.DiffEntry
import com.finaxis.platform.member.application.change.IdentifierValues
import com.finaxis.platform.member.application.change.MemberChangeDiff
import com.finaxis.platform.member.application.change.SectionDiff
import com.finaxis.platform.member.application.change.SignatoryDiff
import com.finaxis.platform.member.application.query.MemberChangeNames
import java.util.UUID

private fun <T, R> SectionDiff<T>.toResponse(side: (T) -> R) =
    ChangeSectionResponse(side(before), side(after), changedFields)

/** The values of a change as served. */
internal fun MemberChangeDiff.toResponse(names: MemberChangeNames = MemberChangeNames()) =
    MemberChangeSectionsResponse(
        homeBranch = homeBranch?.let { homeBranchOf(it, names) },
        identity =
            identity?.toResponse { ChangeIdentityResponse(it.name, it.person?.toResponse()) },
        addresses =
            addresses?.toResponse { side ->
                side.map { ChangeAddressResponse(it.values.toResponse(), it.changed) }
            },
        language = language?.toResponse { it },
        identifiers = identifiers?.toResponse { side -> side.map(::identifierOf) },
        relatedParties =
            relatedParties?.toResponse { side ->
                side.map { entry ->
                    val party = entry.values
                    ChangeRelatedPartyResponse(
                        party.kind,
                        party.fullName,
                        party.relationship,
                        party.contact,
                        party.allocationPercent?.toPlainString(),
                        party.dateOfBirth,
                        party.guardianName,
                        party.guardianContact,
                        party.identificationType,
                        party.identificationNumber,
                        entry.changed,
                    )
                }
            },
        employments =
            employments?.toResponse { side ->
                side.map { entry ->
                    val employment = entry.values
                    val employer = names.employers[employment.employerId]
                    ChangeEmploymentResponse(
                        employment.employerId,
                        employer?.code,
                        employer?.name,
                        employment.payrollNumber,
                        employment.fromDate,
                        employment.toDate,
                        entry.changed,
                    )
                }
            },
        signatories = signatories?.toResponse { mandateOf(it, names) },
    )

private fun homeBranchOf(
    section: SectionDiff<UUID>,
    names: MemberChangeNames,
): ChangeHomeBranchResponse {
    val before = names.branches[section.before]
    val after = names.branches[section.after]
    return ChangeHomeBranchResponse(
        section.before,
        section.after,
        section.changedFields,
        before?.code,
        before?.name,
        after?.code,
        after?.name,
    )
}

private fun identifierOf(entry: DiffEntry<IdentifierValues>) =
    ChangeIdentifierResponse(
        entry.values.type,
        entry.values.value,
        entry.values.expiresOn,
        entry.changed,
    )

private fun mandateOf(
    side: SignatoryDiff,
    names: MemberChangeNames,
) = ChangeMandateResponse(
    side.mandateRule,
    side.signatories.map {
        val signatory = names.signatories[it.values.memberId]
        ChangeSignatoryResponse(
            it.values.memberId,
            it.values.role,
            it.changed,
            signatory?.memberNumber,
            signatory?.displayName,
        )
    },
)
