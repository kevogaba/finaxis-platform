package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.application.MemberEmploymentInput
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberIdentifierInput
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.domain.RelatedParty
import org.springframework.stereotype.Component
import java.util.UUID

private const val MAX_IDENTIFIERS = 6
private const val MAX_PARTIES = 20
private const val MAX_EMPLOYMENTS = 20

/** The current related party [id] as it is to be; a hidden value left out stays as it is held. */
data class AmendedParty(
    val id: UUID,
    val party: RelatedParty,
)

/**
 * The entries a section leaves as they are, by the id its read gives them, so that a proposer who
 * sees a value masked does not have to type it again. Null or empty: the section names none.
 */
data class KeptEntries(
    val identifiers: List<UUID>? = null,
    val relatedParties: List<UUID>? = null,
    val amendedParties: List<AmendedParty>? = null,
    val employments: List<UUID>? = null,
)

/** Puts the entries a proposal keeps beside those it states. */
@Component
class MemberChangeKeptEntries(
    private val held: MemberHeldSections,
) {
    /**
     * [proposal] with each amended, then each kept entry as the locked [member] holds it, after the
     * stated ones, so a refusal still names a stated entry by its own position. An id the member
     * does not currently hold in that section, or named twice, is refused.
     */
    fun resolve(
        member: MemberRecord,
        proposal: MemberChangeProposal,
    ): MemberChangeProposal {
        val kept = proposal.kept
        val organisationId = member.organisationId
        return proposal.copy(
            identifiers =
                combined(
                    proposal.identifiers,
                    kept.identifiers,
                    Section("identifiers", "kept_identifier_ids", MAX_IDENTIFIERS),
                ) {
                    held.identifiers.current(organisationId, member.id).associate {
                        it.id to MemberIdentifierInput(it.type, it.value, it.expiresOn)
                    }
                },
            relatedParties = relatedParties(member, proposal),
            employments =
                combined(
                    proposal.employments,
                    kept.employments,
                    Section("employments", "kept_employment_ids", MAX_EMPLOYMENTS),
                ) {
                    held.employments.current(organisationId, member.id).associate {
                        it.id to
                            MemberEmploymentInput(
                                it.employerId,
                                it.payrollNumber,
                                it.fromDate,
                                it.toDate,
                            )
                    }
                },
        )
    }

    private fun relatedParties(
        member: MemberRecord,
        proposal: MemberChangeProposal,
    ): List<RelatedParty>? {
        val amended = proposal.kept.amendedParties.orEmpty()
        val current by lazy {
            held.relatedParties
                .current(member.organisationId, member.id)
                .associate { it.id to it.party }
        }
        val changed =
            amended.mapIndexed { position, (id, party) ->
                val firstNamed = amended.indexOfFirst { it.id == id } == position
                party.keepingFrom(
                    current[id].takeIf { firstNamed }
                        ?: refuseUnknown("amended_related_parties[$position]"),
                )
            }
        val stated = proposal.relatedParties
        return combined(
            if (changed.isEmpty()) stated else stated.orEmpty() + changed,
            proposal.kept.relatedParties,
            Section("related_parties", "kept_related_party_ids", MAX_PARTIES),
        ) { current - amended.map { it.id }.toSet() }
    }

    private fun <T> combined(
        stated: List<T>?,
        kept: List<UUID>?,
        section: Section,
        current: () -> Map<UUID, T>,
    ): List<T>? {
        val rows = if (kept.isNullOrEmpty()) emptyMap() else current()
        val entries =
            kept.orEmpty().mapIndexed { position, id ->
                rows[id].takeIf { kept.orEmpty().indexOf(id) == position }
                    ?: refuseUnknown("${section.keptField}[$position]")
            }
        val all = if (entries.isEmpty()) stated else stated.orEmpty() + entries
        if (all != null && all.size > section.maximum) {
            refuse(
                MemberErrors.TOO_MANY_ENTRIES,
                "The entries stated and kept are more than the section holds.",
                section.field,
            )
        }
        return all
    }

    private fun refuseUnknown(field: String): Nothing =
        refuse(
            MemberErrors.KEPT_ENTRY_UNKNOWN,
            "An entry to keep or change is not one the member holds, or is named twice.",
            field,
        )

    private fun refuse(
        code: String,
        detail: String,
        field: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail, field = field)

    /** How a request names a section and its kept ids, and the most entries it holds. */
    private data class Section(
        val field: String,
        val keptField: String,
        val maximum: Int,
    )
}

/** This entry with each hidden value it leaves out as [held] has it. */
private fun RelatedParty.keepingFrom(held: RelatedParty) =
    copy(
        contact = contact ?: held.contact,
        guardianContact = guardianContact ?: held.guardianContact.takeIf { guardianName != null },
        identificationNumber =
            identificationNumber
                ?: held.identificationNumber.takeIf {
                    identificationType == held.identificationType
                },
    )
