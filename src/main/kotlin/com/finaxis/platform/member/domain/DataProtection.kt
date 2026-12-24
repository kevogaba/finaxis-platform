package com.finaxis.platform.member.domain

import java.time.LocalDate

/** What replaces personal text that may not be null once it is erased. */
const val ERASED_TEXT = "[erased]"

/** How a consent was given or withdrawn. */
enum class ConsentMethod {
    /** A form the member signed. */
    SIGNED_FORM,

    /** Said to an officer in person. */
    IN_PERSON,

    /** A text message from the member. */
    SMS,
}

/** What a data-subject request asks for. */
enum class DataSubjectRequestKind {
    /** A copy of the personal data held. */
    ACCESS,

    /** A correction. */
    RECTIFICATION,

    /** Removal of the personal data. */
    ERASURE,

    /** An objection to a use of it. */
    OBJECTION,

    /** A consent was withdrawn; opened by the system for the data protection officer. */
    CONSENT_WITHDRAWAL,
}

/** Where a data-subject request stands. */
enum class DataSubjectRequestStatus {
    /** Waiting for an answer. */
    OPEN,

    /** Answered. */
    COMPLETED,

    /** Refused, with a reason. */
    REFUSED,
}

/** How a completed request was answered. */
enum class DataSubjectOutcome {
    /** Done as asked. */
    FULFILLED,

    /** Done in part. */
    PARTLY_FULFILLED,

    /** Nothing needed doing. */
    NO_ACTION_NEEDED,

    /** The member's personal data was erased; set by an approved erasure only. */
    ERASED,
}

/** The facts about a member that decide whether their personal data may be erased. */
data class ErasureSubject(
    val status: MemberStatus,
    val exitedOn: LocalDate?,
    val erased: Boolean,
)

/** Why a member's personal data may not be erased. */
enum class ErasureRefusal {
    /** Erased already. */
    ALREADY_ERASED,

    /** A member of the society now. */
    CURRENT_MEMBER,

    /** An application that is still being decided. */
    APPLICATION_IN_PROGRESS,

    /** A former member, and the tenant has stated no retention period. */
    RETENTION_NOT_CONFIGURED,

    /** A former member whose records are still to be kept. */
    RETENTION_NOT_ELAPSED,
}

/**
 * Whether a member may be erased (ADR 0062 D14, O8; owner decisions of 2026-12-24). An applicant
 * who was never admitted has no financial history, so there is nothing to wait for. A former
 * member is kept for the tenant's retention period after they left.
 */
object ErasureRule {
    /** The reason to refuse, or null when [subject] may be erased on [today]. */
    fun refusal(
        subject: ErasureSubject,
        retentionYears: Int?,
        today: LocalDate,
    ): ErasureRefusal? {
        if (subject.erased) return ErasureRefusal.ALREADY_ERASED
        return when (subject.status) {
            MemberStatus.DRAFT, MemberStatus.REJECTED, MemberStatus.WITHDRAWN -> {
                null
            }

            MemberStatus.SUBMITTED, MemberStatus.UNDER_REVIEW, MemberStatus.APPROVED -> {
                ErasureRefusal.APPLICATION_IN_PROGRESS
            }

            MemberStatus.ACTIVE, MemberStatus.DORMANT, MemberStatus.SUSPENDED,
            MemberStatus.EXITING,
            -> {
                ErasureRefusal.CURRENT_MEMBER
            }

            MemberStatus.EXITED -> {
                formerMember(subject.exitedOn, retentionYears, today)
            }
        }
    }

    private fun formerMember(
        exitedOn: LocalDate?,
        retentionYears: Int?,
        today: LocalDate,
    ): ErasureRefusal? {
        val years = retentionYears ?: return ErasureRefusal.RETENTION_NOT_CONFIGURED
        val kept = exitedOn == null || exitedOn.plusYears(years.toLong()).isAfter(today)
        return ErasureRefusal.RETENTION_NOT_ELAPSED.takeIf { kept }
    }
}
