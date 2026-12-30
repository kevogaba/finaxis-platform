package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProofOutcome
import com.finaxis.platform.accounting.application.reconciliation.SweepCandidate
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import org.jooq.DSLContext
import org.jooq.Field
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The daily proof of what members owe over real postings (#609, ADR 0069 N9): a mismatch is found
 * by the proof of its own part, the fees by the module's own proof, and the operator's query names
 * what they count, run from its file as an operator would run it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanReconciliationIntegrationTests(
    dsl: DSLContext,
    private val control: ControlAccountScheduledProof,
    private val fees: LoanFeesProof,
    private val database: IsolatedPostgresDatabase,
    private val jdbc: NamedParameterJdbcTemplate,
    context: ApplicationContext,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)

    /** A loan that was paid out, charged a fee and a penalty, and repaid in part. */
    private inner class Setting {
        val at: Office = fixture.office()
        val loan: UUID

        init {
            val account = fixture.paidOut(at)
            loan = account.id
            val fee = LoanParts(fees = BigDecimal("40"))
            fixture.move(at, account, LoanPostingEvent.LOAN_CHARGE_DUE, fee)
            val penalty = LoanParts(penalty = BigDecimal("10"))
            fixture.move(at, account, LoanPostingEvent.LOAN_PENALTY, penalty)
            val paid = LoanParts(BigDecimal("-1000"), fees = BigDecimal("-15"))
            fixture.move(at, account, LoanPostingEvent.LOAN_REPAID, paid)
        }
    }

    @Test
    fun `postings agree with every proof, undone or not, and the query returns nothing`() {
        val at = Setting().at
        val loan = fixture.open(at)
        val payout = LoanParts(principal = LoanAccountFixture.PRINCIPAL)
        fixture.move(at, loan, LoanPostingEvent.LOAN_PAID_OUT, payout, "payout")
        val other = fixture.lending.officer(at.tenant.id, "journal.reverse")
        fixture.reverse(at, loan, "payout", other)

        listOf(principal(at), interest(at)).forEach {
            assertEquals(ScheduledProofOutcome.MATCHED, it.outcome)
            assertEquals(0, it.positionViolations)
        }
        assertEquals(0, fees(at))
        assertEquals(emptyList(), findings(at))
    }

    @Test
    fun `a movement that says another principal is a break of the principal alone`() {
        val setting = Setting()
        plantMovement(setting, "DISBURSEMENT", LOAN_MOVEMENT.PRINCIPAL, "11999")

        val broken = principal(setting.at)

        assertEquals(ScheduledProofOutcome.BREAK, broken.outcome)
        assertEquals(1, broken.positionViolations)
        assertEquals(ScheduledProofOutcome.MATCHED, interest(setting.at).outcome)
        assertEquals(0, fees(setting.at))
        assertEquals(
            listOf("BALANCE_NOT_MOVEMENTS PRINCIPAL", "MOVEMENTS_NOT_CONTROL LOAN_PRINCIPAL"),
            findings(setting.at),
        )
    }

    @Test
    fun `interest that no posting explains is a break of the interest alone`() {
        val setting = Setting()
        plantMovement(setting, "REPAYMENT", LOAN_MOVEMENT.INTEREST, "-1")

        val broken = interest(setting.at)

        assertEquals(ScheduledProofOutcome.BREAK, broken.outcome)
        assertEquals(1, broken.positionViolations)
        assertEquals(ScheduledProofOutcome.MATCHED, principal(setting.at).outcome)
        assertEquals(
            listOf(
                "INTEREST_NOT_DAYS ${setting.at.version}",
                "MOVEMENTS_NOT_CONTROL ACCRUED_INTEREST_RECEIVABLE",
            ),
            findings(setting.at),
        )
    }

    @Test
    fun `a balance its movements contradict is counted though the ledger agrees`() {
        val setting = Setting()
        database.ownerDsl
            .update(LOAN_BALANCE)
            .set(LOAN_BALANCE.PENALTY_DUE, BigDecimal("11"))
            .where(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(setting.loan))
            .execute()

        val proved = principal(setting.at)

        assertEquals(ScheduledProofOutcome.MATCHED, proved.outcome)
        assertEquals(1, proved.positionViolations)
        assertEquals(listOf("BALANCE_NOT_MOVEMENTS PENALTY"), findings(setting.at))
    }

    @Test
    fun `fees that the ledger did not get are found by the module's own proof`() {
        val setting = Setting()
        plantMovement(setting, "FEE", LOAN_MOVEMENT.FEES, "41")

        assertEquals(1, fees(setting.at))
        assertEquals(
            listOf("BALANCE_NOT_MOVEMENTS FEES", "JOURNAL_NOT_MOVEMENTS FEES_AND_PENALTY"),
            findings(setting.at),
        )
    }

    @Test
    fun `a journal of lending that no movement names is found`() {
        val setting = Setting()
        val dropped =
            database.ownerDsl
                .deleteFrom(LOAN_MOVEMENT)
                .where(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(setting.loan))
                .and(LOAN_MOVEMENT.MOVEMENT_TYPE.eq("PENALTY"))
                .execute()

        assertEquals(1, dropped)
        assertEquals(1, fees(setting.at))
        assertEquals(
            listOf("BALANCE_NOT_MOVEMENTS PENALTY", "JOURNAL_WITHOUT_MOVEMENT"),
            findings(setting.at),
        )
    }

    /** Rewrites [part] of the one movement of [type], as only the schema's owner can. */
    private fun plantMovement(
        setting: Setting,
        type: String,
        part: Field<BigDecimal?>,
        amount: String,
    ) {
        val planted =
            database.ownerDsl
                .update(LOAN_MOVEMENT)
                .set(part, BigDecimal(amount))
                .where(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(setting.loan))
                .and(LOAN_MOVEMENT.MOVEMENT_TYPE.eq(type))
                .execute()
        assertEquals(1, planted)
    }

    private fun principal(at: Office) =
        prove(at, AccountRole.PRINCIPAL, ControlSubledgerKind.LOAN_PRINCIPAL)

    private fun interest(at: Office) =
        prove(
            at,
            AccountRole.INTEREST_RECEIVABLE,
            ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
        )

    /** Asked directly: the sweep adds up every module's, and nothing here made a receipt. */
    private fun fees(at: Office): Int {
        val today = at.tenant.today
        return fees.violations(at.tenant.id, today.minusDays(1), today, MOST_FINDINGS)
    }

    private fun prove(
        at: Office,
        role: AccountRole,
        kind: ControlSubledgerKind,
    ): ScheduledProof =
        control.prove(SweepCandidate(at.tenant.id, at.society.accounts.getValue(role), kind))

    private fun findings(at: Office): List<String> =
        jdbc
            .query(
                Files.readString(Path.of("docs/operations/sql/loan-positions.sql")),
                mapOf("organisation_id" to at.tenant.id),
            ) { row, _ ->
                listOfNotNull(row.getString("finding"), row.getString("part")).joinToString(" ")
            }.sorted()

    private companion object {
        const val MOST_FINDINGS = 100
    }
}
