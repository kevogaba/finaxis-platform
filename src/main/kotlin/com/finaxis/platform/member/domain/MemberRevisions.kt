package com.finaxis.platform.member.domain

/**
 * A part of an admitted member one change can replace (`chk_member_revision_sections`, ADR 0062
 * P12), in the order they are shown. Each is a full replacement of what it names.
 */
enum class ChangeSection {
    /** The home branch. */
    HOME_BRANCH,

    /** An individual's personal details, or an entity's name. */
    IDENTITY,

    /** The addresses. */
    ADDRESSES,

    /** The preferred language. */
    LANGUAGE,

    /** The identifiers. */
    IDENTIFIERS,

    /** Next of kin, nominees and beneficiaries. */
    RELATED_PARTIES,

    /** The employments. */
    EMPLOYMENT,

    /** The mandate rule and signatories. */
    SIGNATORIES,

    /** Files attached to the change. */
    DOCUMENTS,
}

/** Where a change is (`chk_member_revision_status`). Only a pending one moves. */
enum class MemberRevisionStatus {
    PENDING,
    APPROVED,
    REJECTED,
    WITHDRAWN,
}

/** The member states in which a change may be proposed: admitted and not yet gone. */
val CHANGEABLE_STATUSES: Set<MemberStatus> =
    setOf(
        MemberStatus.ACTIVE,
        MemberStatus.DORMANT,
        MemberStatus.SUSPENDED,
        MemberStatus.EXITING,
    )

/**
 * The kinds of file a change may carry: identity evidence and specimens. A payment proof, a death
 * record and a guarantor's form belong to other work.
 */
val MemberDocumentType.attachableToChange: Boolean
    get() =
        this !in
            setOf(
                MemberDocumentType.PROOF_OF_PAYMENT,
                MemberDocumentType.DEATH_RECORD,
                MemberDocumentType.GUARANTOR_FORM,
            )
