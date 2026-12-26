package com.finaxis.platform.shares.application.dividend

import java.util.UUID

/** What an approval records beside its approver. */
data class DividendApproval(
    val terms: DividendApprovalTerms,
    /** Whether the approver declared or submitted the dividend. */
    val selfApproved: Boolean,
)

/**
 * Persistence port of a declaration's way from draft to posted and back (`V106`, `V108`). Each
 * write takes a declaration its caller holds locked, and returns it as it then stands.
 */
interface DividendApprovalStore {
    /** Attaches the stored document [documentId] as the capital evidence of a draft. */
    fun attachEvidence(
        declaration: DividendDeclaration,
        documentId: UUID,
        actorId: UUID,
    ): DividendDeclaration

    /** Submits a draft, with the regulator's [approvalReference] where there is one. */
    fun submit(
        declaration: DividendDeclaration,
        approvalReference: String?,
        actorId: UUID,
    ): DividendDeclaration

    /** Makes a pending declaration a draft again; [reason] is a checker's, null a withdrawal. */
    fun sendBack(
        declaration: DividendDeclaration,
        reason: String?,
        actorId: UUID,
    ): DividendDeclaration

    /** Approves a pending declaration. */
    fun approve(
        declaration: DividendDeclaration,
        approval: DividendApproval,
        actorId: UUID,
    ): DividendDeclaration

    /** Marks an approved declaration posted. */
    fun posted(declaration: DividendDeclaration): DividendDeclaration

    /** Marks a posted declaration reversed, for [reason]. */
    fun reverse(
        declaration: DividendDeclaration,
        reason: String,
        actorId: UUID,
    ): DividendDeclaration
}
