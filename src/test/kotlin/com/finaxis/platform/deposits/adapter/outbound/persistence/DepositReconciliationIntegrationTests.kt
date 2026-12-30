package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProofOutcome
import com.finaxis.platform.accounting.application.reconciliation.SweepCandidate
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The daily proof of the two deposit control accounts over real receipts (#591): a mismatch in one
 * family is found there and nowhere else, and the operator's query names what the proof counts, run
 * from its file as an operator would run it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DepositReconciliationIntegrationTests(
    private val dsl: DSLContext,
    private val proof: ControlAccountScheduledProof,
    private val database: IsolatedPostgresDatabase,
    private val jdbc: NamedParameterJdbcTemplate,
    context: ApplicationContext,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    /** A member with money in both families. */
    private inner class Setting {
        val society = fixture.society()
        private val member = fixture.member(society, "M-0001")
        val savings = fixture.openSavings(society, member)
        val deposits: UUID

        init {
            fixture.contribute(society, member, "1500")
            fixture.credit(society, member, CreditTarget.Account(savings), "500")
            val own =
                DEPOSIT_ACCOUNT.MEMBER_ID.eq(member).and(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY.eq("BOSA"))
            deposits = dsl.fetchSingle(DEPOSIT_ACCOUNT, own).id!!
        }
    }

    @Test
    fun `receipts agree with both control accounts, and the query returns nothing`() {
        val society = Setting().society

        listOf(bosa(society), savings(society)).forEach {
            assertEquals(ScheduledProofOutcome.MATCHED, it.outcome)
            assertEquals(0, it.positionViolations)
        }
        assertEquals(emptyList(), findings(society))
    }

    @Test
    fun `a mismatch in one family is a break there and leaves the other matched`() {
        val setting = Setting()
        database.ownerDsl
            .update(DEPOSIT_MOVEMENT)
            .set(DEPOSIT_MOVEMENT.AMOUNT, BigDecimal("1400"))
            .where(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(setting.deposits))
            .execute()

        val broken = bosa(setting.society)
        val sound = savings(setting.society)

        assertEquals(ScheduledProofOutcome.BREAK, broken.outcome)
        assertEquals(1, broken.positionViolations)
        assertEquals(ScheduledProofOutcome.MATCHED, sound.outcome)
        assertEquals(0, sound.positionViolations)
        assertEquals(
            listOf("BOSA BALANCE_NOT_MOVEMENTS", "BOSA MOVEMENTS_NOT_CONTROL"),
            findings(setting.society),
        )
    }

    @Test
    fun `a balance its movements contradict is counted though the ledger agrees`() {
        val setting = Setting()
        database.ownerDsl
            .update(DEPOSIT_BALANCE)
            .set(DEPOSIT_BALANCE.LEDGER_BALANCE, BigDecimal("501"))
            .where(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(setting.savings))
            .execute()

        val proved = savings(setting.society)

        assertEquals(ScheduledProofOutcome.MATCHED, proved.outcome)
        assertEquals(1, proved.positionViolations)
        assertEquals(0, bosa(setting.society).positionViolations)
        assertEquals(listOf("FOSA BALANCE_NOT_MOVEMENTS"), findings(setting.society))
    }

    @Test
    fun `an account that holds less than is pledged of it is counted, but not for a legal order`() {
        val setting = Setting()
        plantHold(setting, "LEGAL")
        assertEquals(0, savings(setting.society).positionViolations)

        plantHold(setting, "LOAN_COLLATERAL")

        assertEquals(1, savings(setting.society).positionViolations)
        assertEquals(listOf("FOSA PLEDGED_ABOVE_BALANCE"), findings(setting.society))
    }

    /** A hold of more than the savings account has, which the service would refuse. */
    private fun plantHold(
        setting: Setting,
        kind: String,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(DEPOSIT_HOLD)
            .set(DEPOSIT_HOLD.ORGANISATION_ID, setting.society.id)
            .set(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID, setting.savings)
            .set(DEPOSIT_HOLD.HOLD_KIND, kind)
            .set(DEPOSIT_HOLD.AMOUNT, BigDecimal("501"))
            .set(DEPOSIT_HOLD.OBLIGATION_REFERENCE, "planted-${uuidV7()}")
            .set(DEPOSIT_HOLD.STATUS, "ACTIVE")
            .set(DEPOSIT_HOLD.CREATED_AT, now)
            .set(DEPOSIT_HOLD.UPDATED_AT, now)
            .execute()
    }

    private fun bosa(society: Society) =
        prove(society, AccountRole.MEMBER_DEPOSITS, ControlSubledgerKind.MEMBER_DEPOSITS)

    private fun savings(society: Society) =
        prove(society, AccountRole.SAVINGS_DEPOSITS, ControlSubledgerKind.SAVINGS_DEPOSITS)

    private fun prove(
        society: Society,
        role: AccountRole,
        kind: ControlSubledgerKind,
    ): ScheduledProof =
        proof.prove(SweepCandidate(society.id, society.tenant.accounts.getValue(role), kind))

    private fun findings(society: Society): List<String> =
        jdbc.query(
            Files.readString(Path.of("docs/operations/sql/deposit-positions.sql")),
            mapOf("organisation_id" to society.id),
        ) { row, _ -> "${row.getString("deposit_family")} ${row.getString("finding")}" }
}
