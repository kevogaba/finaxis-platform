package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.DividendDeclarationRecord
import com.finaxis.platform.jooq.tables.references.DIVIDEND_DECLARATION
import com.finaxis.platform.shares.application.dividend.DividendApproval
import com.finaxis.platform.shares.application.dividend.DividendApprovalStore
import com.finaxis.platform.shares.application.dividend.DividendDeclaration
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import org.jooq.DSLContext
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** The decision columns of `dividend_declaration` (`V106`, `V108`); tenant-scoped throughout. */
@Component
class JooqDividendApprovalStore(
    private val dsl: DSLContext,
) : DividendApprovalStore {
    override fun attachEvidence(
        declaration: DividendDeclaration,
        documentId: UUID,
        actorId: UUID,
    ): DividendDeclaration =
        move(declaration, DividendDeclarationStatus.DRAFT)
            .set(DIVIDEND_DECLARATION.CAPITAL_EVIDENCE_DOCUMENT_ID, documentId)
            .written(declaration, actorId)

    override fun submit(
        declaration: DividendDeclaration,
        approvalReference: String?,
        actorId: UUID,
    ): DividendDeclaration =
        move(declaration, DividendDeclarationStatus.PENDING_APPROVAL)
            .set(DIVIDEND_DECLARATION.REGULATOR_APPROVAL_REFERENCE, approvalReference)
            .set(DIVIDEND_DECLARATION.SUBMITTED_BY, actorId)
            .set(DIVIDEND_DECLARATION.SUBMITTED_AT, DSL.currentOffsetDateTime())
            .setNull(DIVIDEND_DECLARATION.RETURN_REASON)
            .written(declaration, actorId)

    override fun sendBack(
        declaration: DividendDeclaration,
        reason: String?,
        actorId: UUID,
    ): DividendDeclaration =
        move(declaration, DividendDeclarationStatus.DRAFT)
            .setNull(DIVIDEND_DECLARATION.SUBMITTED_BY)
            .setNull(DIVIDEND_DECLARATION.SUBMITTED_AT)
            .set(DIVIDEND_DECLARATION.RETURN_REASON, reason)
            .written(declaration, actorId)

    override fun approve(
        declaration: DividendDeclaration,
        approval: DividendApproval,
        actorId: UUID,
    ): DividendDeclaration =
        move(declaration, DividendDeclarationStatus.APPROVED)
            .set(DIVIDEND_DECLARATION.APPROVED_BY, actorId)
            .set(DIVIDEND_DECLARATION.APPROVED_AT, DSL.currentOffsetDateTime())
            .set(DIVIDEND_DECLARATION.SELF_APPROVED, approval.selfApproved)
            .set(DIVIDEND_DECLARATION.WITHHOLDING_TAX_PERCENT, approval.terms.taxPercent)
            .set(DIVIDEND_DECLARATION.PACK_VERSION_ID, approval.terms.packVersionId)
            .set(
                DIVIDEND_DECLARATION.DEDUCTS_SHARE_ARREARS,
                approval.terms.deductsShareArrears,
            ).written(declaration, actorId)

    override fun posted(declaration: DividendDeclaration): DividendDeclaration =
        move(declaration, DividendDeclarationStatus.POSTED)
            .written(declaration, checkNotNull(declaration.decision.approvedBy))

    override fun reverse(
        declaration: DividendDeclaration,
        reason: String,
        actorId: UUID,
    ): DividendDeclaration =
        move(declaration, DividendDeclarationStatus.REVERSED)
            .set(DIVIDEND_DECLARATION.REVERSED_BY, actorId)
            .set(DIVIDEND_DECLARATION.REVERSED_AT, DSL.currentOffsetDateTime())
            .set(DIVIDEND_DECLARATION.REVERSAL_REASON, reason)
            .written(declaration, actorId)

    private fun move(
        declaration: DividendDeclaration,
        to: DividendDeclarationStatus,
    ): UpdateSetMoreStep<DividendDeclarationRecord> =
        dsl
            .update(DIVIDEND_DECLARATION)
            .set(DIVIDEND_DECLARATION.STATUS, to.name)
            .set(DIVIDEND_DECLARATION.ROW_VERSION, declaration.rowVersion + 1)

    /** Writes the row its caller holds locked, which still is in the state it was read in. */
    private fun UpdateSetMoreStep<DividendDeclarationRecord>.written(
        declaration: DividendDeclaration,
        actorId: UUID,
    ): DividendDeclaration =
        set(DIVIDEND_DECLARATION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DIVIDEND_DECLARATION.UPDATED_BY, actorId)
            .where(DIVIDEND_DECLARATION.ORGANISATION_ID.eq(declaration.organisationId))
            .and(DIVIDEND_DECLARATION.ID.eq(declaration.id))
            .and(DIVIDEND_DECLARATION.STATUS.eq(declaration.status.name))
            .returning()
            .fetchSingle()
            .toDeclaration()
}
