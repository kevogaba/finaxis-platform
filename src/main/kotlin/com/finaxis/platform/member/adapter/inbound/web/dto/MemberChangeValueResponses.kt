package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.member.application.change.DiffEntry
import com.finaxis.platform.member.application.change.IdentifierValues
import com.finaxis.platform.member.application.change.MemberChangeDiff
import com.finaxis.platform.member.application.change.SectionDiff
import com.finaxis.platform.member.application.change.SignatoryDiff

private fun <T, R> SectionDiff<T>.toResponse(side: (T) -> R) =
    ChangeSectionResponse(side(before), side(after), changedFields)

/** The values of a change as served. */
internal fun MemberChangeDiff.toResponse() =
    MemberChangeSectionsResponse(
        homeBranch = homeBranch?.toResponse { it },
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
                    ChangeEmploymentResponse(
                        employment.employerId,
                        employment.payrollNumber,
                        employment.fromDate,
                        employment.toDate,
                        entry.changed,
                    )
                }
            },
        signatories = signatories?.toResponse(::mandateOf),
    )

private fun identifierOf(entry: DiffEntry<IdentifierValues>) =
    ChangeIdentifierResponse(
        entry.values.type,
        entry.values.value,
        entry.values.expiresOn,
        entry.changed,
    )

private fun mandateOf(side: SignatoryDiff) =
    ChangeMandateResponse(
        side.mandateRule,
        side.signatories.map {
            ChangeSignatoryResponse(it.values.memberId, it.values.role, it.changed)
        },
    )
