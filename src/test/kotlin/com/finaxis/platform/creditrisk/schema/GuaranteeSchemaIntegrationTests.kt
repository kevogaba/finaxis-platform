package com.finaxis.platform.creditrisk.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.GuaranteeLienRecord
import com.finaxis.platform.jooq.tables.records.GuaranteeMovementRecord
import com.finaxis.platform.jooq.tables.records.GuaranteeRecord
import com.finaxis.platform.jooq.tables.references.GUARANTEE
import com.finaxis.platform.jooq.tables.references.GUARANTEE_LIEN
import com.finaxis.platform.jooq.tables.references.GUARANTEE_MOVEMENT
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.depositOf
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What `V150` adds (#625; ERD "Guarantees"): each constraint refusal by name, and the application
 * role's privileges, through the application's own connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class GuaranteeSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = LoanAccountFixture(context, dsl, database)
    private val at = fixture.office()
    private val loan = fixture.open(at)
    private val guarantor = fixture.lending.member(at.tenant)

    @Test
    fun `a guarantee names two members, a loan and an amount`() {
        refuseGuarantees(
            "chk_guarantee_not_self" to { guarantorMemberId = loan.memberId },
            "chk_guarantee_subject" to { loanAccountId = null },
            "chk_guarantee_currency" to { currencyCode = "kes" },
            "chk_guarantee_amount" to { amount = BigDecimal.ZERO },
            "chk_guarantee_release_rule" to { releaseRule = "NEVER" },
            "chk_guarantee_row_version" to { rowVersion = -1 },
            "fk_guarantee_guarantor" to { guarantorMemberId = uuidV7() },
            "fk_guarantee_loan" to { loanAccountId = uuidV7() },
            "fk_guarantee_application" to { loanApplicationId = uuidV7() },
            "fk_guarantee_acknowledgement" to { memberAcknowledgementId = uuidV7() },
            "fk_guarantee_replaces" to { replacesGuaranteeId = uuidV7() },
        )
        val own = uuidV7()
        assertRefused("chk_guarantee_replaces") {
            guarantee {
                id = own
                replacesGuaranteeId = own
            }
        }
    }

    @Test
    fun `what a guarantee stands for fits its state`() {
        refuseGuarantees(
            "chk_guarantee_status" to { status = "LOST" },
            "chk_guarantee_secured_principal" to { securedPrincipal = BigDecimal.TEN },
            "chk_guarantee_secured_principal" to {
                active()
                securedPrincipal = null
            },
            "chk_guarantee_exposure" to { exposure = BigDecimal.ONE },
            "chk_guarantee_exposure" to {
                active()
                exposure = BigDecimal("501")
            },
            "chk_guarantee_shortfall" to {
                active()
                shortfall = BigDecimal("501")
            },
            "chk_guarantee_dates" to { activatedOn = at.tenant.today },
            "chk_guarantee_dates" to {
                active()
                endedOn = at.tenant.today
            },
        )
    }

    @Test
    fun `a proposer who approves their own change says so`() {
        refuseGuarantees(
            "chk_guarantee_proposal" to { proposedBy = at.captor },
            "chk_guarantee_approval" to { approvedBy = at.captor },
            "chk_guarantee_approval" to { decided(by = at.captor, own = false) },
            "chk_guarantee_approval" to { decided(by = uuidV7(), own = true) },
        )
        guarantee { decided(by = at.captor, own = true) }
    }

    @Test
    fun `a member stands for a loan once, and is replaced by one at a time`() {
        val first = guarantee()
        assertRefused("uq_guarantee_live_loan") { guarantee() }
        val others = List(2) { fixture.lending.member(at.tenant) }
        guarantee {
            guarantorMemberId = others.first()
            replacesGuaranteeId = first.id
        }
        assertRefused("uq_guarantee_live_replacement") {
            guarantee {
                guarantorMemberId = others.last()
                replacesGuaranteeId = first.id
            }
        }
        guarantee {
            guarantorMemberId = others.last()
            status = "CANCELLED"
            replacesGuaranteeId = first.id
        }
    }

    @Test
    fun `a lien names its hold, and a movement goes one way`() {
        val mine = guarantee { active() }
        val account = dsl.depositOf(at, guarantor, "BOSA", "900")
        assertRefused("chk_guarantee_lien_reference") {
            lien(mine, account) { holdReference = "elsewhere" }
        }
        assertRefused("chk_guarantee_lien_amount") {
            lien(mine, account) { amount = BigDecimal.ONE.negate() }
        }
        lien(mine, account)
        assertRefused("uq_guarantee_lien_account") { lien(mine, account) }

        listOf<Pair<String, GuaranteeMovementRecord.() -> Unit>>(
            "chk_guarantee_movement_amount" to { movementType = "LOST" },
            "chk_guarantee_movement_amount" to { amount = BigDecimal.ONE.negate() },
            "chk_guarantee_movement_amount" to { movementType = "RELEASED" },
            "chk_guarantee_movement_exposure" to { exposureAfter = BigDecimal.ONE.negate() },
            "fk_guarantee_movement_loan_movement" to { loanMovementId = uuidV7() },
        ).forEach { (name, change) -> assertRefused(name) { movement(mine, change) } }
        movement(mine)
    }

    @Test
    fun `the application role changes how a guarantee goes, never what was agreed`() {
        val mine = guarantee { active() }
        val kept = movement(mine)
        val fixed: Map<Field<*>, Any> =
            mapOf(
                GUARANTEE.AMOUNT to BigDecimal.ONE,
                GUARANTEE.GUARANTOR_MEMBER_ID to uuidV7(),
                GUARANTEE.RELEASE_RULE to "ON_PAYOFF",
                GUARANTEE.REPLACES_GUARANTEE_ID to uuidV7(),
            )
        fixed.forEach { (field, value) ->
            assertPrivilegeRefused(field.name) {
                dsl
                    .update(GUARANTEE)
                    .set(mapOf(field to value))
                    .where(GUARANTEE.ID.eq(mine.id))
                    .execute()
            }
        }
        assertPrivilegeRefused("a guarantee") {
            dsl.deleteFrom(GUARANTEE).where(GUARANTEE.ID.eq(mine.id)).execute()
        }
        assertPrivilegeRefused("a movement") {
            dsl
                .update(GUARANTEE_MOVEMENT)
                .set(GUARANTEE_MOVEMENT.AMOUNT, BigDecimal.ONE)
                .where(GUARANTEE_MOVEMENT.ID.eq(kept.id))
                .execute()
        }
    }

    private fun refuseGuarantees(vararg refusals: Pair<String, GuaranteeRecord.() -> Unit>) =
        refusals.forEach { (name, change) -> assertRefused(name) { guarantee(change) } }

    private fun GuaranteeRecord.active() {
        status = "ACTIVE"
        activatedOn = at.tenant.today
        securedPrincipal = BigDecimal("12000")
        exposure = BigDecimal("500")
    }

    private fun GuaranteeRecord.decided(
        by: UUID,
        own: Boolean,
    ) {
        proposedBy = at.captor
        proposedAt = OffsetDateTime.now()
        approvedBy = by
        approvedAt = OffsetDateTime.now()
        selfApproved = own
    }

    /** A member asked to stand for 500 of the loan, but for [change]. */
    private fun guarantee(change: GuaranteeRecord.() -> Unit = {}): GuaranteeRecord =
        dsl.newRecord(GUARANTEE).apply {
            organisationId = at.tenant.id
            guarantorMemberId = guarantor
            borrowerMemberId = loan.memberId
            loanAccountId = loan.id
            branchId = loan.branchId
            currencyCode = "KES"
            amount = BigDecimal("500")
            releaseRule = "PRO_RATA"
            status = "REQUESTED"
            createdAt = OffsetDateTime.now()
            updatedAt = OffsetDateTime.now()
            change()
            insert()
        }

    private fun lien(
        of: GuaranteeRecord,
        account: UUID,
        change: GuaranteeLienRecord.() -> Unit = {},
    ): GuaranteeLienRecord =
        dsl.newRecord(GUARANTEE_LIEN).apply {
            organisationId = at.tenant.id
            guaranteeId = of.id
            depositAccountId = account
            holdReference = "${of.id}:$account"
            amount = BigDecimal("500")
            createdAt = OffsetDateTime.now()
            updatedAt = OffsetDateTime.now()
            change()
            insert()
        }

    private fun movement(
        of: GuaranteeRecord,
        change: GuaranteeMovementRecord.() -> Unit = {},
    ): GuaranteeMovementRecord =
        dsl.newRecord(GUARANTEE_MOVEMENT).apply {
            organisationId = at.tenant.id
            guaranteeId = of.id
            movementType = "PLACED"
            amount = BigDecimal("500")
            exposureAfter = BigDecimal("500")
            valueDate = at.tenant.today
            createdAt = OffsetDateTime.now()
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
