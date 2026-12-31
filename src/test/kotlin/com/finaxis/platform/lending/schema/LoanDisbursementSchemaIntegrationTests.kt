package com.finaxis.platform.lending.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.LoanDisbursementRecord
import com.finaxis.platform.jooq.tables.references.LOAN_DISBURSEMENT
import com.finaxis.platform.lending.LoanAccountFixture
import org.jooq.DSLContext
import org.jooq.Field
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
 * What `V142` adds (#610; ERD "Payout (#610)"): each constraint refusal by name, and the
 * application role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanDisbursementSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)
    private val at = fixture.office()
    private val loan = fixture.open(at)

    @Test
    fun `a payout adds up and says the one way it went`() {
        val payout = disbursement()
        val refusals =
            listOf<Pair<String, LoanDisbursementRecord.() -> Unit>>(
                "chk_loan_disbursement_tranche" to { trancheNumber = 0 },
                "chk_loan_disbursement_amounts" to { netAmount = BigDecimal("99") },
                "chk_loan_disbursement_amounts" to {
                    chargesAmount = BigDecimal("-1")
                    netAmount = BigDecimal("101")
                },
                "chk_loan_disbursement_channel" to { channel = "CASH" },
                "chk_loan_disbursement_channel" to { channel = null },
                "chk_loan_disbursement_channel" to { payoutId = null },
                "chk_loan_disbursement_channel" to { channel = "SAVINGS" },
                "chk_loan_disbursement_channel" to { depositAccountId = uuidV7() },
                "chk_loan_disbursement_status" to { status = "LOST" },
                "chk_loan_disbursement_returned" to { status = "RETURNED" },
                "chk_loan_disbursement_returned" to { returnedOn = at.tenant.today },
                "chk_loan_disbursement_row_version" to { rowVersion = -1 },
                "uq_loan_disbursement_tranche" to { trancheNumber = 1 },
                "uq_loan_disbursement_payout" to { payoutId = payout.payoutId },
                "fk_loan_disbursement_account" to { loanAccountId = uuidV7() },
            )
        refusals.forEach { (name, change) ->
            assertRefused(name) {
                disbursement {
                    trancheNumber = 2
                    change()
                }
            }
        }
        // All of it may clear an earlier loan, and then nothing goes anywhere.
        disbursement {
            trancheNumber = 2
            clearedAmount = grossAmount
            netAmount = BigDecimal.ZERO
            channel = null
            payoutId = null
        }
        disbursement {
            trancheNumber = 3
            channel = "SAVINGS"
            payoutId = null
            depositAccountId = uuidV7()
        }
    }

    @Test
    fun `the application role marks a payout returned, and changes nothing else`() {
        val mine = LOAN_DISBURSEMENT.ID.eq(disbursement().id)
        val fixed: Map<Field<*>, Any> =
            mapOf(
                LOAN_DISBURSEMENT.NET_AMOUNT to BigDecimal.ONE,
                LOAN_DISBURSEMENT.CHARGES_AMOUNT to BigDecimal.ONE,
                LOAN_DISBURSEMENT.PAYOUT_ID to uuidV7(),
                LOAN_DISBURSEMENT.AUTHORISED_BY to uuidV7(),
            )
        fixed.forEach { (field, value) ->
            assertPrivilegeRefused(field.name) {
                dsl
                    .update(LOAN_DISBURSEMENT)
                    .set(mapOf(field to value))
                    .where(mine)
                    .execute()
            }
        }
        assertPrivilegeRefused("a payout") {
            dsl.deleteFrom(LOAN_DISBURSEMENT).where(mine).execute()
        }
        val returned =
            dsl
                .update(LOAN_DISBURSEMENT)
                .set(LOAN_DISBURSEMENT.STATUS, "RETURNED")
                .set(LOAN_DISBURSEMENT.RETURNED_ON, at.tenant.today)
                .where(mine)
                .execute()
        assertEquals(1, returned)
    }

    /** A payout of 100 to the bank, but for [change]. */
    private fun disbursement(change: LoanDisbursementRecord.() -> Unit = {}) =
        dsl.newRecord(LOAN_DISBURSEMENT).apply {
            organisationId = at.tenant.id
            loanAccountId = loan.id
            trancheNumber = 1
            grossAmount = BigDecimal("100")
            chargesAmount = BigDecimal.ZERO
            clearedAmount = BigDecimal.ZERO
            netAmount = BigDecimal("100")
            channel = "BANK"
            payoutId = uuidV7()
            authorisedBy = at.captor
            status = "PAID"
            createdAt = OffsetDateTime.now()
            updatedAt = OffsetDateTime.now()
            change()
            insert()
        }

    private fun assertRefused(
        constraint: String,
        write: () -> Unit,
    ) {
        val refusal = assertFailsWith<DataAccessException> { write() }
        val cause = generateSequence<Throwable>(refusal) { it.cause }.last { it is PSQLException }
        assertEquals(constraint, (cause as PSQLException).serverErrorMessage?.constraint)
    }
}
