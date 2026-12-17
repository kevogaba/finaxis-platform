package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * `V56` (#449): the balance-watch tag's shape CHECKs and every constraint of
 * `balance_watch_threshold` refuse the row they exist for, by name, and the application role keeps
 * exactly the privileges the migration grants. Inserted through the application's own connection,
 * which holds `INSERT` on every column, so each refusal is the constraint's and not a privilege's.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BalanceWatchSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `a tag is accepted only on a postable non-control asset or liability account`() {
        val tenant = fixture.createTenant("watch-tag")
        val organisationId = tenant.organisationId

        tag(tenant.debitAccountId, "SUSPENSE")
        tag(tenant.creditAccountId, "CLEARING")
        tag(tenant.debitAccountId, null)

        assertViolates("chk_gl_account_balance_watch") { tag(tenant.debitAccountId, "OTHER") }
        val expense = fixture.insertAccount(organisationId, "5990", "EXPENSE")
        assertViolates("chk_gl_account_balance_watch_shape") { tag(expense, "SUSPENSE") }
        val control =
            fixture.insertControlAccount(
                organisationId,
                "1990",
                "ASSET",
                ControlSubledgerKind.entries.first(),
            )
        assertViolates("chk_gl_account_balance_watch_shape") { tag(control, "CLEARING") }
        val header = fixture.insertAccount(organisationId, "1900", "ASSET")
        dsl.execute(
            "UPDATE public.gl_account SET account_usage = 'HEADER' WHERE id = ?",
            header,
        )
        assertViolates("chk_gl_account_balance_watch_shape") { tag(header, "SUSPENSE") }
    }

    @Test
    fun `each decided state is accepted and the checks refuse the rest`() {
        val organisationId = fixture.createTenant("watch-threshold").organisationId
        threshold(organisationId, kind = "SUSPENSE")
        threshold(organisationId, kind = "CLEARING", status = "APPROVED", decidedBy = CHECKER)
        threshold(organisationId, status = "SUPERSEDED", decidedBy = CHECKER)
        threshold(organisationId, status = "REJECTED", decidedBy = CHECKER, reason = "Too wide")
        threshold(organisationId, status = "WITHDRAWN", decidedBy = MAKER)

        assertViolates("chk_balance_watch_threshold_kind") {
            threshold(organisationId, kind = "OTHER")
        }
        assertViolates("chk_balance_watch_threshold_amount") {
            threshold(organisationId, amount = BigDecimal("-0.01"))
        }
        assertViolates("chk_balance_watch_threshold_status") {
            threshold(organisationId, status = "RETIRED", decidedBy = CHECKER)
        }
        assertViolates("chk_balance_watch_threshold_decision") {
            threshold(organisationId, status = "APPROVED")
        }
        assertViolates("chk_balance_watch_threshold_second_actor") {
            threshold(organisationId, status = "APPROVED", decidedBy = MAKER)
        }
        assertViolates("chk_balance_watch_threshold_withdrawn_by_proposer") {
            threshold(organisationId, status = "WITHDRAWN", decidedBy = CHECKER)
        }
        assertViolates("chk_balance_watch_threshold_decision_reason") {
            threshold(organisationId, status = "REJECTED", decidedBy = CHECKER)
        }
        assertViolates("chk_balance_watch_threshold_decision_reason") {
            threshold(organisationId, status = "REJECTED", decidedBy = CHECKER, reason = "  ")
        }
    }

    @Test
    fun `at most one approved and one pending threshold per tenant and kind`() {
        val organisationId = fixture.createTenant("watch-unique").organisationId
        threshold(organisationId, status = "APPROVED", decidedBy = CHECKER)
        assertViolates("uq_balance_watch_threshold_approved") {
            threshold(organisationId, status = "APPROVED", decidedBy = CHECKER)
        }
        threshold(organisationId)
        assertViolates("uq_balance_watch_threshold_pending") { threshold(organisationId) }
        // Another kind is another key, and a superseded row does not count.
        threshold(organisationId, kind = "CLEARING")
        threshold(organisationId, status = "SUPERSEDED", decidedBy = CHECKER)
    }

    @Test
    fun `the application role may write the decision columns and nothing else`() {
        val organisationId = fixture.createTenant("watch-privileges").organisationId
        val id = threshold(organisationId)

        listOf("threshold_amount = 1", "watch_kind = 'CLEARING'", "proposed_by = '$CHECKER'")
            .forEach { assignment ->
                assertPrivilegeRefused("updating $assignment") {
                    dsl.execute(
                        "UPDATE public.balance_watch_threshold SET $assignment WHERE id = ?",
                        id,
                    )
                }
            }
        assertPrivilegeRefused("deleting a threshold") {
            dsl.execute("DELETE FROM public.balance_watch_threshold WHERE id = ?", id)
        }
        dsl.execute(
            "UPDATE public.balance_watch_threshold SET status = 'WITHDRAWN', decided_by = ?, " +
                "decided_at = now(), updated_at = now() WHERE id = ?",
            MAKER,
            id,
        )
    }

    private fun tag(
        accountId: UUID,
        kind: String?,
    ) {
        dsl.execute("UPDATE public.gl_account SET balance_watch = ? WHERE id = ?", kind, accountId)
    }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun threshold(
        organisationId: UUID,
        kind: String = "SUSPENSE",
        amount: BigDecimal = BigDecimal("1000"),
        status: String = "PENDING",
        decidedBy: UUID? = null,
        reason: String? = null,
    ): UUID {
        val now = OffsetDateTime.now()
        val decidedAt = if (decidedBy == null) null else now
        return checkNotNull(
            dsl
                .resultQuery(
                    "INSERT INTO public.balance_watch_threshold (organisation_id, watch_kind, " +
                        "threshold_amount, status, proposed_by, proposed_at, decided_by, " +
                        "decided_at, decision_reason, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?::timestamptz, ?::uuid, ?::timestamptz, ?, " +
                        "?::timestamptz, ?::timestamptz) RETURNING id",
                    organisationId,
                    kind,
                    amount,
                    status,
                    MAKER,
                    now,
                    decidedBy,
                    decidedAt,
                    reason,
                    now,
                    now,
                ).fetchOne(0, UUID::class.java),
        )
    }

    private companion object {
        val MAKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
        val CHECKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000b2")
    }
}
