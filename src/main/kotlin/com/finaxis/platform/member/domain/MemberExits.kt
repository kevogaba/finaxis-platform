package com.finaxis.platform.member.domain

import com.finaxis.platform.member.MemberExitKind

/** Where an exit stands (`chk_member_exit_status`); only `REQUESTED` moves. */
enum class MemberExitStatus {
    REQUESTED,

    /** Cancelled; the member returned to where they were. */
    WITHDRAWN,

    COMPLETED,
}

/** What an exit needs before it can complete. */
enum class MemberExitEvidence {
    DEATH_RECORD,

    /** The member's signed request, when the tenant's setting asks for it (decision 45). */
    SIGNED_FORM,

    RESOLUTION_REFERENCE,
}

/** The statuses an exit can be requested from. */
val EXITABLE_STATUSES: Set<MemberStatus> =
    setOf(MemberStatus.ACTIVE, MemberStatus.DORMANT, MemberStatus.SUSPENDED)

/** The edge that starts an exit of a member in [from], one of [EXITABLE_STATUSES]. */
fun exitRequestTransition(from: MemberStatus): MemberTransition =
    when (from) {
        MemberStatus.ACTIVE -> MemberTransition.REQUEST_EXIT
        MemberStatus.DORMANT -> MemberTransition.REQUEST_EXIT_DORMANT
        MemberStatus.SUSPENDED -> MemberTransition.REQUEST_EXIT_SUSPENDED
        else -> error("No exit starts from $from.")
    }

/** The edge that returns a member to [previous], chosen from the exit's row, never a request. */
fun exitWithdrawalTransition(previous: MemberStatus): MemberTransition =
    when (previous) {
        MemberStatus.ACTIVE -> MemberTransition.WITHDRAW_EXIT_TO_ACTIVE
        MemberStatus.DORMANT -> MemberTransition.WITHDRAW_EXIT_TO_DORMANT
        MemberStatus.SUSPENDED -> MemberTransition.WITHDRAW_EXIT_TO_SUSPENDED
        else -> error("No exit returns to $previous.")
    }

/** The kind of exit a file of [type] is evidence of, or null when it is no exit evidence. */
fun exitKindEvidencedBy(type: MemberDocumentType): MemberExitKind? =
    when (type) {
        MemberDocumentType.DEATH_RECORD -> MemberExitKind.DECEASED
        MemberDocumentType.SIGNED_FORM -> MemberExitKind.VOLUNTARY
        else -> null
    }

/**
 * What an open exit of [kind] still needs before it can complete; the signed request only when the
 * tenant asks for it (decision 45).
 */
fun missingExitEvidence(
    kind: MemberExitKind,
    hasDeathRecord: Boolean,
    hasSignedForm: Boolean,
    hasResolutionReference: Boolean,
    signedRequestRequired: Boolean,
): List<MemberExitEvidence> {
    val missing =
        when (kind) {
            MemberExitKind.DECEASED -> {
                MemberExitEvidence.DEATH_RECORD.takeUnless { hasDeathRecord }
            }

            MemberExitKind.EXPELLED -> {
                MemberExitEvidence.RESOLUTION_REFERENCE.takeUnless { hasResolutionReference }
            }

            MemberExitKind.VOLUNTARY -> {
                MemberExitEvidence.SIGNED_FORM.takeIf { signedRequestRequired && !hasSignedForm }
            }
        }
    return listOfNotNull(missing)
}
