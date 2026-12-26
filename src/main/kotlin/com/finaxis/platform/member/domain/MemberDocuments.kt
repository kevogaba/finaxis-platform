package com.finaxis.platform.member.domain

/**
 * The kind of a member document (`chk_member_document_type`, ADR 0062).
 *
 * @property openToViewers read with `member.view` alone; every other type also needs
 *   `member_document.view`, and each opening is audited
 * @property singleCurrent one current file: a new upload supersedes the old one
 * @property uploadedWithApplication captured on a draft application; a death record and a signed
 *   form arrive with later work
 */
enum class MemberDocumentType(
    val openToViewers: Boolean = false,
    val singleCurrent: Boolean = false,
    val uploadedWithApplication: Boolean = true,
) {
    PHOTO(openToViewers = true, singleCurrent = true),
    SIGNATURE(openToViewers = true, singleCurrent = true),
    ID_SCAN,
    PROOF_OF_PAYMENT,
    REGISTRATION_CERTIFICATE,
    MANDATE,

    /**
     * The permission that lets a group or company join: the Registrar's in one market, the general
     * meeting's in another. The pack says whether it is required.
     */
    ADMISSION_PERMISSION,
    DEATH_RECORD(uploadedWithApplication = false),
    SIGNED_FORM(uploadedWithApplication = false),

    /** The form a member signed to agree to an acknowledgement (#548). */
    GUARANTOR_FORM(uploadedWithApplication = false),
    ;

    /** The most current files a member holds of this type (front and back, for example). */
    val maximumCurrent: Int get() = if (singleCurrent) 1 else MAXIMUM_CURRENT_FILES

    private companion object {
        const val MAXIMUM_CURRENT_FILES = 5
    }
}

/**
 * Whether this document proves who the member is, so that its expiry ends KYC currency. A photo,
 * a signature, a proof of payment and a permission to join do not (#546).
 */
val MemberDocumentType.evidencesIdentity: Boolean
    get() =
        this == MemberDocumentType.ID_SCAN ||
            this == MemberDocumentType.REGISTRATION_CERTIFICATE ||
            this == MemberDocumentType.MANDATE

/**
 * Where a member document is (`chk_member_document_status`). Only a current one is part of the
 * member; a proposed one is attached to a pending change (#545).
 */
enum class MemberDocumentStatus {
    PROPOSED,
    CURRENT,
    SUPERSEDED,
    REMOVED,
}
