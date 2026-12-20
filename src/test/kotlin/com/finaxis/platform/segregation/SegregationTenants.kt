package com.finaxis.platform.segregation

import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * One seeded tenant (#514, decision L): its administrator, one id per tenant resource kind, and
 * the marker text its display name and its records carry. [ids] holds one id per kind the seeder
 * plants; [values] holds the text a probe may need (for example `closure_reason`).
 */
data class SegregationTenant(
    val organisationId: UUID,
    val adminUserId: UUID,
    val adminMembershipId: UUID,
    val adminSubject: String,
    val marker: String,
    val ids: Map<ResourceKind, UUID>,
    val values: Map<String, String>,
) {
    /** The id of [kind] this tenant holds; a kind the seeder did not plant is a test defect. */
    fun id(kind: ResourceKind): UUID =
        checkNotNull(ids[kind]) { "tenant $marker holds no $kind; the seeder did not plant it" }

    /** Every id this tenant holds, for the foreign-data oracle (decision L). */
    val allIds: Set<UUID> get() = ids.values.toSet() + organisationId

    /**
     * The text of this tenant beyond its ids that the foreign-data oracle names (decision L,
     * oracle 2): its marker, every seeded value that carries the marker, and the expense account
     * id. Other values (dates, entry numbers, setting keys) are generic and would match a response
     * of another tenant, so they are left out.
     */
    fun foreignText(): Set<String> =
        setOf(marker) +
            values
                .filter { (key, text) -> text.contains(marker) || key == EXPENSE_ACCOUNT_KEY }
                .values
}

/** The key of the seeded expense account id in [SegregationTenant.values]. */
const val EXPENSE_ACCOUNT_KEY = "expense_account_id"

/** The key of a tenant's business date in [SegregationTenant.values], written by the seeder. */
const val BUSINESS_DATE_KEY = "business_date"

/** The format of [BUSINESS_DATE_KEY]'s value: the application's `dd-MM-yyyy`. */
val BUSINESS_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")

/**
 * The business date the seeder recorded for this tenant: the day `{{TODAY}}` stands for in the
 * probes (Part 0 item 6). It is read from the seeded data, never from the JVM clock, so a run that
 * crosses midnight or a zone boundary probes the same day it seeded.
 */
fun SegregationTenant.businessDate(): LocalDate =
    LocalDate.parse(
        checkNotNull(values[BUSINESS_DATE_KEY]) { "tenant $marker has no $BUSINESS_DATE_KEY" },
        BUSINESS_DATE_FORMAT,
    )

/** The pair every segregation class probes: tenant A acts, tenant B is the target. */
data class SegregationTenants(
    val a: SegregationTenant,
    val b: SegregationTenant,
) {
    /**
     * A bearer token for [tenant]'s administrator carrying [codes] and no branch. The caller
     * passes the codes the administrator holds (every `ACTIVE` `TENANT`-scope code).
     */
    fun tokenOf(
        tenant: SegregationTenant,
        codes: Set<String>,
    ): AppPrincipalAuthenticationToken =
        AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = tenant.adminUserId,
                keycloakSubject = tenant.adminSubject,
                organisationId = tenant.organisationId,
                membershipId = tenant.adminMembershipId,
                email = "segregation-admin@segregation.test",
                fullName = "Segregation Test Administrator",
                permissions = codes,
            ),
        )
}

/**
 * Markers of the seeded tenants: `SEGA<base36>` and `SEGB<base36>`, upper case, from a process-wide
 * counter seeded by the clock, so two runs never share one (never a truncated UUIDv7).
 */
object SegregationMarkers {
    private val counter = AtomicLong(System.currentTimeMillis())

    /** The next marker with [prefix] (`SEGA` or `SEGB`). */
    fun next(prefix: String): String =
        prefix + counter.incrementAndGet().toString(RADIX).uppercase()

    private const val RADIX = 36
}
