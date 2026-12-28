package com.finaxis.platform.deposits.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.jooq.tables.records.DepositTermRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.DEPOSIT_TERM
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.OffsetDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What the database itself keeps true of the terms of fixed and call deposits (`V133`), and what
 * the application's role may not rewrite.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DepositTermSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `a fixed deposit has its months and last day, a call deposit its notice`() {
        val place = placing()
        listOf<DepositTermRecord.() -> Unit>(
            { termMonths = null },
            {
                maturesOn = null
                instruction = null
            },
            { calledOn = placedOn },
            {
                callNoticeDays = 7
                instruction = "PAY_OUT"
            },
        ).forEach { assertRefused("chk_deposit_term_length") { place(it) } }
        assertRefused("chk_deposit_term_length") {
            place {
                call()
                calledOn = placedOn
            }
        }
        assertRefused("chk_deposit_term_dates") { place { maturesOn = placedOn } }
        assertRefused("chk_deposit_term_principal") { place { principal = BigDecimal.ZERO } }
        assertRefused("chk_deposit_term_rate") { place { ratePercent = BigDecimal("101") } }
        assertRefused("chk_deposit_term_family") { place { depositFamily = "BOSA" } }
        place { call() }
        assertRefused("uq_deposit_term_running") { place { } }
    }

    @Test
    fun `what becomes of the money is said for a term with a last day, and whole`() {
        val place = placing()
        assertRefused("chk_deposit_term_instruction") { place { instruction = null } }
        assertRefused("chk_deposit_term_instruction") { place { instruction = "KEEP" } }
        assertRefused("chk_deposit_term_instruction") {
            place {
                call()
                calledOn = placedOn
                maturesOn = placedOn!!.plusDays(7)
                instruction = "ROLL_ALL"
            }
        }
        assertRefused("chk_deposit_term_transfer_to") { place { instruction = "TRANSFER" } }
        assertRefused("chk_deposit_term_transfer_to") {
            place {
                instruction = "TRANSFER"
                transferToAccountId = depositAccountId
            }
        }
        assertRefused("chk_deposit_term_signed_by") { place { signedBy = arrayOf(uuidV7()) } }
        place { instruction = "PAY_OUT" }
    }

    @Test
    fun `a term that ended says when, and what ending it early cost`() {
        val place = placing()
        assertRefused("chk_deposit_term_status") { place { status = "ENDED" } }
        assertRefused("chk_deposit_term_status") { place { endedOn = placedOn } }
        assertRefused("chk_deposit_term_status") {
            place {
                status = "ENDED_EARLY"
                endedOn = placedOn
            }
        }
        val over =
            place {
                status = "ROLLED"
                endedOn = maturesOn
            }
        val next = place { rolledFromTermId = over.id }
        listOf(
            "UPDATE deposit_term SET rate_percent = 99 WHERE id = '${next.id}'",
            "UPDATE deposit_term SET principal = 1 WHERE id = '${next.id}'",
            "UPDATE deposit_term SET placed_on = '2093-05-01' WHERE id = '${next.id}'",
            "DELETE FROM deposit_term WHERE id = '${over.id}'",
        ).forEach { sql -> assertPrivilegeRefused(sql) { dsl.execute(sql) } }
    }

    private fun DepositTermRecord.call() {
        termMonths = null
        callNoticeDays = 7
        maturesOn = null
        instruction = null
    }

    /** Writes a fixed deposit's term of one month, changed as asked, on one account. */
    private fun placing(): Placing {
        val society = fixture.society()
        val account = fixture.openSavings(society, fixture.member(society, "M-0001"))
        val version =
            dsl
                .fetchSingle(
                    DEPOSIT_PRODUCT_VERSION,
                    DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID.eq(society.savings),
                ).id
        return Placing { change ->
            dsl.newRecord(DEPOSIT_TERM).apply {
                organisationId = society.id
                depositAccountId = account
                depositFamily = "FOSA"
                depositProductVersionId = version
                principal = BigDecimal("1000")
                ratePercent = BigDecimal.TEN
                dayCount = "ACTUAL_365"
                earlyInterestPercent = BigDecimal("50")
                termMonths = 1
                placedOn = society.today
                maturesOn = society.today.plusMonths(1)
                instruction = "ROLL_ALL"
                status = "RUNNING"
                createdAt = OffsetDateTime.now()
                updatedAt = OffsetDateTime.now()
                change()
                insert()
            }
        }
    }

    private fun assertRefused(
        constraint: String,
        write: () -> Unit,
    ) {
        val refusal = assertFailsWith<DataAccessException> { write() }
        val cause =
            generateSequence<Throwable>(refusal) { it.cause }
                .filterIsInstance<PSQLException>()
                .first()
        assertEquals(constraint, cause.serverErrorMessage?.constraint)
    }

    /** Writes a term, changed as asked. */
    private fun interface Placing {
        operator fun invoke(change: DepositTermRecord.() -> Unit): DepositTermRecord
    }
}
