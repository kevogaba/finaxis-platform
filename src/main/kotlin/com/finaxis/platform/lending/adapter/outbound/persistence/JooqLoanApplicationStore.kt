package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.ReferenceSequences
import com.finaxis.platform.jooq.tables.records.LoanApplicationRecord
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION_STAGE
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.applications.LoanAcceptance
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.LoanApplicationFilter
import com.finaxis.platform.lending.application.applications.LoanApplicationStore
import com.finaxis.platform.lending.application.applications.LoanReview
import com.finaxis.platform.lending.application.applications.LoanReviewStore
import com.finaxis.platform.lending.application.applications.LoanSubmission
import com.finaxis.platform.lending.application.applications.MadeOffer
import com.finaxis.platform.lending.application.applications.NewLoanApplication
import com.finaxis.platform.lending.domain.AcceptanceMethod
import com.finaxis.platform.lending.domain.ApplicantFinances
import com.finaxis.platform.lending.domain.AppraisalFigures
import com.finaxis.platform.lending.domain.LoanApplicationKind
import com.finaxis.platform.lending.domain.LoanApplicationOrigin
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanChange
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.LoanOffer
import com.finaxis.platform.lending.domain.LoanRefusalCode
import com.finaxis.platform.lending.domain.LoanRequest
import com.finaxis.platform.lending.domain.RouteStageStatus
import com.finaxis.platform.lending.domain.RouteStageType
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** `loan_application` (`V140`), always within one tenant. */
@Component
class JooqLoanApplicationStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : LoanApplicationStore,
    LoanReviewStore {
    override fun insert(
        new: NewLoanApplication,
        capturedBy: UUID,
    ): LoanApplication {
        // The id names the row in the cipher's context, so it is needed before the insert.
        val id = uuidV7()
        val now = DSL.currentOffsetDateTime()
        val number =
            ReferenceSequences.next(
                dsl,
                new.organisationId,
                SEQUENCE,
                OffsetDateTime.now(ZoneOffset.UTC),
            )
        val row =
            dsl
                .insertInto(LOAN_APPLICATION)
                .set(answers(new.request))
                .set(LOAN_APPLICATION.ID, id)
                .set(LOAN_APPLICATION.ORGANISATION_ID, new.organisationId)
                .set(LOAN_APPLICATION.APPLICATION_NUMBER, number)
                .set(LOAN_APPLICATION.ORIGIN, LoanApplicationOrigin.STAFF.name)
                .set(LOAN_APPLICATION.KIND, (new.change?.kind ?: LoanApplicationKind.NEW).name)
                .set(LOAN_APPLICATION.CHANGES_LOAN_ID, new.change?.loanId)
                .set(LOAN_APPLICATION.MEMBER_ID, new.memberId)
                .set(LOAN_APPLICATION.BRANCH_ID, new.branchId)
                .set(LOAN_APPLICATION.CAPTURED_BY, capturedBy)
                .set(LOAN_APPLICATION.LOAN_PRODUCT_VERSION_ID, new.productVersionId)
                .set(
                    LOAN_APPLICATION.FINANCES_ENC,
                    new.finances?.let { sealed(new.organisationId, id, it) },
                ).set(LOAN_APPLICATION.STATUS, LoanApplicationStatus.DRAFT.name)
                .set(LOAN_APPLICATION.CREATED_AT, now)
                .set(LOAN_APPLICATION.CREATED_BY, capturedBy)
                .set(LOAN_APPLICATION.UPDATED_AT, now)
                .set(LOAN_APPLICATION.UPDATED_BY, capturedBy)
                .returning()
                .fetchSingle()
        return toApplication(row, dsl.currencyOf(new.organisationId))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): LoanApplication? {
        val select =
            dsl
                .selectFrom(LOAN_APPLICATION)
                .where(LOAN_APPLICATION.ORGANISATION_ID.eq(organisationId))
                .and(LOAN_APPLICATION.ID.eq(id))
        return (if (forUpdate) select.forUpdate() else select)
            .fetchOne()
            ?.let { toApplication(it, dsl.currencyOf(organisationId)) }
    }

    override fun finances(application: LoanApplication): ApplicantFinances =
        dsl
            .select(LOAN_APPLICATION.FINANCES_ENC)
            .from(LOAN_APPLICATION)
            .where(theOne(application))
            .fetchSingle()
            .value1()
            ?.let {
                ApplicantFinancesJson.decode(
                    cipher.decryptText(
                        application.organisationId,
                        financesContext(application.id),
                        it,
                    ),
                )
            } ?: ApplicantFinances()

    override fun figures(application: LoanApplication): AppraisalFigures? =
        dsl
            .select(LOAN_APPLICATION.APPRAISAL_FACTS_ENC)
            .from(LOAN_APPLICATION)
            .where(theOne(application))
            .fetchSingle()
            .value1()
            ?.let {
                LoanAppraisalJson.decodeFigures(
                    cipher.decryptText(
                        application.organisationId,
                        appraisalFactsContext(application.id),
                        it,
                    ),
                )
            }

    override fun offer(application: LoanApplication): LoanOffer? =
        dsl
            .select(LOAN_APPLICATION.OFFER, LOAN_APPLICATION.OFFER_DIGEST)
            .from(LOAN_APPLICATION)
            .where(theOne(application))
            .fetchSingle()
            .let { (content, digest) ->
                content?.let { LoanOfferJson.open(it.data(), checkNotNull(digest)) }
            }

    override fun review(
        desired: LoanApplication,
        figures: AppraisalFigures?,
        actorId: UUID,
    ): LoanApplication {
        val said =
            updateBy(actorId)
                .set(LOAN_APPLICATION.FLAGS, flagNames(desired.flags))
                .set(reviewOf(desired.review))
        val update =
            if (figures == null) {
                said
            } else {
                said.set(
                    LOAN_APPLICATION.APPRAISAL_FACTS_ENC,
                    cipher.encryptText(
                        desired.organisationId,
                        appraisalFactsContext(desired.id),
                        LoanAppraisalJson.encodeFigures(figures),
                    ),
                )
            }
        return written(update, desired)
    }

    override fun lapsed(
        organisationId: UUID,
        today: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<UUID> =
        dsl
            .select(LOAN_APPLICATION.ID)
            .from(LOAN_APPLICATION)
            .where(LOAN_APPLICATION.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_APPLICATION.STATUS.eq(LoanApplicationStatus.OFFERED.name))
            .and(LOAN_APPLICATION.OFFER_EXPIRES_ON.lt(today))
            .and(after?.let(LOAN_APPLICATION.ID::gt) ?: DSL.noCondition())
            .orderBy(LOAN_APPLICATION.ID)
            .limit(limit)
            .fetch { checkNotNull(it.value1()) }

    override fun amend(
        application: LoanApplication,
        request: LoanRequest,
        finances: ApplicantFinances?,
        actorId: UUID,
    ): LoanApplication {
        val said = updateBy(actorId).set(answers(request))
        val update =
            if (finances == null) {
                said
            } else {
                said.set(
                    LOAN_APPLICATION.FINANCES_ENC,
                    sealed(application.organisationId, application.id, finances),
                )
            }
        return written(update, application)
    }

    override fun touch(
        application: LoanApplication,
        actorId: UUID,
    ): LoanApplication = written(updateBy(actorId), application)

    override fun changeStatus(
        before: LoanApplication,
        desired: LoanApplication,
        actorId: UUID,
    ): LoanApplication {
        val moved =
            updateBy(actorId)
                .set(LOAN_APPLICATION.STATUS, desired.status.name)
                .set(LOAN_APPLICATION.LOAN_PRODUCT_VERSION_ID, desired.productVersionId)
                .set(LOAN_APPLICATION.ROUND, desired.round.toShort())
                .set(LOAN_APPLICATION.FLAGS, flagNames(desired.flags))
                .set(LOAN_APPLICATION.SUBMITTED_BY, desired.submission?.submittedBy)
                .set(LOAN_APPLICATION.SUBMITTED_ON, desired.submission?.submittedOn)
                .set(LOAN_APPLICATION.DECIDE_BY, desired.submission?.decideBy)
                .set(LOAN_APPLICATION.APPROVAL_POLICY_ID, desired.submission?.approvalPolicyId)
                .set(LOAN_APPLICATION.STATUS_REASON, desired.statusReason)
                .set(reviewOf(desired.review))
                .set(acceptanceOf(desired.acceptance))
        val reviewed =
            if (desired.review.appraisal == null) {
                moved.setNull(LOAN_APPLICATION.APPRAISAL_FACTS_ENC)
            } else {
                moved
            }
        val made = desired.offer?.content ?: return written(reviewed, before)
        return written(
            reviewed
                .set(LOAN_APPLICATION.OFFER, JSONB.jsonb(made))
                .set(LOAN_APPLICATION.OFFER_DIGEST, desired.offer.digest)
                .set(LOAN_APPLICATION.OFFER_EXPIRES_ON, desired.offer.expiresOn),
            before,
        )
    }

    override fun list(
        organisationId: UUID,
        filter: LoanApplicationFilter,
        branches: Set<UUID>?,
        page: Int,
        size: Int,
    ): LendingPage<LoanApplication> {
        val shown =
            DSL.and(
                listOfNotNull(
                    LOAN_APPLICATION.ORGANISATION_ID.eq(organisationId),
                    branches?.let(LOAN_APPLICATION.BRANCH_ID::`in`),
                    filter.status?.let { LOAN_APPLICATION.STATUS.eq(it.name) },
                    filter.memberId?.let(LOAN_APPLICATION.MEMBER_ID::eq),
                    filter.branchId?.let(LOAN_APPLICATION.BRANCH_ID::eq),
                    filter.overdueOn?.let {
                        LOAN_APPLICATION.STATUS
                            .`in`(UNDECIDED)
                            .and(LOAN_APPLICATION.DECIDE_BY.lt(it))
                    },
                    filter.openStage?.let(::waitsAt),
                    filter.waitingFor?.let(::waitsFor),
                ),
            )
        val newest = LOAN_APPLICATION.APPLICATION_NUMBER.desc()
        val order =
            if (filter.waitingFor == null) {
                listOf(newest)
            } else {
                listOf(LOAN_APPLICATION.DECIDE_BY.asc().nullsLast(), newest)
            }
        val currency = dsl.currencyOf(organisationId)
        return LendingPage(
            items =
                dsl
                    .select(LOAN_APPLICATION.fields().toList() - LOAN_APPLICATION.OFFER)
                    .from(LOAN_APPLICATION)
                    .where(shown)
                    .orderBy(order)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetchInto(LOAN_APPLICATION)
                    .map { toApplication(it, currency) },
            totalItems = dsl.fetchCount(LOAN_APPLICATION, shown).toLong(),
        )
    }

    private fun waitsAt(type: RouteStageType): Condition =
        DSL.exists(
            DSL
                .selectOne()
                .from(LOAN_APPLICATION_STAGE)
                .where(
                    LOAN_APPLICATION_STAGE.ORGANISATION_ID.eq(LOAN_APPLICATION.ORGANISATION_ID),
                ).and(LOAN_APPLICATION_STAGE.LOAN_APPLICATION_ID.eq(LOAN_APPLICATION.ID))
                .and(LOAN_APPLICATION_STAGE.STAGE_TYPE.eq(type.name))
                .and(LOAN_APPLICATION_STAGE.STATUS.eq(RouteStageStatus.OPEN.name)),
        )

    private fun sealed(
        organisationId: UUID,
        id: UUID,
        finances: ApplicantFinances,
    ): String =
        cipher.encryptText(
            organisationId,
            financesContext(id),
            ApplicantFinancesJson.encode(finances),
        )

    private fun answers(request: LoanRequest) =
        mapOf(
            LOAN_APPLICATION.REQUESTED_AMOUNT to request.amount,
            LOAN_APPLICATION.INSTALMENTS to request.instalments.toShort(),
            LOAN_APPLICATION.PURPOSE to request.purpose,
            LOAN_APPLICATION.ECONOMIC_SECTOR to request.economicSector,
            LOAN_APPLICATION.INSIDER_DECLARED to request.insiderDeclared,
            LOAN_APPLICATION.CREDIT_CONSENT to request.creditConsent,
        )

    private fun reviewOf(review: LoanReview) =
        mapOf(
            LOAN_APPLICATION.APPRAISAL to review.appraisal?.let(LoanAppraisalJson::encode),
            LOAN_APPLICATION.APPRAISED_BY to review.appraisedBy,
            LOAN_APPLICATION.APPROVED_AMOUNT to review.approvedAmount,
            LOAN_APPLICATION.DECIDED_ON to review.decidedOn,
            LOAN_APPLICATION.REFUSAL_CODE to review.refusalCode?.name,
        )

    private fun updateBy(actorId: UUID): UpdateSetMoreStep<LoanApplicationRecord> =
        dsl
            .update(LOAN_APPLICATION)
            .set(LOAN_APPLICATION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_APPLICATION.UPDATED_BY, actorId)
            .set(LOAN_APPLICATION.ROW_VERSION, LOAN_APPLICATION.ROW_VERSION.plus(1))

    /** Writes [update] to a row that the caller holds locked. */
    private fun written(
        update: UpdateSetMoreStep<LoanApplicationRecord>,
        application: LoanApplication,
    ): LoanApplication =
        toApplication(
            update.where(theOne(application)).returning().fetchSingle(),
            application.currencyCode,
        )

    private fun theOne(application: LoanApplication): Condition =
        LOAN_APPLICATION.ORGANISATION_ID
            .eq(application.organisationId)
            .and(LOAN_APPLICATION.ID.eq(application.id))

    private fun flagNames(flags: Set<LoanFlag>): Array<String?> =
        flags.sorted().map { it.name }.toTypedArray()

    private fun toApplication(
        row: LoanApplicationRecord,
        currencyCode: String,
    ) = LoanApplication(
        id = checkNotNull(row.id),
        organisationId = checkNotNull(row.organisationId),
        number = checkNotNull(row.applicationNumber),
        memberId = checkNotNull(row.memberId),
        branchId = checkNotNull(row.branchId),
        capturedBy = row.capturedBy,
        productVersionId = checkNotNull(row.loanProductVersionId),
        currencyCode = currencyCode,
        request =
            LoanRequest(
                amount = checkNotNull(row.requestedAmount),
                instalments = checkNotNull(row.instalments).toInt(),
                purpose = row.purpose,
                economicSector = row.economicSector,
                insiderDeclared = row.insiderDeclared,
                creditConsent = row.creditConsent,
            ),
        status = LoanApplicationStatus.valueOf(checkNotNull(row.status)),
        round = checkNotNull(row.round).toInt(),
        flags = checkNotNull(row.flags).map { LoanFlag.valueOf(checkNotNull(it)) }.toSet(),
        submission =
            row.submittedBy?.let {
                LoanSubmission(
                    submittedBy = it,
                    submittedOn = checkNotNull(row.submittedOn),
                    decideBy = checkNotNull(row.decideBy),
                    approvalPolicyId = checkNotNull(row.approvalPolicyId),
                )
            },
        review =
            LoanReview(
                appraisal = row.appraisal?.let(LoanAppraisalJson::decode),
                appraisedBy = row.appraisedBy,
                approvedAmount = row.approvedAmount,
                decidedOn = row.decidedOn,
                refusalCode = row.refusalCode?.let(LoanRefusalCode::valueOf),
            ),
        offer =
            row.offerDigest?.let {
                MadeOffer(null, it, checkNotNull(row.offerExpiresOn))
            },
        acceptance = acceptanceIn(row),
        statusReason = row.statusReason,
        createdAt = checkNotNull(row.createdAt).toInstant(),
        rowVersion = checkNotNull(row.rowVersion),
        change =
            row.changesLoanId?.let {
                LoanChange(LoanApplicationKind.valueOf(checkNotNull(row.kind)), it)
            },
    )

    private companion object {
        const val SEQUENCE = "LOAN_APPLICATION"
        val UNDECIDED =
            listOf(LoanApplicationStatus.SUBMITTED.name, LoanApplicationStatus.IN_REVIEW.name)
    }
}

private fun acceptanceIn(row: LoanApplicationRecord): LoanAcceptance? =
    row.acceptanceMethod?.let { method ->
        LoanAcceptance(
            method = AcceptanceMethod.valueOf(method),
            acceptedAt = checkNotNull(row.acceptedAt).toInstant(),
            recordedBy = checkNotNull(row.acceptanceRecordedBy),
            signedByMemberIds =
                row.signedByMemberIds
                    .orEmpty()
                    .filterNotNull()
                    .toSet(),
        )
    }

private fun acceptanceOf(acceptance: LoanAcceptance?) =
    mapOf(
        LOAN_APPLICATION.ACCEPTANCE_METHOD to acceptance?.method?.name,
        LOAN_APPLICATION.ACCEPTED_AT to acceptance?.acceptedAt?.atOffset(ZoneOffset.UTC),
        LOAN_APPLICATION.ACCEPTANCE_RECORDED_BY to acceptance?.recordedBy,
        LOAN_APPLICATION.SIGNED_BY_MEMBER_IDS to
            acceptance?.signedByMemberIds?.sorted()?.toTypedArray(),
    )
