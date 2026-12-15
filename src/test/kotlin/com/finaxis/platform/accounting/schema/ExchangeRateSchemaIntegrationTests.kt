package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/**
 * `V53` (#444, ADR 0054): every constraint of `exchange_rate` and `exchange_rate_tolerance`
 * refuses the row it exists for, by name, and the application role keeps exactly the privileges
 * the migration grants (`SELECT`, `INSERT` and `UPDATE` on the decision columns only).
 *
 * Inserted through the application's own connection, which holds `INSERT` on every column, so each
 * refusal is the constraint's and not a privilege's.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ExchangeRateSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `a pending rate and each decided state are accepted`() {
        val organisationId = fixture.createTenant("rate-sound").organisationId
        rate(organisationId, day = 1)
        rate(organisationId, day = 2, status = "APPROVED", decidedBy = CHECKER)
        rate(organisationId, day = 3, status = "SUPERSEDED", decidedBy = CHECKER)
        rate(organisationId, day = 4, status = "REJECTED", decidedBy = CHECKER, reason = "Typo")
        rate(organisationId, day = 5, status = "WITHDRAWN", decidedBy = MAKER)

        assertEquals(
            5L,
            dsl.fetchValue(
                "SELECT count(*) FROM public.exchange_rate WHERE organisation_id = ?",
                organisationId,
            ),
        )
    }

    @Test
    fun `at most one approved and one pending rate per key`() {
        val organisationId = fixture.createTenant("rate-unique").organisationId
        rate(organisationId, status = "APPROVED", decidedBy = CHECKER)
        assertViolates("uq_exchange_rate_approved") {
            rate(organisationId, status = "APPROVED", decidedBy = CHECKER)
        }
        rate(organisationId)
        assertViolates("uq_exchange_rate_pending") { rate(organisationId) }
        // Another currency, type or day is another key, and a superseded row does not count.
        rate(organisationId, currency = "EUR", status = "APPROVED", decidedBy = CHECKER)
        rate(organisationId, type = "CLOSING", status = "APPROVED", decidedBy = CHECKER)
        rate(organisationId, status = "SUPERSEDED", decidedBy = CHECKER)
    }

    @Test
    fun `a rate is positive, foreign and of a known type and status`() {
        val organisationId = fixture.createTenant("rate-shape").organisationId
        assertViolates("chk_exchange_rate_positive") {
            rate(organisationId, value = BigDecimal.ZERO)
        }
        assertViolates("chk_exchange_rate_currency") {
            rate(organisationId, currency = "KES", functional = "KES")
        }
        assertViolates("chk_exchange_rate_currency") { rate(organisationId, currency = "usd") }
        assertViolates("chk_exchange_rate_type") { rate(organisationId, type = "SPOT") }
        assertViolates("chk_exchange_rate_status") {
            rate(organisationId, status = "RETIRED", decidedBy = CHECKER)
        }
    }

    @Test
    fun `the decision is whole, the proposer never decides and only the proposer withdraws`() {
        val organisationId = fixture.createTenant("rate-actors").organisationId
        assertViolates("chk_exchange_rate_decision") { rate(organisationId, decidedBy = CHECKER) }
        assertViolates("chk_exchange_rate_decision") { rate(organisationId, status = "APPROVED") }
        assertViolates("chk_exchange_rate_second_actor") {
            rate(organisationId, status = "APPROVED", decidedBy = MAKER)
        }
        assertViolates("chk_exchange_rate_second_actor") {
            rate(organisationId, status = "REJECTED", decidedBy = MAKER, reason = "Mine")
        }
        assertViolates("chk_exchange_rate_withdrawn_by_proposer") {
            rate(organisationId, status = "WITHDRAWN", decidedBy = CHECKER)
        }
        assertViolates("chk_exchange_rate_decision_reason") {
            rate(organisationId, status = "REJECTED", decidedBy = CHECKER)
        }
        assertViolates("chk_exchange_rate_decision_reason") {
            rate(organisationId, status = "APPROVED", decidedBy = CHECKER, reason = "Fine")
        }
        assertViolates("chk_exchange_rate_decision_reason") {
            rate(organisationId, status = "REJECTED", decidedBy = CHECKER, reason = " ")
        }
    }

    @Test
    fun `a tolerance is a bounded band and one approved default per tenant`() {
        val organisationId = fixture.createTenant("tolerance-shape").organisationId
        tolerance(organisationId, status = "APPROVED", decidedBy = CHECKER)
        assertViolates("uq_exchange_rate_tolerance_approved") {
            tolerance(organisationId, status = "APPROVED", decidedBy = CHECKER)
        }
        tolerance(organisationId)
        assertViolates("uq_exchange_rate_tolerance_pending") { tolerance(organisationId) }
        // A currency's override is its own key.
        tolerance(organisationId, currency = "USD", status = "APPROVED", decidedBy = CHECKER)
        assertViolates("chk_exchange_rate_tolerance_bps") {
            tolerance(organisationId, currency = "EUR", bps = 10_001)
        }
        assertViolates("chk_exchange_rate_tolerance_bps") {
            tolerance(organisationId, currency = "EUR", bps = -1)
        }
        assertViolates("chk_exchange_rate_tolerance_age") {
            tolerance(organisationId, currency = "EUR", ageDays = 32)
        }
        assertViolates("chk_exchange_rate_tolerance_currency") {
            tolerance(organisationId, currency = "eur")
        }
    }

    @Test
    fun `a tolerance's decisions and retirement are made by another person`() {
        val organisationId = fixture.createTenant("tolerance-actors").organisationId
        assertViolates("chk_exchange_rate_tolerance_second_actor") {
            tolerance(organisationId, status = "APPROVED", decidedBy = MAKER)
        }
        assertViolates("chk_exchange_rate_tolerance_withdrawn_by_proposer") {
            tolerance(organisationId, status = "WITHDRAWN", decidedBy = CHECKER)
        }
        assertViolates("chk_exchange_rate_tolerance_retirement") {
            tolerance(organisationId, status = "RETIRED", decidedBy = CHECKER)
        }
        assertViolates("chk_exchange_rate_tolerance_retirement") {
            tolerance(
                organisationId,
                status = "RETIRED",
                decidedBy = CHECKER,
                retiredBy = CHECKER,
            )
        }
        // Approved by one person, retired by a different one: sound.
        tolerance(organisationId, status = "RETIRED", decidedBy = CHECKER, retiredBy = THIRD)
    }

    @Test
    fun `the application cannot rewrite a proposal or delete a rate`() {
        val organisationId = fixture.createTenant("rate-privileges").organisationId
        val id = rate(organisationId)
        listOf("functional_per_unit_rate = 2", "currency_code = 'EUR'", "proposed_by = '$CHECKER'")
            .forEach { assignment ->
                assertPrivilegeRefused("updating $assignment") {
                    dsl.execute("UPDATE public.exchange_rate SET $assignment WHERE id = ?", id)
                }
            }
        assertPrivilegeRefused("deleting a rate") {
            dsl.execute("DELETE FROM public.exchange_rate WHERE id = ?", id)
        }
        val toleranceId = tolerance(organisationId)
        assertPrivilegeRefused("rewriting a tolerance") {
            dsl.execute(
                "UPDATE public.exchange_rate_tolerance SET tolerance_bps = 1 WHERE id = ?",
                toleranceId,
            )
        }
        // The decision columns are the application's to write, and a FOR UPDATE read with them.
        dsl.execute(
            "UPDATE public.exchange_rate SET status = 'WITHDRAWN', decided_by = ?, " +
                "decided_at = now(), updated_at = now() WHERE id = ?",
            MAKER,
            id,
        )
    }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun rate(
        organisationId: UUID,
        day: Int = 1,
        currency: String = "USD",
        functional: String = "KES",
        type: String = "DAILY",
        value: BigDecimal = BigDecimal("129.5"),
        status: String = "PENDING",
        decidedBy: UUID? = null,
        reason: String? = null,
    ): UUID {
        val now = OffsetDateTime.now()
        return checkNotNull(
            dsl
                .resultQuery(
                    "INSERT INTO public.exchange_rate (organisation_id, currency_code, " +
                        "functional_currency_code, rate_type, rate_date, " +
                        "functional_per_unit_rate, status, proposed_by, proposed_at, " +
                        "decided_by, decided_at, " +
                        "decision_reason, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, ?::uuid, " +
                        "?::timestamptz, ?::text, ?::timestamptz, ?::timestamptz) RETURNING id",
                    organisationId,
                    currency,
                    functional,
                    type,
                    LocalDate.of(2026, 8, day),
                    value,
                    status,
                    MAKER,
                    now,
                    decidedBy,
                    now.takeIf { decidedBy != null },
                    reason,
                    now,
                    now,
                ).fetchSingle()
                .get(0, UUID::class.java),
        )
    }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun tolerance(
        organisationId: UUID,
        currency: String? = null,
        bps: Int = 50,
        ageDays: Int = 0,
        status: String = "PENDING",
        decidedBy: UUID? = null,
        retiredBy: UUID? = null,
    ): UUID {
        val now = OffsetDateTime.now()
        return checkNotNull(
            dsl
                .resultQuery(
                    "INSERT INTO public.exchange_rate_tolerance (organisation_id, currency_code, " +
                        "tolerance_bps, max_rate_age_days, status, proposed_by, proposed_at, " +
                        "decided_by, decided_at, retired_by, retired_at, created_at, updated_at) " +
                        "VALUES (?, ?::char(3), ?, ?, ?, ?, ?::timestamptz, ?::uuid, " +
                        "?::timestamptz, ?::uuid, ?::timestamptz, ?::timestamptz, " +
                        "?::timestamptz) RETURNING id",
                    organisationId,
                    currency,
                    bps,
                    ageDays,
                    status,
                    MAKER,
                    now,
                    decidedBy,
                    now.takeIf { decidedBy != null },
                    retiredBy,
                    now.takeIf { retiredBy != null },
                    now,
                    now,
                ).fetchSingle()
                .get(0, UUID::class.java),
        )
    }

    private companion object {
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val CHECKER: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val THIRD: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
    }
}
