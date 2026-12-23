package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.accounting.support.InjectedCommitFailure
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Approving and reversing a surplus appropriation commit or roll back every effect together
 * (#524, ADR 0018): a failure planted at commit leaves no journal, transition or audit row.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SurplusAppropriationAtomicityIntegrationTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val transactionManager: PlatformTransactionManager,
    jdbcTemplate: JdbcTemplate,
    context: ApplicationContext,
) {
    private val fx = AppropriationFixture(dsl, database.ownerDsl, jdbcTemplate, context)

    /** The act under proof. */
    private enum class Act(
        val action: String,
        val statusAfter: AppropriationStatus,
    ) {
        APPROVE("appropriation.approve", AppropriationStatus.POSTED),
        REVERSE("appropriation.reverse", AppropriationStatus.REVERSED),
    }

    @Test
    fun `an approval whose commit fails on its audit insert leaves none of its effects`() {
        proveRollback("appr-atomic-approve-audit", Act.APPROVE, onAudit = true)
    }

    @Test
    fun `an approval whose commit fails on its journal insert leaves none of its effects`() {
        proveRollback("appr-atomic-approve-journal", Act.APPROVE, onAudit = false)
    }

    @Test
    fun `a reversal whose commit fails on its audit insert leaves it posted`() {
        proveRollback("appr-atomic-reverse-audit", Act.REVERSE, onAudit = true)
    }

    @Test
    fun `a reversal whose commit fails on its journal insert leaves it posted`() {
        proveRollback("appr-atomic-reverse-journal", Act.REVERSE, onAudit = false)
    }

    private fun proveRollback(
        label: String,
        act: Act,
        onAudit: Boolean,
    ) {
        val s = fx.closedYear(label)
        val id = fx.submitted(s).id
        if (act == Act.REVERSE) {
            fx.approve(s, id)
        }
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.appropriationInStatus(id, act.statusAfter.name),
                    FoundationAtomicityProbes.appropriationTransitionLogRows(s.organisationId),
                    FoundationAtomicityProbes.postingRequestRows(s.organisationId),
                    FoundationAtomicityProbes.journalEntryRows(s.organisationId),
                    FoundationAtomicityProbes.journalLineRows(s.organisationId),
                    FoundationAtomicityProbes.journalSequenceValue(s.organisationId),
                    FoundationAtomicityProbes.auditEventRows(
                        s.organisationId,
                        act.action,
                        "SUCCESS",
                    ),
                ),
            )
        val statusBefore = statusOf(id)
        val before = harness.snapshot()
        val run: () -> Unit = {
            if (act == Act.APPROVE) fx.approve(s, id) else fx.reverse(s, id)
        }
        val organisation = "NEW.organisation_id = '${s.organisationId}'"

        val failure =
            InjectedCommitFailure
                .install(
                    owner = database.ownerDataSource,
                    table = if (onAudit) "audit_event" else "journal_entry",
                    whenSql =
                        if (onAudit) {
                            "NEW.action = '${act.action}' AND $organisation"
                        } else {
                            organisation
                        },
                ).use { runCatching { run() }.exceptionOrNull() }

        // Without this, an earlier refusal would leave the probes unchanged for the wrong reason.
        assertTrue(
            generateSequence(failure) { it.cause }.any {
                it.message?.contains(InjectedCommitFailure.MARKER) == true
            },
            "the ${act.name} must have failed at the injected commit, not earlier: $failure",
        )
        assertEquals(before, harness.snapshot(), "a failed commit takes every effect with it")
        assertEquals(statusBefore, statusOf(id))

        // The control: with the injection removed the same act commits, and every probe moves.
        run()
        val after = harness.snapshot()
        assertEquals(act.statusAfter, statusOf(id))
        assertTrue(
            before.all { (probe, value) -> after.getValue(probe) > value },
            "every probe advanced on the one ${act.name}: $before -> $after",
        )
    }

    private fun statusOf(id: UUID): AppropriationStatus =
        AppropriationStatus.valueOf(
            dsl
                .select(SURPLUS_APPROPRIATION.STATUS)
                .from(SURPLUS_APPROPRIATION)
                .where(SURPLUS_APPROPRIATION.ID.eq(id))
                .fetchSingle(SURPLUS_APPROPRIATION.STATUS)!!,
        )
}
