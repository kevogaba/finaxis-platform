package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.CheckoffRemittanceLineRecord
import com.finaxis.platform.jooq.tables.records.CheckoffRemittanceRecord
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE_LINE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_SCHEDULE_LINE
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.checkoff.CheckoffCycle
import com.finaxis.platform.payments.application.checkoff.CheckoffRemittance
import com.finaxis.platform.payments.application.checkoff.CheckoffRemittanceLine
import com.finaxis.platform.payments.application.checkoff.CheckoffRemittanceStore
import com.finaxis.platform.payments.application.checkoff.NewCheckoffRemittance
import com.finaxis.platform.payments.application.checkoff.RemittanceAct
import com.finaxis.platform.payments.application.checkoff.RemittanceLineFilter
import com.finaxis.platform.payments.application.checkoff.RemittancePayment
import com.finaxis.platform.payments.application.checkoff.RemittanceSummary
import com.finaxis.platform.payments.application.checkoff.RemittanceVarianceTotal
import com.finaxis.platform.payments.application.checkoff.RemittedTotal
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.domain.CheckoffMatch
import com.finaxis.platform.payments.domain.CheckoffRemittanceStatus
import com.finaxis.platform.payments.domain.CheckoffVariance
import com.finaxis.platform.payments.domain.StatementFinding
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.util.HexFormat
import java.util.UUID

/**
 * `checkoff_remittance` and `checkoff_remittance_line` (`V123`); tenant-scoped throughout. The
 * payroll number of somebody nobody knows is sealed on the way in.
 */
@Component
@RegisterReflectionForBinding(StatementFinding::class)
@Suppress("TooManyFunctions") // The port's queries, and what they share.
class JooqCheckoffRemittanceStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : CheckoffRemittanceStore {
    override fun insert(
        cycle: CheckoffCycle,
        remittance: NewCheckoffRemittance,
        actorId: UUID,
    ): CheckoffRemittance {
        val now = DSL.currentOffsetDateTime()
        val id =
            dsl
                .insertInto(CHECKOFF_REMITTANCE)
                .set(CHECKOFF_REMITTANCE.ORGANISATION_ID, cycle.organisationId)
                .set(CHECKOFF_REMITTANCE.CHECKOFF_CYCLE_ID, cycle.id)
                .set(CHECKOFF_REMITTANCE.FILE_PROFILE_ID, remittance.fileProfileId)
                .set(CHECKOFF_REMITTANCE.STORED_OBJECT_ID, remittance.storedObjectId)
                .set(CHECKOFF_REMITTANCE.CONTENT_DIGEST, bytes(remittance.contentDigest))
                .set(CHECKOFF_REMITTANCE.STATUS, CheckoffRemittanceStatus.UPLOADED.name)
                .set(CHECKOFF_REMITTANCE.CREATED_AT, now)
                .set(CHECKOFF_REMITTANCE.CREATED_BY, actorId)
                .set(CHECKOFF_REMITTANCE.UPDATED_AT, now)
                .set(CHECKOFF_REMITTANCE.UPDATED_BY, actorId)
                .returning(CHECKOFF_REMITTANCE.ID)
                .fetchSingle()
                .id
        return checkNotNull(find(cycle.organisationId, checkNotNull(id)))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): CheckoffRemittance? {
        val query =
            dsl
                .selectFrom(CHECKOFF_REMITTANCE)
                .where(CHECKOFF_REMITTANCE.ORGANISATION_ID.eq(organisationId))
                .and(CHECKOFF_REMITTANCE.ID.eq(id))
        return (if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne())?.toRemittance()
    }

    override fun of(cycle: CheckoffCycle): List<CheckoffRemittance> =
        dsl
            .selectFrom(CHECKOFF_REMITTANCE)
            .where(of(cycle.organisationId, cycle.id))
            .orderBy(CHECKOFF_REMITTANCE.ID)
            .fetch { it.toRemittance() }

