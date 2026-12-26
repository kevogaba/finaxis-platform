package com.finaxis.platform.member.domain

/** Why a member leaves (`chk_member_exit_kind`, ADR 0062 W5). */
enum class MemberExitKind {
    /** The member asks to leave; waits out the by-law notice. */
    VOLUNTARY,

    /** An individual member died; needs a death record to complete. */
    DECEASED,

    /** The society expelled the member; needs a resolution reference to complete. */
    EXPELLED,
}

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
