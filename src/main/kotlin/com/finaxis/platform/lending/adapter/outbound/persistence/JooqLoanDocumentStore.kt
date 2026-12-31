package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanDocumentRecord
import com.finaxis.platform.jooq.tables.references.LOAN_DOCUMENT
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.LoanDocument
import com.finaxis.platform.lending.application.applications.LoanDocumentStore
import com.finaxis.platform.lending.domain.LoanDocumentType
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** The states of a `loan_document` row. */
internal const val DOCUMENT_CURRENT = "CURRENT"
internal const val DOCUMENT_REMOVED = "REMOVED"

/** `loan_document` (`V140`), always within one tenant. */
@Component
class JooqLoanDocumentStore(
    private val dsl: DSLContext,
) : LoanDocumentStore {
    override fun insert(
        application: LoanApplication,
        type: LoanDocumentType,
        storedObjectId: UUID,
        actorId: UUID,
    ): LoanDocument {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(LOAN_DOCUMENT)
            .set(LOAN_DOCUMENT.ORGANISATION_ID, application.organisationId)
            .set(LOAN_DOCUMENT.LOAN_APPLICATION_ID, application.id)
            .set(LOAN_DOCUMENT.DOCUMENT_TYPE, type.name)
            .set(LOAN_DOCUMENT.STORED_OBJECT_ID, storedObjectId)
            .set(LOAN_DOCUMENT.STATUS, DOCUMENT_CURRENT)
            .set(LOAN_DOCUMENT.CREATED_AT, now)
            .set(LOAN_DOCUMENT.CREATED_BY, actorId)
            .set(LOAN_DOCUMENT.UPDATED_AT, now)
            .set(LOAN_DOCUMENT.UPDATED_BY, actorId)
            .returning()
            .fetchSingle(::toDocument)
    }

    override fun current(application: LoanApplication): List<LoanDocument> =
        dsl
            .selectFrom(LOAN_DOCUMENT)
            .where(LOAN_DOCUMENT.ORGANISATION_ID.eq(application.organisationId))
            .and(LOAN_DOCUMENT.LOAN_APPLICATION_ID.eq(application.id))
            .and(LOAN_DOCUMENT.STATUS.eq(DOCUMENT_CURRENT))
            .orderBy(LOAN_DOCUMENT.CREATED_AT, LOAN_DOCUMENT.ID)
            .fetch(::toDocument)

    override fun remove(
        organisationId: UUID,
        id: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(LOAN_DOCUMENT)
            .set(LOAN_DOCUMENT.STATUS, DOCUMENT_REMOVED)
            .set(LOAN_DOCUMENT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_DOCUMENT.UPDATED_BY, actorId)
            .set(LOAN_DOCUMENT.ROW_VERSION, LOAN_DOCUMENT.ROW_VERSION.plus(1))
            .where(LOAN_DOCUMENT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_DOCUMENT.ID.eq(id))
            .execute()
    }

    private fun toDocument(row: LoanDocumentRecord) =
        LoanDocument(
            id = checkNotNull(row.id),
            applicationId = checkNotNull(row.loanApplicationId),
            type = LoanDocumentType.valueOf(checkNotNull(row.documentType)),
            storedObjectId = checkNotNull(row.storedObjectId),
            addedBy = row.createdBy,
            addedAt = checkNotNull(row.createdAt).toInstant(),
        )
}
