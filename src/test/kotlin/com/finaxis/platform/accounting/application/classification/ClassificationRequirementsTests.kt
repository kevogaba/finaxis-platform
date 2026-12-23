package com.finaxis.platform.accounting.application.classification

import com.finaxis.platform.accounting.AccountingBusinessDate
import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountClassification
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.CashFlowSection
import com.finaxis.platform.accounting.domain.ClassificationChanges
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.ReportingLine
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The rules of a classification set (ADR 0061 D6, B6, R6), over in-memory lines and rows. */
class ClassificationRequirementsTests {
    private val packId = uuidV7()
    private val lines = mutableMapOf<UUID, ReportingLine>()
    private val stored = mutableListOf<AccountClassification>()
    private var businessDate: LocalDate? = DAY
    private var pack: ReportingPack? =
        ReportingPack(
            packId,
            setOf(ClassificationScheme.CASH_FLOW),
            listOf("en"),
            UUID.randomUUID(),
            "en",
        )

    private val requirements =
        ClassificationRequirements(
            { _, _ -> pack },
            FakeLines(lines),
            FakeStore(stored),
            FakeDates { businessDate },
        )

    @Test
    fun `no business date or no binding means no pack`() {
        businessDate = null
        assertNull(requirements.packOf(uuidV7()))
        businessDate = DAY
        pack = null
        assertNull(requirements.packOf(uuidV7()))
    }

    @Test
    fun `an empty set and one with one line per scheme and form are accepted`() {
        val account = account(AccountClass.ASSET)
        val active = activePack()
        requirements.requireValid(account, emptyList(), active)
        val cash = line(ClassificationScheme.CASH_FLOW, "CASH_FLOW")
        requirements.requireValid(account, listOf(classification(cash)), active)

        refused(PostingErrorCodes.CLASSIFICATION_INVALID) {
            requirements.requireValid(
                account,
                listOf(classification(cash), classification(cash)),
                active,
            )
        }
        refused(PostingErrorCodes.CLASSIFICATION_INVALID) {
            val many =
                (1..51).map { number ->
                    classification(line(ClassificationScheme.RETURN_LINE, "F$number"))
                }
            requirements.requireValid(account, many, active)
        }
    }

    @Test
    fun `a line must exist, be of the pack, in force and of the same scheme and form`() {
        val account = account(AccountClass.ASSET)
        val active = activePack()
        val good = line(ClassificationScheme.RETURN_LINE, "F1")
        listOf(
            classification(good).copy(reportingLineId = uuidV7()),
            classification(line(ClassificationScheme.RETURN_LINE, "F1", pack = uuidV7())),
            classification(line(ClassificationScheme.RETURN_LINE, "F1", to = DAY.minusDays(1))),
            classification(line(ClassificationScheme.RETURN_LINE, "F1", from = DAY.plusDays(1))),
            classification(good).copy(statementCode = "F2"),
            classification(good).copy(scheme = ClassificationScheme.CASH_FLOW),
        ).forEach { bad ->
            refused(PostingErrorCodes.CLASSIFICATION_LINE_INVALID) {
                requirements.requireValid(account, listOf(bad), active)
            }
        }
        requirements.requireValid(
            account,
            listOf(classification(line(ClassificationScheme.RETURN_LINE, "F3", to = DAY))),
            active,
        )
    }

    @Test
    fun `a header or a scheme that does not apply to the class is refused`() {
        val active = activePack()
        val equity = classification(line(ClassificationScheme.EQUITY_COMPONENT, "EQUITY_COMPONENT"))

        refused(PostingErrorCodes.CLASSIFICATION_NOT_APPLICABLE) {
            requirements.requireValid(account(AccountClass.INCOME), listOf(equity), active)
        }
        refused(PostingErrorCodes.CLASSIFICATION_NOT_APPLICABLE) {
            requirements.requireValid(
                account(AccountClass.EQUITY, AccountUsage.HEADER),
                listOf(equity),
                active,
            )
        }
        requirements.requireValid(account(AccountClass.EQUITY), listOf(equity), active)
    }

    @Test
    fun `an equity account takes no cash line, a liability does`() {
        val active = activePack()
        val cash = classification(sectioned(CashFlowSection.CASH))
        val financing = classification(sectioned(CashFlowSection.FINANCING))

        refused(PostingErrorCodes.CLASSIFICATION_NOT_APPLICABLE) {
            requirements.requireValid(account(AccountClass.EQUITY), listOf(cash), active)
        }
        requirements.requireValid(account(AccountClass.EQUITY), listOf(financing), active)
        // An overdraft is cash.
        requirements.requireValid(account(AccountClass.LIABILITY), listOf(cash), active)
    }

    @Test
    fun `a postable account lacks no required scheme that applies`() {
        val account = account(AccountClass.ASSET)
        val cash = classification(line(ClassificationScheme.CASH_FLOW, "CASH_FLOW"))

        val refusal =
            refused(PostingErrorCodes.GL_ACCOUNT_UNCLASSIFIED) {
                requirements.requireComplete(account, emptyList())
            }
        assertTrue(refusal.safeDetail.contains("CASH_FLOW"))
        requirements.requireComplete(account, listOf(cash))
        // Required, but it does not apply to income.
        requirements.requireComplete(account(AccountClass.INCOME), emptyList())
    }