    override fun list(
        cycle: CheckoffCycle,
        page: Int,
        size: Int,
    ): PaymentPage<CheckoffRemittance> {
        val condition = of(cycle.organisationId, cycle.id)
        return PaymentPage(
            items =
                dsl
                    .selectFrom(CHECKOFF_REMITTANCE)
                    .where(condition)
                    .orderBy(CHECKOFF_REMITTANCE.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toRemittance() },
            totalItems = dsl.fetchCount(CHECKOFF_REMITTANCE, condition).toLong(),
        )
    }

    override fun isUndecided(cycle: CheckoffCycle): Boolean =
        dsl.fetchExists(
            CHECKOFF_REMITTANCE,
            of(cycle.organisationId, cycle.id)
                .and(CHECKOFF_REMITTANCE.STATUS.`in`(UNDECIDED)),
        )

    override fun isKnown(
        cycle: CheckoffCycle,
        contentDigest: String,
    ): Boolean =
        dsl.fetchExists(
            CHECKOFF_REMITTANCE,
            of(cycle.organisationId, cycle.id)
                .and(CHECKOFF_REMITTANCE.CONTENT_DIGEST.eq(bytes(contentDigest)))
                .and(CHECKOFF_REMITTANCE.STATUS.notIn(DROPPED)),
        )

    override fun isExplained(receipt: Receipt): Boolean =
        dsl.fetchExists(
            CHECKOFF_REMITTANCE,
            CHECKOFF_REMITTANCE.ORGANISATION_ID
                .eq(receipt.organisationId)
                .and(CHECKOFF_REMITTANCE.RECEIPT_ID.eq(receipt.id))
                .and(CHECKOFF_REMITTANCE.STATUS.notIn(DROPPED)),
        )

    override fun expectedIn(cycle: CheckoffCycle): Map<UUID, BigDecimal> {
        val asked = DSL.sum(CHECKOFF_SCHEDULE_LINE.EXPECTED_AMOUNT)
        val scheduled =
            dsl
                .select(CHECKOFF_SCHEDULE_LINE.MEMBER_ID, asked)
                .from(CHECKOFF_SCHEDULE_LINE)
                .where(CHECKOFF_SCHEDULE_LINE.ORGANISATION_ID.eq(cycle.organisationId))
                .and(CHECKOFF_SCHEDULE_LINE.CHECKOFF_CYCLE_ID.eq(cycle.id))
                .and(CHECKOFF_SCHEDULE_LINE.SCHEDULE_RUN.eq(cycle.request?.run ?: 0))
                .and(CHECKOFF_SCHEDULE_LINE.EXCLUDED_REASON.isNull)
                .groupBy(CHECKOFF_SCHEDULE_LINE.MEMBER_ID)
                .fetch { checkNotNull(it.value1()) to checkNotNull(it.value2()) }
        val credited = creditedIn(cycle)
        return scheduled
            .map { (member, amount) -> member to amount - (credited[member] ?: BigDecimal.ZERO) }
            .filter { (_, left) -> left.signum() > 0 }
            .toMap()
    }

    /** What earlier remittances of the cycle credited each member with. */
    private fun creditedIn(cycle: CheckoffCycle): Map<UUID, BigDecimal> {
        val line = CHECKOFF_REMITTANCE_LINE
        val credited = DSL.sum(line.AMOUNT.minus(line.UNPAID_AMOUNT))
        return dsl
            .select(line.MEMBER_ID, credited)
            .from(line)
            .join(CHECKOFF_REMITTANCE)
            .on(CHECKOFF_REMITTANCE.ORGANISATION_ID.eq(line.ORGANISATION_ID))
            .and(CHECKOFF_REMITTANCE.ID.eq(line.CHECKOFF_REMITTANCE_ID))
            .where(of(cycle.organisationId, cycle.id))
            .and(CHECKOFF_REMITTANCE.STATUS.eq(CheckoffRemittanceStatus.CREDITED.name))
            .and(line.MEMBER_ID.isNotNull)
            .groupBy(line.MEMBER_ID)
            .fetch { checkNotNull(it.value1()) to checkNotNull(it.value2()) }
            .toMap()
    }

