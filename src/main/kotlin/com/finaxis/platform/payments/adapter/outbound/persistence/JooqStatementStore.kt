package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantBlindIndex
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.StatementImportRecord
import com.finaxis.platform.jooq.tables.records.StatementLineRecord
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.STATEMENT_IMPORT
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.statement.NewStatementImport
import com.finaxis.platform.payments.application.statement.StatementImport
import com.finaxis.platform.payments.application.statement.StatementImportFilter
import com.finaxis.platform.payments.application.statement.StatementLine
import com.finaxis.platform.payments.application.statement.StatementOutcome
import com.finaxis.platform.payments.application.statement.StatementStore
import com.finaxis.platform.payments.domain.StatementDirection
import com.finaxis.platform.payments.domain.StatementEntry
import com.finaxis.platform.payments.domain.StatementFinding
import com.finaxis.platform.payments.domain.StatementImportStatus
import com.finaxis.platform.payments.domain.StatementMatchStatus
import com.finaxis.platform.payments.domain.StatementPeriod
import com.finaxis.platform.payments.domain.StatementText
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.util.HexFormat
import java.util.UUID

/**
 * `statement_import` and `statement_line` (`V115`); tenant-scoped throughout. The text of a line is
 * sealed on the way in, and its member number also indexed, so it can be found without opening it.
 */
