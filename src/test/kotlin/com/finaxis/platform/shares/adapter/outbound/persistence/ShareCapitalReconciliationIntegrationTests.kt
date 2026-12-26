package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProofOutcome
import com.finaxis.platform.accounting.application.reconciliation.SweepCandidate
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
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
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The daily proof of the share capital control account over real contributions (#557), and the
 * operator's query that names what it finds, run from its file as an operator would run it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ShareCapitalReconciliationIntegrationTests(
    private val dsl: DSLContext,
    private val proof: ControlAccountScheduledProof,
    private val database: IsolatedPostgresDatabase,
    private val jdbc: NamedParameterJdbcTemplate,
    context: ApplicationContext,
) {
    private val fixture = ShareAccountFixture(context, dsl, database)

    @Test
    fun `contributions agree with the control account, and the query returns nothing`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        fixture.contribute(society, member, "1500")
        fixture.contribute(society, member, "500")

        val proved = prove(society)

        assertEquals(ScheduledProofOutcome.MATCHED, proved.outcome)
        assertEquals(0, proved.positionViolations)
        assertEquals(emptyList(), findings(society))
    }

    @Test
    fun `a balance its movements contradict is counted though the ledger agrees`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        fixture.contribute(society, member, "1500")
        database.ownerDsl
            .update(SHARE_BALANCE)
            .set(SHARE_BALANCE.PAID_AMOUNT, BigDecimal("1501"))
            .where(SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(accountOf(member)))
            .execute()

        val proved = prove(society)

        // The movements still match the ledger; the balance and the total of balances do not.
        assertEquals(ScheduledProofOutcome.MATCHED, proved.outcome)
        assertEquals(2, proved.positionViolations)
        assertEquals(listOf("BALANCE_NOT_MOVEMENTS", "TOTAL_NOT_BALANCES"), findings(society))
    }

    @Test
    fun `a total that is gone is counted while members hold shares`() {
        val society = fixture.society()
        fixture.contribute(society, fixture.member(society, "M-0001"), "1500")
        database.ownerDsl
            .deleteFrom(SHARE_CAPITAL_TOTAL)
            .where(SHARE_CAPITAL_TOTAL.ORGANISATION_ID.eq(society.id))
            .execute()

        assertEquals(1, prove(society).positionViolations)
        assertEquals(listOf("TOTAL_NOT_BALANCES", "TOTAL_NOT_CONTROL"), findings(society))
    }

    @Test
    fun `a movement the ledger does not hold is a break`() {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        fixture.contribute(society, member, "1500")
        database.ownerDsl
            .update(SHARE_MOVEMENT)
            .set(SHARE_MOVEMENT.AMOUNT, BigDecimal("1400"))
            .where(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(accountOf(member)))
            .execute()

        val proved = prove(society)

        assertEquals(ScheduledProofOutcome.BREAK, proved.outcome)
        assertEquals(1, proved.positionViolations)
        assertEquals(listOf("BALANCE_NOT_MOVEMENTS"), findings(society))
    }

    private fun prove(society: Society): ScheduledProof =
        proof.prove(
            SweepCandidate(
                society.id,
                society.tenant.accounts.getValue(AccountRole.SHARE_CAPITAL),
                ControlSubledgerKind.SHARE_CAPITAL,
            ),
        )

    private fun findings(society: Society): List<String> =
        jdbc.query(
            Files.readString(Path.of("docs/operations/sql/share-capital-positions.sql")),
            mapOf("organisation_id" to society.id),
        ) { row, _ -> row.getString("finding") }

    private fun accountOf(member: UUID): UUID =
        dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(member)).id!!
}