    override fun markRead(
        remittance: CheckoffRemittance,
        matches: List<CheckoffMatch>,
    ): CheckoffRemittance {
        insertLines(remittance, matches)
        return dsl
            .update(CHECKOFF_REMITTANCE)
            .set(CHECKOFF_REMITTANCE.STATUS, CheckoffRemittanceStatus.READ.name)
            .set(CHECKOFF_REMITTANCE.LINE_COUNT, matches.count { it.lineNumber != null })
            .set(CHECKOFF_REMITTANCE.FILE_AMOUNT, matches.sumOf { it.amount })
            .write(remittance)
    }

    override fun markRefused(
        remittance: CheckoffRemittance,
        findings: List<StatementFinding>,
    ): CheckoffRemittance =
        dsl
            .update(CHECKOFF_REMITTANCE)
            .set(CHECKOFF_REMITTANCE.STATUS, CheckoffRemittanceStatus.REFUSED.name)
            .set(
                CHECKOFF_REMITTANCE.FINDINGS,
                JSONB.valueOf(FINDINGS_MAPPER.writeValueAsString(findings)),
            ).write(remittance)

    override fun submit(
        remittance: CheckoffRemittance,
        receiptId: UUID,
        unpaid: Map<CheckoffRemittanceLine, BigDecimal>,
        actorId: UUID,
    ): CheckoffRemittance {
        unpaid.forEach { (line, amount) ->
            val rows =
                dsl
                    .update(CHECKOFF_REMITTANCE_LINE)
                    .set(CHECKOFF_REMITTANCE_LINE.UNPAID_AMOUNT, amount)
                    .set(
                        CHECKOFF_REMITTANCE_LINE.VARIANCE_KIND,
                        line.variance.credited(line.expected, line.amount - amount).name,
                    ).where(CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID.eq(remittance.organisationId))
                    .and(CHECKOFF_REMITTANCE_LINE.ID.eq(line.id))
                    .execute()
            check(rows == 1) { "An unpaid line was not written." }
        }
        val update =
            dsl
                .update(CHECKOFF_REMITTANCE)
                .set(CHECKOFF_REMITTANCE.RECEIPT_ID, receiptId)
                .set(CHECKOFF_REMITTANCE.UNPAID_COUNT, unpaid.size)
                .set(CHECKOFF_REMITTANCE.UNPAID_AMOUNT, unpaid.values.sumOf { it })
                .set(CHECKOFF_REMITTANCE.UPDATED_BY, actorId)
        return if (unpaid.isEmpty()) {
            update
                .set(CHECKOFF_REMITTANCE.STATUS, CheckoffRemittanceStatus.APPROVED.name)
                .write(remittance)
        } else {
            update
                .set(CHECKOFF_REMITTANCE.STATUS, CheckoffRemittanceStatus.PENDING.name)
                .set(CHECKOFF_REMITTANCE.PROPOSED_BY, actorId)
                .set(CHECKOFF_REMITTANCE.PROPOSED_AT, DSL.currentOffsetDateTime())
                .write(remittance)
        }
    }

