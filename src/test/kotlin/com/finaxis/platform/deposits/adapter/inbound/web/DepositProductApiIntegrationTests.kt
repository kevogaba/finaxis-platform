package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositProductFixture
import com.finaxis.platform.deposits.DepositProductFixture.Tenant
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT_VERSION
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of the BOSA and savings product routes (#587, ADR 0068 D3, D4, N1, N2): terms
 * change only through a version that a second person approves, each family's terms are its own, and
 * neither family's routes, people or accounts reach the other's.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class DepositProductApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DepositProductFixture(context, dsl, database)

        @Test
        fun `a code is one product's among both families, and each list shows its own`() {
            val tenant = fixture.tenant()
            val deposits = create(tenant, BOSA, "DEP").expect(201)
            assertEquals("MEMBER_DEPOSIT", deposits.text("product_type"))
            assertEquals("KES", deposits.text("currency_code"))
            create(tenant, SAVINGS, "SAV").expect(201)

            refused(409, "deposits.product_code_taken") { create(tenant, SAVINGS, "DEP") }
            create(fixture.tenant(), SAVINGS, "DEP").expect(201)

            listOf(BOSA to "DEP", SAVINGS to "SAV").forEach { (family, code) ->
                val page = get(tenant.maker(), family.products).expect(200)
                assertEquals(listOf(code), page.required("items").values().map { it.text("code") })
            }
            listOf("ord", "1A", "A-B", "A".repeat(21)).forEach { code ->
                refused(422, "deposits.product_invalid") { create(tenant, BOSA, code) }
            }
            refused(422, "deposits.product_invalid") {
                create(tenant, SAVINGS, "NEW", type = "MEMBER_DEPOSIT")
            }
        }

        @Test
        fun `one family's routes never find the other's product or version`() {
            val tenant = fixture.tenant()
            val both =
                listOf(BOSA, SAVINGS).associateWith { family ->
                    val id = create(tenant, family, family.name.take(4)).expect(201).id()
                    id to propose(tenant, family, id).expect(201).id()
                }
            listOf(BOSA to SAVINGS, SAVINGS to BOSA).forEach { (family, other) ->
                val (product, version) = both.getValue(other)
                get(tenant.maker(), "${family.products}/$product").expect(404)
                get(tenant.maker(), "${family.products}/$product/versions").expect(404)
                get(tenant.maker(), "${family.versions}/$version").expect(404)
                propose(tenant, family, product).expect(404)
                act(tenant.checker(), family, version, "approve").expect(404)
                act(tenant.checker(), family, version, "reject", "No").expect(404)
                act(tenant.maker(), family, version, "withdraw").expect(404)
            }
        }

        @Test
        fun `a second person approves, and the successor supersedes the day before it starts`() {
            val tenant = fixture.tenant()
            val product = create(tenant, SAVINGS, "SAV").expect(201).id()
            val first = propose(tenant, SAVINGS, product).expect(201)
            assertEquals("PENDING", first.text("status"))
            assertEquals("500.00", first.text("minimum_balance"))
            assertEquals(
                listOf("0.00" to "3", "10000.00" to "4.5"),
                first.required("rate_tiers").values().map { it.text("from") to it.text("rate") },
            )
            assertEquals("20.00", first.required("charges").text("monthly"))

            val approved = act(tenant.checker(), SAVINGS, first.id(), "approve").expect(200)
            assertEquals("APPROVED", approved.text("status"))
            assertEquals(tenant.checker.toString(), approved.text("decided_by"))

            val start = tenant.today.plusDays(10)
            val second = propose(tenant, SAVINGS, product, "effective_from" to format(start))
            act(tenant.checker(), SAVINGS, second.expect(201).id(), "approve").expect(200)

            val predecessor = get(tenant.maker(), "${SAVINGS.versions}/${first.id()}").expect(200)
            assertEquals("SUPERSEDED", predecessor.text("status"))
            assertEquals(format(start.minusDays(1)), predecessor.text("effective_to"))
            val page = get(tenant.maker(), "${SAVINGS.products}/$product/versions").expect(200)
            assertEquals(
                listOf("2" to "APPROVED", "1" to "SUPERSEDED"),
                page.required("items").values().map {
                    it.text("version_number") to it.text("status")
                },
            )
        }

        @Test
        fun `terms start from today to a year on, and after the ones they follow`() {
            val tenant = fixture.tenant()
            val product = create(tenant, BOSA, "DEP").expect(201).id()
            refused(422, "deposits.effective_from_past") {
                propose(tenant, BOSA, product, from(tenant.today.minusDays(1)))
            }
            refused(422, "deposits.effective_from_too_far") {
                propose(tenant, BOSA, product, from(tenant.today.plusYears(1).plusDays(1)))
            }
            approved(tenant, BOSA, product)
            refused(422, "deposits.starts_before_predecessor") { propose(tenant, BOSA, product) }

            val tomorrow = from(tenant.today.plusDays(1))
            val stale = propose(tenant, BOSA, product, tomorrow).expect(201).id()
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, tenant.today.plusDays(2))
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.id))
                .execute()
            refused(422, "deposits.effective_from_past") {
                act(tenant.checker(), BOSA, stale, "approve")
            }
            act(tenant.maker(), BOSA, stale, "withdraw").expect(200)
        }

        @Test
        fun `only the types the pack allows are proposed, and approved`() {
            val tenant = fixture.tenant(types = listOf("MEMBER_DEPOSIT", "ORDINARY"))
            val fixed = create(tenant, SAVINGS, "FIX", type = "FIXED").expect(201).id()
            refused(422, "deposits.product_type_not_allowed") {
                propose(tenant, SAVINGS, fixed, *FIXED_TERMS)
            }
            val ordinary = create(tenant, SAVINGS, "SAV").expect(201).id()
            val start = from(tenant.today.plusDays(30))
            val pending = propose(tenant, SAVINGS, ordinary, start).expect(201).id()
            fixture.publish(tenant, tenant.today.plusDays(10), listOf("MEMBER_DEPOSIT"))
            refused(422, "deposits.product_type_not_allowed") {
                act(tenant.checker(), SAVINGS, pending, "approve")
            }

            val silent = fixture.tenant(types = null)
            val deposits = create(silent, BOSA, "DEP").expect(201).id()
            refused(409, "regulatory.parameter_missing") { propose(silent, BOSA, deposits) }
        }

        @Test
        fun `terms wait until members' money comes through receipts`() {
            val tenant = fixture.tenant(receiptsOnly = false)
            val product = create(tenant, BOSA, "DEP").expect(201).id()

            refused(409, "deposits.receipts_required") { propose(tenant, BOSA, product) }
        }

        @Test
        fun `a family's balances are posted to its own control account`() {
            val tenant = fixture.tenant()
            val deposits = create(tenant, BOSA, "DEP").expect(201).id()
            val savings = create(tenant, SAVINGS, "SAV").expect(201).id()
            val crossed =
                fixture.mappingSetWith(
                    tenant,
                    mapOf(
                        AccountRole.MEMBER_DEPOSITS to
                            tenant.accounts.getValue(AccountRole.SAVINGS_DEPOSITS),
                        AccountRole.SAVINGS_DEPOSITS to fixture.plainLiability(tenant),
                    ),
                )
            listOf(BOSA to deposits, SAVINGS to savings).forEach { (family, product) ->
                refused(422, "deposits.control_account_wrong") {
                    propose(tenant, family, product, "mapping_set_id" to crossed)
                }
            }
            val noFees = fixture.mappingSetWithout(tenant, AccountRole.FEES)
            refused(422, "accounting.mapping_role_missing") {
                propose(tenant, SAVINGS, savings, "mapping_set_id" to noFees)
            }
            propose(tenant, SAVINGS, savings, "mapping_set_id" to noFees, "charges" to null)
                .expect(201)
            propose(tenant, BOSA, deposits, "mapping_set_id" to noFees).expect(201)
            val foreign = create(tenant, BOSA, "DEP2").expect(201).id()
            refused(404, "accounting.mapping_set_not_found") {
                propose(tenant, BOSA, foreign, "mapping_set_id" to fixture.tenant().mappingSetId)
            }
        }

        @Test
        fun `terms the type does not have are refused, and a term deposit's are kept`() {
            val tenant = fixture.tenant()
            val savings = create(tenant, SAVINGS, "SAV").expect(201).id()
            listOf<Pair<String, Any?>>(
                "minimum_balance" to "1.001",
                "dormancy_months" to null,
                "term_months_min" to 3,
                "interest_payment" to "AT_MATURITY",
                "rate_tiers" to emptyList<Any>(),
                "rate_tiers" to listOf(mapOf("from" to "5", "rate" to "3")),
            ).forEach { term ->
                refused(422, "deposits.terms_invalid") { propose(tenant, SAVINGS, savings, term) }
            }
            propose(tenant, SAVINGS, savings, "rate_tiers" to listOf(mapOf("from" to "0")))
                .expect(400)

            val fixed = create(tenant, SAVINGS, "FIX", type = "FIXED").expect(201).id()
            refused(422, "deposits.terms_invalid") { propose(tenant, SAVINGS, fixed) }
            val terms = propose(tenant, SAVINGS, fixed, *FIXED_TERMS).expect(201)
            assertEquals("3", terms.text("term_months_min"))
            assertEquals("12", terms.text("term_months_max"))
            assertEquals("50", terms.text("early_interest_percent"))
        }

        @Test
        fun `the proposer decides nothing, only they withdraw, and each refusal has one row`() {
            val tenant = fixture.tenant()
            val product = create(tenant, BOSA, "DEP").expect(201).id()
            val id = propose(tenant, BOSA, product).expect(201).id()
            listOf("approve", "reject").forEach { verb ->
                refused(403, "deposits.version_self_decision") {
                    act(tenant.maker(), BOSA, id, verb, "No")
                }
            }
            refused(403, "deposits.version_not_proposer") {
                act(tenant.checker(), BOSA, id, "withdraw")
            }
            assertEquals(
                listOf(
                    "deposit_product.approve",
                    "deposit_product.reject",
                    "deposit_product.withdraw",
                ),
                dsl
                    .select(AUDIT_EVENT.ACTION)
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                    .orderBy(AUDIT_EVENT.ACTION)
                    .fetch(AUDIT_EVENT.ACTION),
            )
            refused(409, "deposits.version_pending_exists") { propose(tenant, BOSA, product) }
            act(tenant.maker(), BOSA, id, "withdraw").expect(200)
            refused(409, "deposits.version_not_pending") {
                act(tenant.checker(), BOSA, id, "approve")
            }
        }

        @Test
        fun `with the switch off the proposer approves, marked, but never rejects`() {
            val tenant = fixture.tenant()
            fixture.switchSecondPerson(tenant, on = false)
            val product = create(tenant, BOSA, "DEP").expect(201).id()
            val id = propose(tenant, BOSA, product).expect(201).id()

            refused(403, "deposits.version_self_decision") {
                act(tenant.maker(), BOSA, id, "reject", "No")
            }
            act(tenant.maker(), BOSA, id, "approve").expect(200)
            val approval =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("deposit_product.approve"))
                    .fetchSingle()
            assertEquals("HIGH", approval.severity)
            assertTrue("selfApproved" in approval.metadataJsonb.toString())
            assertEquals(
                true,
                dsl.fetchValue(
                    DEPOSIT_PRODUCT_VERSION.SELF_APPROVED,
                    DEPOSIT_PRODUCT_VERSION.ID.eq(id),
                ),
            )

            fixture.switchSecondPerson(tenant, on = true)
            val next = from(tenant.today.plusDays(1))
            val again = propose(tenant, BOSA, product, next).expect(201).id()
            refused(403, "deposits.version_self_decision") {
                act(tenant.maker(), BOSA, again, "approve")
            }
        }

        @Test
        fun `a rejection needs a reason, which no audit row or change row holds`() {
            val tenant = fixture.tenant()
            val product = create(tenant, SAVINGS, "SAV").expect(201).id()
            val id = propose(tenant, SAVINGS, product).expect(201).id()
            refused(422, "deposits.reason_required") {
                act(tenant.checker(), SAVINGS, id, "reject", " ")
            }
            refused(422, "deposits.reason_too_long") {
                act(tenant.checker(), SAVINGS, id, "reject", "x".repeat(501))
            }
            val rejected = act(tenant.checker(), SAVINGS, id, "reject", "Secret grounds")
            assertEquals("Secret grounds", rejected.expect(200).text("decision_reason"))

            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.ACTION.like("deposit_product.%"))
                    .fetch()
                    .formatJSON()
            val changes =
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(tenant.id))
                    .and(CONFIGURATION_CHANGE.ENTITY_ID.`in`(product, id))
                    .fetch()
            listOf("create", "propose", "reject").forEach {
                assertTrue("deposit_product.$it" in audit, it)
            }
            assertTrue("Secret grounds" !in audit)
            assertTrue("Secret grounds" !in changes.formatJSON())
            assertEquals(
                setOf("deposit_product", "deposit_product_version"),
                changes.map { it.tableAffected }.toSet(),
            )
            assertTrue(
                changes.map { it.columnAffected }.containsAll(listOf("rate_tiers", "status")),
            )
        }

        @Test
        fun `each family has its own permissions, and no tenant sees another's`() {
            val tenant = fixture.tenant()
            val other = fixture.tenant()
            val outsider = fixture.outsider()
            listOf(BOSA to "DEP", SAVINGS to "SAV").forEach { (family, code) ->
                val product = create(tenant, family, code).expect(201).id()
                val (path, key) = "${family.products}/$product/versions" to uuidV7()
                val repeated = { post(tenant.maker(), path, key, terms(tenant, family)) }
                val version = repeated().expect(201).id()
                assertEquals(version, repeated().expect(201).id())
                assertEquals(1, dsl.fetchCount(DEPOSIT_PRODUCT_VERSION, versionsOf(product)))

                val stranger = token(tenant.id, outsider)
                listOf(
                    family.products,
                    "${family.products}/$product",
                    "${family.products}/$product/versions",
                    "${family.versions}/$version",
                ).forEach { path ->
                    get(stranger, path).expect(403)
                    if (path != family.products) get(other.maker(), path).expect(404)
                }
                create(tenant, family, "NEW", by = stranger).expect(403)
                propose(tenant, family, product, by = stranger).expect(403)
                propose(tenant, family, product, by = other.maker()).expect(404)
                listOf("approve", "reject", "withdraw").forEach { verb ->
                    act(stranger, family, version, verb, "No").expect(403)
                    act(other.checker(), family, version, verb, "No").expect(404)
                }
            }
        }

        @Test
        fun `two simultaneous proposals make one pending version, decided once`() {
            val tenant = fixture.tenant()
            val product = create(tenant, BOSA, "DEP").expect(201).id()
            assertEquals(
                listOf(201, 409),
                simultaneously { propose(tenant, BOSA, product).andReturn().response.status },
            )
            val pending =
                get(tenant.maker(), "${BOSA.products}/$product/versions")
                    .expect(200)
                    .required("items")
                    .get(0)
                    .id()
            assertEquals(
                listOf(200, 409),
                simultaneously {
                    act(tenant.checker(), BOSA, pending, "approve").andReturn().response.status
                },
            )
        }

        /** One family's routes and the terms of a plain product of its. */
        private enum class Family(
            val products: String,
            val versions: String,
            val terms: Map<String, Any?>,
        ) {
            BOSA_FAMILY(
                ApiPaths.BOSA_PRODUCTS,
                ApiPaths.BOSA_PRODUCT_VERSIONS,
                mapOf("day_count" to "ACTUAL_365", "minimum_interest_balance" to "0"),
            ),
            SAVINGS_FAMILY(
                ApiPaths.SAVINGS_PRODUCTS,
                ApiPaths.SAVINGS_PRODUCT_VERSIONS,
                mapOf(
                    "day_count" to "ACTUAL_365",
                    "interest_payment" to "MONTHLY",
                    "rate_tiers" to
                        listOf(
                            mapOf("from" to "0", "rate" to "3"),
                            mapOf("from" to "10000", "rate" to "4.50"),
                        ),
                    "tier_method" to "WHOLE",
                    "minimum_balance" to "500",
                    "charges" to mapOf("monthly" to "20"),
                    "dormancy_months" to 12,
                ),
            ),
        }

        private fun from(date: LocalDate): Pair<String, Any?> = "effective_from" to format(date)

        private fun approved(
            tenant: Tenant,
            family: Family,
            product: UUID,
        ) {
            val id = propose(tenant, family, product).expect(201).id()
            act(tenant.checker(), family, id, "approve").expect(200)
        }

        private fun simultaneously(request: () -> Int): List<Int> =
            (1..2)
                .map { CompletableFuture.supplyAsync(request) }
                .map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                .sorted()

        private fun create(
            tenant: Tenant,
            family: Family,
            code: String,
            type: String = "ORDINARY",
            by: AppPrincipalAuthenticationToken = tenant.maker(),
        ): ResultActionsDsl {
            val body = mapOf("code" to code, "name" to "A product")
            val savings = if (family == SAVINGS) mapOf("product_type" to type) else emptyMap()
            return post(by, family.products, body = body + savings)
        }

        /** Proposes the family's plain terms from today, with [changes]. */
        private fun propose(
            tenant: Tenant,
            family: Family,
            product: UUID,
            vararg changes: Pair<String, Any?>,
            by: AppPrincipalAuthenticationToken = tenant.maker(),
        ): ResultActionsDsl =
            post(
                by,
                "${family.products}/$product/versions",
                body = terms(tenant, family) + changes,
            )

        private fun terms(
            tenant: Tenant,
            family: Family,
        ): Map<String, Any?> =
            family.terms + mapOf(from(tenant.today), "mapping_set_id" to tenant.mappingSetId)

        private fun act(
            principal: AppPrincipalAuthenticationToken,
            family: Family,
            id: UUID,
            verb: String,
            reason: String? = null,
        ): ResultActionsDsl =
            post(
                principal,
                "${family.versions}/$id/$verb",
                body = if (verb == "reject") mapOf("reason" to reason) else null,
            )

        private fun post(
            principal: AppPrincipalAuthenticationToken,
            path: String,
            key: UUID = uuidV7(),
            body: Map<String, Any?>?,
        ): ResultActionsDsl =
            mockMvc.post(path) {
                with(authentication(principal))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
                contentType = MediaType.APPLICATION_JSON
                content = body?.let(apiJsonCodec.mapper::writeValueAsString).orEmpty()
            }

        private fun get(
            principal: AppPrincipalAuthenticationToken,
            path: String,
        ): ResultActionsDsl = mockMvc.get(path) { with(authentication(principal)) }

        private fun refused(
            status: Int,
            code: String,
            request: () -> ResultActionsDsl,
        ) = assertEquals(code, request().expect(status).text("code"))

        private fun ResultActionsDsl.expect(expected: Int): JsonNode {
            val response = andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun JsonNode.id(): UUID = UUID.fromString(text("id"))

        private fun versionsOf(product: UUID) =
            DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID.eq(product)

        private fun format(date: LocalDate): String =
            date.format(DateTimeFormatter.ofPattern("dd-MM-yyyy"))

        private fun Tenant.maker() = token(id, maker)

        private fun Tenant.checker() = token(id, checker)

        private fun token(
            organisation: UUID,
            user: UUID,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = user,
                keycloakSubject = "subject-$user",
                organisationId = organisation,
                membershipId = uuidV7(),
                email = "$user@deposits.test",
                fullName = "Deposit test",
                permissions =
                    setOf(
                        DepositPermissions.BOSA_PRODUCT_VIEW,
                        DepositPermissions.BOSA_PRODUCT_PROPOSE,
                        DepositPermissions.BOSA_PRODUCT_APPROVE,
                        DepositPermissions.SAVINGS_PRODUCT_VIEW,
                        DepositPermissions.SAVINGS_PRODUCT_PROPOSE,
                        DepositPermissions.SAVINGS_PRODUCT_APPROVE,
                    ),
            ),
        )

        private companion object {
            const val TIMEOUT_SECONDS = 30L
            private val BOSA = Family.BOSA_FAMILY
            private val SAVINGS = Family.SAVINGS_FAMILY

            /** What makes the plain savings terms a fixed deposit's. */
            val FIXED_TERMS: Array<Pair<String, Any?>> =
                arrayOf(
                    "interest_payment" to "AT_MATURITY",
                    "minimum_balance" to null,
                    "charges" to null,
                    "dormancy_months" to null,
                    "term_months_min" to 3,
                    "term_months_max" to 12,
                    "early_interest_percent" to "50.00",
                )
        }
    }
