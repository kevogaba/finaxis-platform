package com.finaxis.platform.accounting

import com.finaxis.platform.accounting.application.rates.ExchangeRateSnapshot
import com.finaxis.platform.accounting.application.rates.ProposedExchangeRate
import com.finaxis.platform.accounting.domain.ExchangeRateType
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A tenant for the reference-rate and tolerance integration tests (#444): its seeded
 * `ACCOUNTING_OPERATOR` (proposes rates), `ACCOUNTING_APPROVER` (approves them) and two
 * `TENANT_ADMIN`s, each a person of their own, so every refusal is a refusal of a real role.
 * A suite that shares its Spring context with tests that count the local administrator's
 * organisations passes its own [bootstrapAdmin], so the tenants it creates stay out of that count.
 */
internal class ExchangeRateTenantFixture(
    private val tenants: TenantAdminOrganisationFixture,
    private val dsl: DSLContext,
    label: String,
    bootstrapAdmin: UUID = BOOTSTRAP_ADMIN,
) {
    /** The tenant, functional currency `KES`. */
    val organisationId: UUID = tenants.createActiveOrganisation("rate-$label", bootstrapAdmin)

    /** Holds the seeded `ACCOUNTING_OPERATOR` role. */
    val operator: UUID = person("operator", "ACCOUNTING_OPERATOR")

    /** Holds the seeded `ACCOUNTING_APPROVER` role. */
    val approver: UUID = person("approver", "ACCOUNTING_APPROVER")

    /** A tenant administrator, who holds the tolerance codes. */
    val admin: UUID = person("admin")

    /** A second tenant administrator. */
    val secondAdmin: UUID = person("second-admin")

    /** Another tenant administrator, for a scenario that needs a third person. */
    fun extraAdmin(): UUID = person("extra-admin")

    /** A member holding exactly [codes], with no views added. */
    fun memberHolding(vararg codes: String): UUID =
        newUser("exact").also { tenants.grantTenantPermissionsExactly(organisationId, it, *codes) }

    /** The number of this tenant's audit rows of [action] and [outcome]. */
    fun auditCount(
        action: String,
        outcome: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID
                .eq(organisationId)
                .and(AUDIT_EVENT.ACTION.eq(action))
                .and(AUDIT_EVENT.OUTCOME.eq(outcome)),
        )

    /** How many of this tenant's `DENIED` rows for [action] carry [refusalCode]. */
    fun denied(
        action: String,
        refusalCode: String,
    ): Int =
        dsl
            .select(AUDIT_EVENT.METADATA_JSONB)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
            .and(AUDIT_EVENT.ACTION.eq(action))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .fetch(AUDIT_EVENT.METADATA_JSONB)
            .count { it?.data()?.contains("\"refusalCode\": \"$refusalCode\"") == true }

    private fun person(
        label: String,
        seededRole: String? = null,
    ): UUID =
        newUser(label).also {
            if (seededRole == null) {
                tenants.grantTenantAdmin(organisationId, it)
            } else {
                tenants.grantSeededTenantRole(organisationId, it, seededRole)
            }
        }

    private fun newUser(label: String): UUID {
        val username = "exchange.rate.$label.${UUID.randomUUID()}"
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.USERNAME, username)
            .set(USER_ACCOUNT.EMAIL, "$username@finaxis.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "Exchange Rate Test")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .returning(USER_ACCOUNT.ID)
            .fetchOne()!!
            .id!!
    }

    /** The shared fixtures of the two suites. */
    companion object {
        /** The `V3` bootstrap administrator; audit rows hold a real foreign key to the actor. */
        val BOOTSTRAP_ADMIN: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        /** The date every test rate is for unless it names another. */
        val DATE: LocalDate = LocalDate.of(2026, 8, 31)

        /** One daily USD rate proposal, [value] functional units per unit. */
        fun usd(
            value: String,
            date: LocalDate = DATE,
            type: ExchangeRateType = ExchangeRateType.DAILY,
        ) = ProposedExchangeRate("USD", type, date, BigDecimal(value))

        /** The rate's value as compared, ignoring scale. */
        fun ExchangeRateSnapshot.valueIs(expected: String) =
            functionalPerUnitRate.compareTo(BigDecimal(expected)) == 0
    }
}