@Component
@RegisterReflectionForBinding(StatementFinding::class, StatementText::class)
class JooqStatementStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
    private val blindIndex: TenantBlindIndex,
) : StatementStore {
    override fun insert(
        organisationId: UUID,
        import: NewStatementImport,
        actorId: UUID,
    ): StatementImport {
        val now = DSL.currentOffsetDateTime()
        val id =
            dsl
                .insertInto(STATEMENT_IMPORT)
                .set(STATEMENT_IMPORT.ORGANISATION_ID, organisationId)
                .set(STATEMENT_IMPORT.SETTLEMENT_ACCOUNT_ID, import.settlementAccountId)
                .set(STATEMENT_IMPORT.FILE_PROFILE_ID, import.fileProfileId)
                .set(STATEMENT_IMPORT.STORED_OBJECT_ID, import.storedObjectId)
                .set(STATEMENT_IMPORT.CONTENT_DIGEST, bytes(import.contentDigest))
                .set(STATEMENT_IMPORT.PERIOD_FROM, import.period.from)
                .set(STATEMENT_IMPORT.PERIOD_TO, import.period.to)
                .set(STATEMENT_IMPORT.STATUS, StatementImportStatus.UPLOADED.name)
                .set(STATEMENT_IMPORT.CREATED_AT, now)
                .set(STATEMENT_IMPORT.CREATED_BY, actorId)
                .set(STATEMENT_IMPORT.UPDATED_AT, now)
                .set(STATEMENT_IMPORT.UPDATED_BY, actorId)
                .returning(STATEMENT_IMPORT.ID)
                .fetchSingle()
                .id
        return written(organisationId, checkNotNull(id))
    }

    override fun isKnown(
        organisationId: UUID,
        settlementAccountId: UUID,
        contentDigest: String,
    ): Boolean =
        dsl.fetchExists(
            STATEMENT_IMPORT,
            STATEMENT_IMPORT.ORGANISATION_ID
                .eq(organisationId)
                .and(STATEMENT_IMPORT.SETTLEMENT_ACCOUNT_ID.eq(settlementAccountId))
                .and(STATEMENT_IMPORT.CONTENT_DIGEST.eq(bytes(contentDigest)))
                .and(STATEMENT_IMPORT.STATUS.ne(StatementImportStatus.REFUSED.name)),
        )

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): StatementImport? {
        val query =
            imports()
                .where(STATEMENT_IMPORT.ORGANISATION_ID.eq(organisationId))
                .and(STATEMENT_IMPORT.ID.eq(id))
        val row =
            if (forUpdate) query.forUpdate().of(STATEMENT_IMPORT).fetchOne() else query.fetchOne()
        return row?.let { toImport(it.value1(), it.value2()) }
    }

    override fun list(
        organisationId: UUID,
        filter: StatementImportFilter,
        page: Int,
        size: Int,
    ): PaymentPage<StatementImport> {
        var condition = STATEMENT_IMPORT.ORGANISATION_ID.eq(organisationId)
        filter.settlementAccountId?.let {
            condition = condition.and(STATEMENT_IMPORT.SETTLEMENT_ACCOUNT_ID.eq(it))
        }
        filter.status?.let { condition = condition.and(STATEMENT_IMPORT.STATUS.eq(it.name)) }
        return PaymentPage(
            items =
                imports()
                    .where(condition)
                    .orderBy(STATEMENT_IMPORT.CREATED_AT.desc(), STATEMENT_IMPORT.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { toImport(it.value1(), it.value2()) },
            totalItems = dsl.fetchCount(STATEMENT_IMPORT, condition).toLong(),
        )
    }

    override fun insertLines(
        import: StatementImport,
        entries: List<StatementEntry>,
    ): Int =
        entries.chunked(BATCH).sumOf { chunk ->
            dsl
                .insertInto(
                    STATEMENT_LINE,
                    STATEMENT_LINE.ID,
                    STATEMENT_LINE.ORGANISATION_ID,
                    STATEMENT_LINE.SETTLEMENT_ACCOUNT_ID,
                    STATEMENT_LINE.STATEMENT_IMPORT_ID,
                    STATEMENT_LINE.LINE_NUMBER,
                    STATEMENT_LINE.BOOKED_ON,
                    STATEMENT_LINE.VALUE_DATE,
                    STATEMENT_LINE.DIRECTION,
                    STATEMENT_LINE.AMOUNT,
                    STATEMENT_LINE.REFERENCE,
                    STATEMENT_LINE.OCCURRENCE,
                    STATEMENT_LINE.DETAILS_ENC,
                    STATEMENT_LINE.PAYER_INDEX,
                    STATEMENT_LINE.MATCH_STATUS,
                    STATEMENT_LINE.CREATED_AT,
                    STATEMENT_LINE.CREATED_BY,
                ).valuesOfRows(
                    chunk.map { entry ->
                        // The envelope is bound to the row's id, so it is needed first.
                        val id = uuidV7()
                        DSL.row(
                            DSL.value(id),
                            DSL.value(import.organisationId),
                            DSL.value(import.settlementAccountId),
                            DSL.value(import.id),
                            DSL.value(entry.line),
                            DSL.value(entry.key.bookedOn),
                            DSL.value(entry.valueDate),
                            DSL.value(entry.key.direction.name),
                            DSL.value(entry.key.amount),
                            DSL.value(entry.key.reference, STATEMENT_LINE.REFERENCE),
                            DSL.value(entry.occurrence),
                            DSL.value(
                                seal(import.organisationId, id, entry.text),
                                STATEMENT_LINE.DETAILS_ENC,
                            ),
                            DSL.value(
                                payerIndex(import.organisationId, entry.text),
                                STATEMENT_LINE.PAYER_INDEX,
                            ),
                            DSL.value(StatementMatchStatus.UNMATCHED.name),
                            DSL.currentOffsetDateTime(),
                            DSL.value(import.uploadedBy, STATEMENT_LINE.CREATED_BY),
                        )
                    },
                ).onConflict(
                    STATEMENT_LINE.ORGANISATION_ID,
                    STATEMENT_LINE.SETTLEMENT_ACCOUNT_ID,
                    STATEMENT_LINE.BOOKED_ON,
                    STATEMENT_LINE.DIRECTION,
                    STATEMENT_LINE.AMOUNT,
                    STATEMENT_LINE.REFERENCE,
                    STATEMENT_LINE.OCCURRENCE,
                ).doNothing()
                .execute()
        }

    override fun lines(
        import: StatementImport,
        matchStatus: StatementMatchStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<StatementLine> {
        var condition =
            STATEMENT_LINE.ORGANISATION_ID
                .eq(import.organisationId)
                .and(STATEMENT_LINE.STATEMENT_IMPORT_ID.eq(import.id))
        matchStatus?.let { condition = condition.and(STATEMENT_LINE.MATCH_STATUS.eq(it.name)) }
        return PaymentPage(
            items =
                dsl
                    .selectFrom(STATEMENT_LINE)
                    .where(condition)
                    .orderBy(STATEMENT_LINE.LINE_NUMBER)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toLine() },
            totalItems = dsl.fetchCount(STATEMENT_LINE, condition).toLong(),
        )
    }

    override fun markParsed(
        import: StatementImport,
        outcome: StatementOutcome,
    ): StatementImport =
        dsl
            .update(STATEMENT_IMPORT)
            .set(STATEMENT_IMPORT.STATUS, StatementImportStatus.PARSED.name)
            .set(STATEMENT_IMPORT.LINE_COUNT, outcome.lineCount)
            .set(STATEMENT_IMPORT.NEW_LINE_COUNT, outcome.newLineCount)
            .set(STATEMENT_IMPORT.CLOSING_BALANCE, outcome.closingBalance)
            .write(import)

    override fun markRefused(
        import: StatementImport,
        findings: List<StatementFinding>,
    ): StatementImport =
        dsl
            .update(STATEMENT_IMPORT)
            .set(STATEMENT_IMPORT.STATUS, StatementImportStatus.REFUSED.name)
            .set(
                STATEMENT_IMPORT.FINDINGS,
                JSONB.valueOf(LINE_MAPPER.writeValueAsString(findings)),
            ).write(import)

    /** Stamps and runs an update of the locked [import], and returns the row. */
    private fun UpdateSetMoreStep<StatementImportRecord>.write(
        import: StatementImport,
    ): StatementImport {
        val rows =
            set(STATEMENT_IMPORT.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(STATEMENT_IMPORT.ROW_VERSION, STATEMENT_IMPORT.ROW_VERSION.plus(1))
                .where(STATEMENT_IMPORT.ORGANISATION_ID.eq(import.organisationId))
                .and(STATEMENT_IMPORT.ID.eq(import.id))
                .and(STATEMENT_IMPORT.ROW_VERSION.eq(import.rowVersion))
                .execute()
        check(rows == 1) { "The locked statement import was not written." }
        return written(import.organisationId, import.id)
    }

    private fun written(
        organisationId: UUID,
        id: UUID,
    ): StatementImport = checkNotNull(find(organisationId, id))

    /** The imports with the currency of their settlement account, which never changes. */
    private fun imports() =
        dsl
            .select(STATEMENT_IMPORT, SETTLEMENT_ACCOUNT.CURRENCY_CODE)
            .from(STATEMENT_IMPORT)
            .join(SETTLEMENT_ACCOUNT)
            .on(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(STATEMENT_IMPORT.ORGANISATION_ID))
            .and(SETTLEMENT_ACCOUNT.ID.eq(STATEMENT_IMPORT.SETTLEMENT_ACCOUNT_ID))

    private fun seal(
        organisationId: UUID,
        id: UUID,
        text: StatementText,
    ): String? =
        text.orNull()?.let {
            cipher.encryptText(
                organisationId,
                StatementLineCiphertextSource.detailsContext(id),
                LINE_MAPPER.writeValueAsString(it),
            )
        }

    private fun payerIndex(
        organisationId: UUID,
        text: StatementText,
    ): ByteArray? = text.memberNumber?.let { blindIndex.mac(organisationId, PAYER_CONTEXT, it) }

    private fun toImport(
        row: StatementImportRecord,
        currencyCode: String?,
    ) = with(row) {
        StatementImport(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            settlementAccountId = checkNotNull(settlementAccountId),
            currencyCode = checkNotNull(currencyCode),
            fileProfileId = checkNotNull(fileProfileId),
            storedObjectId = checkNotNull(storedObjectId),
            period = StatementPeriod(checkNotNull(periodFrom), checkNotNull(periodTo)),
            status = StatementImportStatus.valueOf(checkNotNull(status)),
            outcome =
                lineCount?.let {
                    StatementOutcome(it, checkNotNull(newLineCount), closingBalance)
                },
            findings =
                findings
                    ?.let { LINE_MAPPER.readValue(it.data(), Array<StatementFinding>::class.java) }
                    .orEmpty()
                    .toList(),
            uploadedBy = createdBy,
            uploadedAt = checkNotNull(createdAt).toInstant(),
            rowVersion = checkNotNull(rowVersion),
        )
    }

    private fun StatementLineRecord.toLine(): StatementLine {
        val lineId = checkNotNull(id)
        return StatementLine(
            id = lineId,
            lineNumber = checkNotNull(lineNumber),
            bookedOn = checkNotNull(bookedOn),
            valueDate = checkNotNull(valueDate),
            direction = StatementDirection.valueOf(checkNotNull(direction)),
            amount = checkNotNull(amount),
            reference = reference,
            text = openText(cipher::decryptText),
            matchStatus = StatementMatchStatus.valueOf(checkNotNull(matchStatus)),
        )
    }

    /** The blind index context of a payer, which matching reads too. */
    companion object {
        /** The context under which a payer's member number is indexed. */
        const val PAYER_CONTEXT = "statement_line.payer"

        private const val BATCH = 500

        private fun bytes(digest: String): ByteArray = HexFormat.of().parseHex(digest)
    }
}

/** Its own mapper, so the API's JSON settings cannot change what a stored row means. */
private val LINE_MAPPER: JsonMapper = JsonMapper.builder().findAndAddModules().build()

/** The text of a line, opened with [open]; empty when none was kept or it was erased. */
internal fun StatementLineRecord.openText(open: (UUID, String, String) -> String): StatementText =
    detailsEnc?.let {
        LINE_MAPPER.readValue(
            open(
                checkNotNull(organisationId),
                StatementLineCiphertextSource.detailsContext(checkNotNull(id)),
                it,
            ),
            StatementText::class.java,
        )
    } ?: StatementText()
