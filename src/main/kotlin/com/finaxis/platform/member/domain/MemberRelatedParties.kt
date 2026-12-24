package com.finaxis.platform.member.domain

import com.finaxis.platform.member.MemberType
import java.math.BigDecimal
import java.time.LocalDate

/** How a related party stands to a member (ADR 0062 "Catalogue"). */
enum class RelationKind {
    /** The person to reach about the member. */
    NEXT_OF_KIN,

    /** Receives a share of the member's money on death. */
    NOMINEE,

    /** A person the member provides for. */
    BENEFICIARY,
}

/** The document a related party's identification number is from. */
enum class IdentificationType {
    /** A national identity card. */
    NATIONAL_ID,

    /** A passport. */
    PASSPORT,

    /** A birth certificate. */
    BIRTH_CERTIFICATE,
}

/** A next of kin, nominee or beneficiary. Personal data; the string form is redacted. */
data class RelatedParty(
    val kind: RelationKind,
    val fullName: String,
    val relationship: String,
    val contact: String? = null,
    val allocationPercent: BigDecimal? = null,
    val dateOfBirth: LocalDate? = null,
    val guardianName: String? = null,
    val guardianContact: String? = null,
    val identificationType: IdentificationType? = null,
    val identificationNumber: String? = null,
) {
    /** This party with its contacts and identification number hidden but for the last few. */
    fun masked(): RelatedParty =
        copy(
            contact = contact?.let(::maskAllButTail),
            guardianContact = guardianContact?.let(::maskAllButTail),
            identificationNumber = identificationNumber?.let(::maskAllButTail),
        )

    override fun toString(): String = "RelatedParty(kind=$kind, [redacted])"
}

/** The part of a related party the submission rules read; it carries no personal data. */
data class PartyShare(
    val kind: RelationKind,
    val allocationPercent: BigDecimal?,
)

/** Why a set of related parties is refused. */
enum class RelatedPartyViolation {
    /** A nominee without a contact, a share or a date of birth. */
    NOMINEE_INCOMPLETE,

    /** A share for someone who is not a nominee. */
    ALLOCATION_NOT_ALLOWED,

    /** A share outside 0.01 to 100.00, or with more than two decimals. */
    ALLOCATION_INVALID,

    /** The nominees' shares total more than 100.00. */
    ALLOCATION_EXCEEDED,

    /** A nominee under 18 without a guardian. */
    GUARDIAN_REQUIRED,

    /** A guardian's name without a contact, or the reverse. */
    GUARDIAN_INCOMPLETE,

    /** An identification type without a number, or the reverse. */
    IDENTIFICATION_INCOMPLETE,

    /** An individual with no next of kin, at submission. */
    NEXT_OF_KIN_REQUIRED,

    /** Nominees whose shares do not total 100.00, at submission. */
    ALLOCATION_INCOMPLETE,
}

private val WHOLE_ALLOCATION = BigDecimal("100")
private const val ADULT_AGE = 18L
private const val DECIMALS = 2

/**
 * The first rule the [parties] of a draft break, or `null`. A draft may be saved with no next of
 * kin and with shares below 100.00; [submissionViolations] holds those two. [businessDate] is read
 * only for a nominee without a guardian.
 */
fun relatedPartyViolation(
    parties: List<RelatedParty>,
    businessDate: () -> LocalDate,
): RelatedPartyViolation? =
    parties.firstNotNullOfOrNull { partyViolation(it, businessDate) }
        ?: RelatedPartyViolation.ALLOCATION_EXCEEDED.takeIf {
            totalOf(parties.mapNotNull { party -> party.allocationPercent }) > WHOLE_ALLOCATION
        }

/**
 * Every rule that keeps the application of a [memberType] member from being submitted: an
 * individual names a next of kin, and nominees, when any, total exactly 100.00.
 */
fun submissionViolations(
    memberType: MemberType,
    parties: List<PartyShare>,
): List<RelatedPartyViolation> {
    val nominees = parties.filter { it.kind == RelationKind.NOMINEE }
    return listOfNotNull(
        RelatedPartyViolation.NEXT_OF_KIN_REQUIRED.takeIf {
            memberType == MemberType.INDIVIDUAL &&
                parties.none { party -> party.kind == RelationKind.NEXT_OF_KIN }
        },
        RelatedPartyViolation.ALLOCATION_INCOMPLETE.takeIf {
            nominees.isNotEmpty() &&
                totalOf(nominees.mapNotNull { nominee -> nominee.allocationPercent })
                    .compareTo(WHOLE_ALLOCATION) != 0
        },
    )
}

private fun partyViolation(
    party: RelatedParty,
    businessDate: () -> LocalDate,
): RelatedPartyViolation? =
    allocationViolation(party)
        ?: when {
            (party.guardianName == null) != (party.guardianContact == null) -> {
                RelatedPartyViolation.GUARDIAN_INCOMPLETE
            }

            (party.identificationType == null) != (party.identificationNumber == null) -> {
                RelatedPartyViolation.IDENTIFICATION_INCOMPLETE
            }

            isUnguardedMinor(party, businessDate) -> {
                RelatedPartyViolation.GUARDIAN_REQUIRED
            }

            else -> {
                null
            }
        }

private fun allocationViolation(party: RelatedParty): RelatedPartyViolation? {
    val share = party.allocationPercent
    return when {
        party.kind != RelationKind.NOMINEE -> {
            RelatedPartyViolation.ALLOCATION_NOT_ALLOWED.takeIf { share != null }
        }

        share == null || party.contact == null || party.dateOfBirth == null -> {
            RelatedPartyViolation.NOMINEE_INCOMPLETE
        }

        share.signum() <= 0 || share > WHOLE_ALLOCATION ||
            share.stripTrailingZeros().scale() > DECIMALS -> {
            RelatedPartyViolation.ALLOCATION_INVALID
        }

        else -> {
            null
        }
    }
}

private fun isUnguardedMinor(
    party: RelatedParty,
    businessDate: () -> LocalDate,
): Boolean {
    val born = party.dateOfBirth ?: return false
    return party.kind == RelationKind.NOMINEE &&
        party.guardianName == null &&
        born.plusYears(ADULT_AGE) > businessDate()
}

private fun totalOf(shares: List<BigDecimal>): BigDecimal =
    shares.fold(BigDecimal.ZERO, BigDecimal::add)
