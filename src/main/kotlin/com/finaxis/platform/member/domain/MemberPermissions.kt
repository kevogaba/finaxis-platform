package com.finaxis.platform.member.domain

/**
 * The member module's permission codes (`V76`, `V77`, `V82`, `V84`, `V86`, `V87`, `V88`, `V93`
 * and `V97`, block `43000000-`).
 */
object MemberPermissions {
    /** Reads members (`LOW`, `VIEW`). */
    const val VIEW = "member.view"

    /** Captures and amends an application (`MEDIUM`, `MUTATION`). */
    const val CAPTURE = "member.capture"

    /** Approves, returns or rejects an application (`HIGH`, `MUTATION`); first caller #543. */
    const val APPROVE = "member.approve"

    /**
     * Proposes a suspension, its lifting or a reactivation, and requests or cancels an exit
     * (`MEDIUM`, `MUTATION`, `V93`).
     */
    const val STATUS_CHANGE = "member_status.change"

    /** Approves or rejects a status change another person proposed (`HIGH`, `MUTATION`). */
    const val STATUS_APPROVE = "member_status.approve"

    /** Uploads a legacy member file and withdraws it (`HIGH`, `MUTATION`, `V96`). */
    const val IMPORT = "member.import"

    /** Decides on an import another person uploaded (`HIGH`, `MUTATION`, `V96`). */
    const val IMPORT_APPROVE = "member.import_approve"

    /**
     * Completes an exit, and approves or rejects the cancellation of one that has taken effect
     * (`HIGH`, `MUTATION`, `V97`).
     */
    const val EXIT_APPROVE = "member_exit.approve"

    /** Approves or rejects a change to an admitted member (`HIGH`, `MUTATION`, `V88`). */
    const val CHANGE_APPROVE = "member_change.approve"

    /** Records an identity check (`MEDIUM`, `MUTATION`, `V82`). */
    const val IDENTITY_VERIFY = "member_identity.verify"

    /** Opens a member's documents other than the photo and signature (`MEDIUM`, `VIEW`, `V87`). */
    const val DOCUMENT_VIEW = "member_document.view"

    /** Reads the employer register (`LOW`, `VIEW`, `V84`). */
    const val EMPLOYER_VIEW = "employer.view"

    /** Registers an employer and proposes its changes (`MEDIUM`, `MUTATION`). */
    const val EMPLOYER_MANAGE = "employer.manage"

    /** Approves or rejects what another person proposed (`HIGH`, `MUTATION`). */
    const val EMPLOYER_APPROVE = "employer.approve"

    /** Records a consent or its withdrawal (`MEDIUM`, `MUTATION`, `V86`). */
    const val CONSENT_RECORD = "member_consent.record"

    /** Reads data-subject requests; the data protection officer's permission (`LOW`, `VIEW`). */
    const val REQUEST_VIEW = "data_subject_request.view"

    /** Records, answers and exports data-subject requests (`HIGH`, `MUTATION`). */
    const val REQUEST_MANAGE = "data_subject_request.manage"

    /** Approves, as a second person, an erasure (`HIGH`, `MUTATION`). */
    const val REQUEST_APPROVE = "data_subject_request.approve"

    /** Reads by-law versions (`LOW`, `VIEW`, `V77`). */
    const val BYLAW_VIEW = "bylaw.view"

    /** Proposes and withdraws a by-law version (`HIGH`, `MUTATION`). */
    const val BYLAW_PROPOSE = "bylaw.propose"

    /** Approves or rejects a by-law version another person proposed (`HIGH`, `MUTATION`). */
    const val BYLAW_APPROVE = "bylaw.approve"
}