    override fun decide(
        remittance: CheckoffRemittance,
        to: CheckoffRemittanceStatus,
        reason: String?,
        actorId: UUID,
    ): CheckoffRemittance =
        dsl
            .update(CHECKOFF_REMITTANCE)
            .set(CHECKOFF_REMITTANCE.STATUS, to.name)
            .set(CHECKOFF_REMITTANCE.DECIDED_BY, actorId)
            .set(CHECKOFF_REMITTANCE.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(CHECKOFF_REMITTANCE.DECISION_REASON, reason)
            .set(
                CHECKOFF_REMITTANCE.SELF_APPROVED,
                to == CheckoffRemittanceStatus.APPROVED && remittance.proposal?.by == actorId,
            ).set(CHECKOFF_REMITTANCE.UPDATED_BY, actorId)
            .write(remittance)

    override fun touch(
        remittance: CheckoffRemittance,
        actorId: UUID,
    ): CheckoffRemittance =
        dsl
            .update(CHECKOFF_REMITTANCE)
            .set(CHECKOFF_REMITTANCE.UPDATED_BY, actorId)
            .write(remittance)

    override fun markCredited(remittance: CheckoffRemittance): CheckoffRemittance =
        dsl
            .update(CHECKOFF_REMITTANCE)
            .set(CHECKOFF_REMITTANCE.STATUS, CheckoffRemittanceStatus.CREDITED.name)
            .set(CHECKOFF_REMITTANCE.CREDITED_AT, DSL.currentOffsetDateTime())
            .write(remittance)

    override fun payable(remittance: CheckoffRemittance): List<CheckoffRemittanceLine> =
        dsl
            .selectFrom(CHECKOFF_REMITTANCE_LINE)
            .where(linesOf(remittance))
            .and(CHECKOFF_REMITTANCE_LINE.AMOUNT.gt(BigDecimal.ZERO))
            .fetch { it.toLine() }

    override fun uncredited(remittance: CheckoffRemittance): List<UUID> =
        dsl
            .select(CHECKOFF_REMITTANCE_LINE.ID)
            .from(CHECKOFF_REMITTANCE_LINE)
            .where(linesOf(remittance))
            .and(CHECKOFF_REMITTANCE_LINE.RECEIPT_ID.isNull)
            .and(CHECKOFF_REMITTANCE_LINE.AMOUNT.gt(CHECKOFF_REMITTANCE_LINE.UNPAID_AMOUNT))
            .orderBy(CHECKOFF_REMITTANCE_LINE.ID)
            .fetch { checkNotNull(it.value1()) }

    override fun line(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): CheckoffRemittanceLine? {
        val query =
            dsl
                .selectFrom(CHECKOFF_REMITTANCE_LINE)
                .where(CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID.eq(organisationId))
                .and(CHECKOFF_REMITTANCE_LINE.ID.eq(id))
        return (if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne())?.toLine()
    }

    override fun markLineCredited(
        organisationId: UUID,
        line: CheckoffRemittanceLine,
        receiptId: UUID,
    ) {
        val rows =
            dsl
                .update(CHECKOFF_REMITTANCE_LINE)
                .set(CHECKOFF_REMITTANCE_LINE.RECEIPT_ID, receiptId)
                .where(CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID.eq(organisationId))
                .and(CHECKOFF_REMITTANCE_LINE.ID.eq(line.id))
                .and(CHECKOFF_REMITTANCE_LINE.RECEIPT_ID.isNull)
                .execute()
        check(rows == 1) { "The locked line has a receipt." }
    }

    override fun lines(
        remittance: CheckoffRemittance,
        filter: RemittanceLineFilter,
        page: Int,
        size: Int,
    ): PaymentPage<CheckoffRemittanceLine> {
        val condition = linesOf(remittance).and(matches(filter))
        return PaymentPage(
            items =
                dsl
                    .selectFrom(CHECKOFF_REMITTANCE_LINE)
                    .where(condition)
                    .orderBy(
                        CHECKOFF_REMITTANCE_LINE.LINE_NUMBER.asc().nullsLast(),
                        CHECKOFF_REMITTANCE_LINE.ID,
                    ).limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toLine() },
            totalItems = dsl.fetchCount(CHECKOFF_REMITTANCE_LINE, condition).toLong(),
        )
    }