    @Test
    fun `a line of an old pack or out of force does not complete a scheme`() {
        val account = account(AccountClass.ASSET)
        listOf(
            line(ClassificationScheme.CASH_FLOW, "CASH_FLOW", pack = uuidV7()),
            line(ClassificationScheme.CASH_FLOW, "CASH_FLOW", to = DAY.minusDays(1)),
        ).forEach { old ->
            refused(PostingErrorCodes.GL_ACCOUNT_UNCLASSIFIED) {
                requirements.requireComplete(account, listOf(classification(old)))
            }
        }
    }

    @Test
    fun `a return line scheme is complete with one line of any form`() {
        pack =
            ReportingPack(
                packId,
                setOf(ClassificationScheme.RETURN_LINE),
                listOf("en"),
                UUID.randomUUID(),
                "en",
            )

        requirements.requireComplete(
            account(AccountClass.EXPENSE),
            listOf(classification(line(ClassificationScheme.RETURN_LINE, "F1"))),
        )
    }

    @Test
    fun `a header with any classification is refused, and no pack accepts anything else`() {
        val header = account(AccountClass.ASSET, AccountUsage.HEADER)
        val cash = classification(line(ClassificationScheme.CASH_FLOW, "CASH_FLOW"))

        requirements.requireComplete(header, emptyList())
        refused(PostingErrorCodes.CLASSIFICATION_NOT_APPLICABLE) {
            requirements.requireComplete(header, listOf(cash))
        }
        pack = null
        requirements.requireComplete(account(AccountClass.ASSET), emptyList())
    }

    @Test
    fun `the stored rows are judged by the same rule`() {
        val account = account(AccountClass.ASSET)
        refused(PostingErrorCodes.GL_ACCOUNT_UNCLASSIFIED) {
            requirements.requireComplete(account)
        }
        stored += classification(line(ClassificationScheme.CASH_FLOW, "CASH_FLOW"))

        requirements.requireComplete(account)
    }

    private fun activePack(): ClassificationRequirements.ActivePack =
        requireNotNull(requirements.packOf(uuidV7()))

    private fun refused(
        code: String,
        block: () -> Unit,
    ): ApplicationException {
        val refusal = assertFailsWith<ApplicationException> { block() }
        assertEquals(code, refusal.code)
        return refusal
    }

    private fun line(
        scheme: ClassificationScheme,
        form: String,
        pack: UUID = packId,
        from: LocalDate = DAY.minusYears(1),
        to: LocalDate? = null,
    ): ReportingLine {
        val line =
            ReportingLine(
                id = uuidV7(),
                packId = pack,
                scheme = scheme,
                statementCode = form,
                section =
                    CashFlowSection.OPERATING.takeIf { scheme == ClassificationScheme.CASH_FLOW },
                lineCode = "L",
                parentLineId = null,
                sign = 1,
                sortOrder = 1,
                labels = mapOf("en" to "Line"),
                effectiveFrom = from,
                effectiveTo = to,
            )
        lines[line.id] = line
        return line
    }

    private fun sectioned(section: CashFlowSection): ReportingLine {
        val line =
            line(ClassificationScheme.CASH_FLOW, "CASH_FLOW").copy(section = section)
        lines[line.id] = line
        return line
    }

    private fun classification(line: ReportingLine) =
        AccountClassification(line.scheme, line.statementCode, line.id)

    private fun account(
        accountClass: AccountClass,
        usage: AccountUsage = AccountUsage.POSTABLE,
    ) = GlAccount(
        id = uuidV7(),
        organisationId = uuidV7(),
        code = AccountCode.of("1000"),
        name = "Account",
        accountClass = accountClass,
        usage = usage,
        status = GlAccountStatus.DRAFT,
        currencyCode = "KES",
    )

    private class FakeLines(
        private val lines: Map<UUID, ReportingLine>,
    ) : ReportingLineStore {
        override fun findByIds(ids: Set<UUID>) = lines.filterKeys { it in ids }

        override fun inForceOn(
            ids: Set<UUID>,
            date: LocalDate,
        ) = findByIds(ids).filterValues { it.isInForce(it.packId, date) }

        override fun list(
            filter: ReportingLineFilter,
            offset: Long,
            limit: Int,
        ): List<ReportingLine> = error("unused")

        override fun count(filter: ReportingLineFilter): Long = error("unused")
    }

    private class FakeStore(
        private val rows: List<AccountClassification>,
    ) : GlAccountClassificationStore {
        override fun of(
            organisationId: UUID,
            accountId: UUID,
        ) = rows.toList()

        override fun linesByAccount(
            organisationId: UUID,
            packId: UUID,
            asOf: LocalDate,
            scheme: ClassificationScheme,
        ): Map<UUID, UUID> = error("not read by the requirements")

        override fun replace(
            organisationId: UUID,
            accountId: UUID,
            changes: ClassificationChanges,
            actorId: UUID,
        ): Unit = error("unused")

        override fun listIncomplete(
            query: IncompleteAccountsQuery,
            offset: Long,
            limit: Int,
        ): List<IncompleteAccount> = error("unused")

        override fun countIncomplete(query: IncompleteAccountsQuery): Long = error("unused")
    }

    private class FakeDates(
        private val date: () -> LocalDate?,
    ) : AccountingBusinessDateLookup {
        override fun currentBusinessDate(organisationId: UUID): AccountingBusinessDate? =
            date()?.let { AccountingBusinessDate(organisationId, it, true) }

        override fun currentBusinessDateForPosting(organisationId: UUID): AccountingBusinessDate? =
            error("unused")
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2090, 6, 1)
    }
}