    override fun summary(remittance: CheckoffRemittance): RemittanceSummary {
        val line = CHECKOFF_REMITTANCE_LINE
        val people = DSL.count()
        val expected = DSL.sum(line.EXPECTED_AMOUNT)
        val amount = DSL.sum(line.AMOUNT)
        val unpaid = DSL.sum(line.UNPAID_AMOUNT)
        val toCredit = DSL.count().filterWhere(line.AMOUNT.gt(line.UNPAID_AMOUNT))
        val credited = DSL.count(line.RECEIPT_ID)
        val rows =
            dsl
                .select(line.VARIANCE_KIND, people, expected, amount, unpaid, toCredit, credited)
                .from(line)
                .where(linesOf(remittance))
                .groupBy(line.VARIANCE_KIND)
                .fetch()
        return RemittanceSummary(
            totals =
                rows
                    .map { row ->
                        RemittanceVarianceTotal(
                            CheckoffVariance.valueOf(checkNotNull(row[line.VARIANCE_KIND])),
                            row[people],
                            row[expected],
                            row[amount],
                            row[unpaid],
                        )
                    }.sortedBy { it.variance },
            toCredit = rows.sumOf { it[toCredit] },
            credited = rows.sumOf { it[credited] },
        )
    }

    private fun matches(filter: RemittanceLineFilter): Condition =
        DSL.and(
            listOfNotNull(
                filter.variance?.let { CHECKOFF_REMITTANCE_LINE.VARIANCE_KIND.eq(it.name) },
                filter.memberId?.let { CHECKOFF_REMITTANCE_LINE.MEMBER_ID.eq(it) },
                filter.unpaid?.let {
                    val isUnpaid = CHECKOFF_REMITTANCE_LINE.UNPAID_AMOUNT.gt(BigDecimal.ZERO)
                    if (it) isUnpaid else isUnpaid.not()
                },
            ),
        )

    private fun insertLines(
        remittance: CheckoffRemittance,
        matches: List<CheckoffMatch>,
    ) = matches.chunked(BATCH).forEach { chunk ->
        dsl
            .insertInto(
                CHECKOFF_REMITTANCE_LINE,
                CHECKOFF_REMITTANCE_LINE.ID,
                CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID,
                CHECKOFF_REMITTANCE_LINE.CHECKOFF_REMITTANCE_ID,
                CHECKOFF_REMITTANCE_LINE.LINE_NUMBER,
                CHECKOFF_REMITTANCE_LINE.MEMBER_ID,
                CHECKOFF_REMITTANCE_LINE.PAYROLL_NUMBER_ENC,
                CHECKOFF_REMITTANCE_LINE.AMOUNT,
                CHECKOFF_REMITTANCE_LINE.EXPECTED_AMOUNT,
                CHECKOFF_REMITTANCE_LINE.VARIANCE_KIND,
                CHECKOFF_REMITTANCE_LINE.CREATED_AT,
                CHECKOFF_REMITTANCE_LINE.CREATED_BY,
            ).valuesOfRows(
                chunk.map { match ->
                    // The envelope is bound to the row's id, so it is needed first.
                    val id = uuidV7()
                    val sealed =
                        match.payrollNumber?.let {
                            cipher.encryptText(
                                remittance.organisationId,
                                CheckoffRemittanceLineCiphertextSource.payrollContext(id),
                                it,
                            )
                        }
                    DSL.row(
                        DSL.value(id),
                        DSL.value(remittance.organisationId),
                        DSL.value(remittance.id),
                        DSL.value(match.lineNumber, CHECKOFF_REMITTANCE_LINE.LINE_NUMBER),
                        DSL.value(match.memberId, CHECKOFF_REMITTANCE_LINE.MEMBER_ID),
                        DSL.value(sealed, CHECKOFF_REMITTANCE_LINE.PAYROLL_NUMBER_ENC),
                        DSL.value(match.amount),
                        DSL.value(match.expected),
                        DSL.value(match.variance.name),
                        DSL.currentOffsetDateTime(),
                        DSL.value(remittance.uploadedBy, CHECKOFF_REMITTANCE_LINE.CREATED_BY),
                    )
                },
            ).execute()
    }

    /** Stamps and runs an update of the locked [remittance], and returns the row. */
    private fun UpdateSetMoreStep<CheckoffRemittanceRecord>.write(
        remittance: CheckoffRemittance,
    ): CheckoffRemittance {
        val rows =
            set(CHECKOFF_REMITTANCE.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(CHECKOFF_REMITTANCE.ROW_VERSION, CHECKOFF_REMITTANCE.ROW_VERSION.plus(1))
                .where(CHECKOFF_REMITTANCE.ORGANISATION_ID.eq(remittance.organisationId))
                .and(CHECKOFF_REMITTANCE.ID.eq(remittance.id))
                .and(CHECKOFF_REMITTANCE.ROW_VERSION.eq(remittance.rowVersion))
                .execute()
        check(rows == 1) { "The locked remittance was not written." }
        return checkNotNull(find(remittance.organisationId, remittance.id))
    }

    private fun of(
        organisationId: UUID,
        cycleId: UUID,
    ): Condition =
        CHECKOFF_REMITTANCE.ORGANISATION_ID
            .eq(organisationId)
            .and(CHECKOFF_REMITTANCE.CHECKOFF_CYCLE_ID.eq(cycleId))

    private fun linesOf(remittance: CheckoffRemittance): Condition =
        CHECKOFF_REMITTANCE_LINE.ORGANISATION_ID
            .eq(remittance.organisationId)
            .and(CHECKOFF_REMITTANCE_LINE.CHECKOFF_REMITTANCE_ID.eq(remittance.id))

    private fun CheckoffRemittanceLineRecord.toLine(): CheckoffRemittanceLine {
        val lineId = checkNotNull(id)
        return CheckoffRemittanceLine(
            id = lineId,
            lineNumber = lineNumber,
            memberId = memberId,
            payrollNumber =
                payrollNumberEnc?.let {
                    cipher.decryptText(
                        checkNotNull(organisationId),
                        CheckoffRemittanceLineCiphertextSource.payrollContext(lineId),
                        it,
                    )
                },
            amount = checkNotNull(amount),
            expected = checkNotNull(expectedAmount),
            unpaid = checkNotNull(unpaidAmount),
            variance = CheckoffVariance.valueOf(checkNotNull(varianceKind)),
            receiptId = receiptId,
        )
    }

    private companion object {
        const val BATCH = 500

        val DROPPED =
            listOf(
                CheckoffRemittanceStatus.REFUSED,
                CheckoffRemittanceStatus.REJECTED,
                CheckoffRemittanceStatus.WITHDRAWN,
            ).map { it.name }

        val UNDECIDED =
            listOf(
                CheckoffRemittanceStatus.UPLOADED,
                CheckoffRemittanceStatus.READ,
                CheckoffRemittanceStatus.PENDING,
                CheckoffRemittanceStatus.APPROVED,
            ).map { it.name }

        fun bytes(digest: String): ByteArray = HexFormat.of().parseHex(digest)
    }
}

/** Its own mapper, so the API's JSON settings cannot change what a stored row means. */
private val FINDINGS_MAPPER: JsonMapper = JsonMapper.builder().findAndAddModules().build()

/** The stored remittance. */
private fun CheckoffRemittanceRecord.toRemittance() =
    CheckoffRemittance(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        cycleId = checkNotNull(checkoffCycleId),
        fileProfileId = checkNotNull(fileProfileId),
        storedObjectId = checkNotNull(storedObjectId),
        status = CheckoffRemittanceStatus.valueOf(checkNotNull(status)),
        findings =
            findings
                ?.let { FINDINGS_MAPPER.readValue(it.data(), Array<StatementFinding>::class.java) }
                .orEmpty()
                .toList(),
        total = lineCount?.let { RemittedTotal(it, checkNotNull(fileAmount)) },
        payment =
            receiptId?.let {
                RemittancePayment(it, checkNotNull(unpaidCount), checkNotNull(unpaidAmount))
            },
        proposal = proposedBy?.let { RemittanceAct(it, checkNotNull(proposedAt).toInstant()) },
        decision = decidedBy?.let { RemittanceAct(it, checkNotNull(decidedAt).toInstant()) },
        decisionReason = decisionReason,
        selfApproved = checkNotNull(selfApproved),
        creditedAt = creditedAt?.toInstant(),
        uploadedBy = createdBy,
        uploadedAt = checkNotNull(createdAt).toInstant(),
        rowVersion = checkNotNull(rowVersion),
    )
