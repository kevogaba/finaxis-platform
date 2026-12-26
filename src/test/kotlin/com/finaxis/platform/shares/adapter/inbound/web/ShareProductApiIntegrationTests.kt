package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT_VERSION
import com.finaxis.platform.shares.ShareProductFixture
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.ShareProductFixture.Tenant
import com.finaxis.platform.shares.domain.SharePermissions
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
 * Full-stack proof of `/api/v1/tenant/share-products` and `/api/v1/tenant/share-product-versions`
 * (#553, ADR 0064 S3, S4, S10, S11): the terms of a product change only through a version that a
 * second person approves, inside the pack's bounds and the by-laws' minimum.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ShareProductApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = ShareProductFixture(context, dsl, database)

        @Test
        fun `a product is created once per code, in the functional currency`() {
            val tenant = fixture.tenant()
            val created = create(tenant, "ORD").expect(201)
            assertEquals("ORD", created.text("code"))
            assertEquals("COMPULSORY", created.text("share_class"))
            assertEquals("KES", created.text("currency_code"))

            refused(409, "shares.product_code_taken") { create(tenant, "ORD") }
            create(fixture.tenant(), "ORD").expect(201)

            val page = get(tenant.maker(), PRODUCTS).expect(200)
            assertEquals(listOf("ORD"), page.required("items").values().map { it.text("code") })
            val read = get(tenant.maker(), "$PRODUCTS/${created.id()}").expect(200)
            assertEquals(created.id(), read.id())
        }

        @Test
        fun `a second person approves, and the successor supersedes the day before it starts`() {
            val tenant = fixture.tenant()
            val product = create(tenant, "ORD").expect(201).id()
            val first = propose(tenant, product).expect(201)
            assertEquals("PENDING", first.text("status"))
            assertEquals("1", first.text("version_number"))
            assertEquals("20.00", first.text("par_value"))
            assertEquals("1000.00", first.text("minimum_paid"))

            val approved = act(tenant.checker(), first.id(), "approve").expect(200)
            assertEquals("APPROVED", approved.text("status"))
            assertEquals(tenant.checker.toString(), approved.text("decided_by"))

            val start = tenant.today.plusDays(10)
            val second = propose(tenant, product, Terms(from = start, parValue = "25.00"))
            act(tenant.checker(), second.expect(201).id(), "approve").expect(200)

            val predecessor = get(tenant.maker(), "$VERSIONS/${first.id()}").expect(200)
            assertEquals("SUPERSEDED", predecessor.text("status"))
            assertEquals(format(start.minusDays(1)), predecessor.text("effective_to"))
            assertEquals("20.00", predecessor.text("par_value"))
            val page = get(tenant.maker(), "$PRODUCTS/$product/versions").expect(200)
            assertEquals(
                listOf("2" to "APPROVED", "1" to "SUPERSEDED"),
                page
                    .required(
                        "items",
                    ).values()
                    .map { it.text("version_number") to it.text("status") },
            )
        }

        @Test
        fun `the par value cannot change for a date already passed`() {
            val tenant = fixture.tenant()
            val product = create(tenant, "ORD").expect(201).id()
            refused(422, "shares.effective_from_past") {
                propose(tenant, product, Terms(from = tenant.today.minusDays(1)))
            }
            refused(422, "shares.effective_from_too_far") {
                propose(tenant, product, Terms(from = tenant.today.plusYears(1).plusDays(1)))
            }
            approved(tenant, product)
            refused(422, "shares.starts_before_predecessor") {
                propose(tenant, product, Terms(from = tenant.today, parValue = "25.00"))
            }

            val stale =
                propose(tenant, product, Terms(from = tenant.today.plusDays(1), parValue = "25"))
                    .expect(201)
                    .id()
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, tenant.today.plusDays(2))
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.id))
                .execute()
            refused(422, "shares.effective_from_past") { act(tenant.checker(), stale, "approve") }
            act(tenant.maker(), stale, "withdraw").expect(200)
        }

        @Test
        fun `the pack's bounds are checked at proposal`() {
            val tenant = fixture.tenant(PackFlags(refundAllowed = false, seizable = false))
            val product = create(tenant, "ORD").expect(201).id()

            refused(422, "shares.refund_not_allowed") {
                propose(tenant, product, Terms(refundRule = "AT_EXIT"))
            }
            refused(422, "shares.seizure_not_allowed") {
                propose(tenant, product, Terms(seizable = true))
            }
            val voluntary = create(tenant, "VOL", "VOLUNTARY").expect(201).id()
            propose(tenant, voluntary, Terms(seizable = true, minimumPaid = "0")).expect(201)
        }

        @Test
        fun `a version outside the pack's bounds is refused at approval`() {
            val tenant = fixture.tenant()
            val product = create(tenant, "ORD").expect(201).id()
            val start = tenant.today.plusDays(30)
            val pending =
                propose(tenant, product, Terms(from = start, refundRule = "AT_EXIT"))
                    .expect(201)
                    .id()
            fixture.publish(
                tenant,
                tenant.today.plusDays(10),
                PackFlags(refundAllowed = false),
            )

            refused(422, "shares.refund_not_allowed") {
                act(tenant.checker(), pending, "approve")
            }
            assertEquals(
                "PENDING",
                get(tenant.maker(), "$VERSIONS/$pending").expect(200).text("status"),
            )
        }

        @Test
        fun `a key the pack lacks refuses only the terms that need it`() {
            val tenant = fixture.tenant(PackFlags(null, null, null))
            val product = create(tenant, "ORD").expect(201).id()
            listOf(Terms(refundRule = "AT_EXIT"), Terms(seizable = true)).forEach { terms ->
                refused(409, "regulatory.parameter_missing") { propose(tenant, product, terms) }
            }
            approved(tenant, product)
            val start = tenant.today.plusDays(1)
            refused(409, "regulatory.parameter_missing") {
                propose(tenant, product, Terms(from = start, parValue = "25.00"))
            }
            propose(tenant, product, Terms(from = start, parValue = "10.00")).expect(201)
        }

        @Test
        fun `a raised term needs the regulator's approval reference where the pack says so`() {
            val tenant = fixture.tenant(PackFlags(increaseNeedsApproval = true))
            val product = create(tenant, "ORD").expect(201).id()
            approved(tenant, product)
            val start = tenant.today.plusDays(1)
            listOf(
                Terms(from = start, parValue = "20.01"),
                Terms(from = start, minimumPaid = "1000.01"),
            ).forEach { terms ->
                refused(422, "shares.approval_reference_required") {
                    propose(tenant, product, terms)
                }
            }
            propose(
                tenant,
                product,
                Terms(from = start, parValue = "25.00", reference = "SASRA/2093/7"),
            ).expect(201)
        }

        @Test
        fun `a compulsory product is never below the by-law minimum`() {
            val tenant = fixture.tenant(minimum = "1000")
            val product = create(tenant, "ORD").expect(201).id()
            refused(422, "shares.minimum_below_bylaws") {
                propose(tenant, product, Terms(minimumPaid = "999.99"))
            }
            val voluntary = create(tenant, "VOL", "VOLUNTARY").expect(201).id()
            propose(tenant, voluntary, Terms(minimumPaid = "0")).expect(201)
        }

        @Test
        fun `by-laws without a minimum hold back compulsory shares only`() {
            val tenant = fixture.tenant(minimum = null)
            val product = create(tenant, "ORD").expect(201).id()
            refused(409, "member.bylaw_parameter_missing") {
                propose(tenant, product, Terms(minimumPaid = "1000"))
            }
            val voluntary = create(tenant, "VOL", "VOLUNTARY").expect(201).id()
            propose(tenant, voluntary, Terms(minimumPaid = "0")).expect(201)
        }

        @Test
        fun `the mapping set holds every role the terms' events post through`() {
            val tenant = fixture.tenant()
            val product = create(tenant, "ORD").expect(201).id()
            val noPayable = fixture.mappingSetWithout(tenant, AccountRole.MEMBER_PAYABLE)
            refused(422, "accounting.mapping_role_missing") {
                propose(tenant, product, Terms(refundRule = "AT_EXIT", mappingSet = noPayable))
            }
            val noPrincipal = fixture.mappingSetWithout(tenant, AccountRole.PRINCIPAL)
            refused(422, "accounting.mapping_role_missing") {
                propose(tenant, product, Terms(mappingSet = noPrincipal))
            }
            refused(404, "accounting.mapping_set_not_found") {
                propose(tenant, product, Terms(mappingSet = fixture.tenant().mappingSetId))
            }
            propose(tenant, product, Terms(mappingSet = noPayable)).expect(201)
        }

        @Test
        fun `terms the columns cannot hold are refused before they reach the database`() {
            val tenant = fixture.tenant()
            val product = create(tenant, "ORD").expect(201).id()
            listOf(
                Terms(parValue = "0"),
                Terms(parValue = "20.001"),
                Terms(minimumPaid = "1000.001"),
                Terms(reference = " "),
                Terms(reference = "x".repeat(201)),
            ).forEach { terms ->
                refused(422, "shares.terms_invalid") { propose(tenant, product, terms) }
            }
            listOf("ord", "1A", "A-B", "A".repeat(21)).forEach { code ->
                refused(422, "shares.product_invalid") { create(tenant, code) }
            }
        }

        @Test
        fun `the proposer decides nothing, only they withdraw, and each refusal has one row`() {
            val tenant = fixture.tenant()
            val product = create(tenant, "ORD").expect(201).id()
            val id = propose(tenant, product).expect(201).id()
            listOf("approve", "reject").forEach { verb ->
                refused(403, "shares.version_self_decision") {
                    act(tenant.maker(), id, verb, "No")
                }
            }
            refused(403, "shares.version_not_proposer") { act(tenant.checker(), id, "withdraw") }
            assertEquals(
                listOf(
                    "share_product.approve",
                    "share_product.reject",
                    "share_product.withdraw",
                ),
                dsl
                    .select(AUDIT_EVENT.ACTION)
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                    .orderBy(AUDIT_EVENT.ACTION)
                    .fetch(AUDIT_EVENT.ACTION),
            )
            refused(409, "shares.version_pending_exists") { propose(tenant, product) }
            act(tenant.maker(), id, "withdraw").expect(200)
            refused(409, "shares.version_not_pending") { act(tenant.checker(), id, "approve") }
        }

        @Test
        fun `with the switch off the proposer approves, marked, but never rejects`() {
            val tenant = fixture.tenant()
            val other = fixture.tenant()
            fixture.switchSecondPerson(tenant, on = false)
            val product = create(tenant, "ORD").expect(201).id()
            val id = propose(tenant, product).expect(201).id()
            val elsewhere =
                propose(other, create(other, "ORD").expect(201).id()).expect(201).id()

            refused(403, "shares.version_self_decision") {
                act(tenant.maker(), id, "reject", "No")
            }
            act(tenant.maker(), id, "approve").expect(200)
            refused(403, "shares.version_self_decision") {
                act(other.maker(), elsewhere, "approve")
            }

            val approval =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("share_product.approve"))
                    .fetchSingle()
            assertEquals("HIGH", approval.severity)
            assertTrue("selfApproved" in approval.metadataJsonb.toString())
            assertEquals(
                true,
                dsl.fetchValue(
                    SHARE_PRODUCT_VERSION.SELF_APPROVED,
                    SHARE_PRODUCT_VERSION.ID.eq(id),
                ),
            )
        }

        @Test
        fun `with the switch back on the proposer is refused again`() {
            val tenant = fixture.tenant()
            fixture.switchSecondPerson(tenant, on = false)
            fixture.switchSecondPerson(tenant, on = true)
            val product = create(tenant, "ORD").expect(201).id()
            val id = propose(tenant, product).expect(201).id()

            refused(403, "shares.version_self_decision") { act(tenant.maker(), id, "approve") }
            act(tenant.checker(), id, "approve").expect(200)

            val approval =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("share_product.approve"))
                    .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
                    .fetchSingle()
            assertTrue("selfApproved" !in approval.metadataJsonb.toString())
        }

        @Test
        fun `a rejection needs a reason, which no audit row or change row holds`() {
            val tenant = fixture.tenant()
            val product = create(tenant, "ORD").expect(201).id()
            val id = propose(tenant, product).expect(201).id()
            refused(422, "shares.reason_required") { act(tenant.checker(), id, "reject", " ") }
            refused(422, "shares.reason_too_long") {
                act(tenant.checker(), id, "reject", "x".repeat(501))
            }
            val rejected = act(tenant.checker(), id, "reject", "Secret grounds").expect(200)
            assertEquals("Secret grounds", rejected.text("decision_reason"))

            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.ACTION.like("share_product.%"))
                    .fetch()
                    .formatJSON()
            val changes =
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(tenant.id))
                    .and(CONFIGURATION_CHANGE.ENTITY_ID.`in`(product, id))
                    .fetch()
            listOf("create", "propose", "reject").forEach {
                assertTrue("share_product.$it" in audit, it)
            }
            assertTrue("Secret grounds" !in audit)
            assertTrue("Secret grounds" !in changes.formatJSON())
            assertEquals(
                setOf(
                    "code",
                    "name",
                    "share_class",
                    "currency_code",
                    "par_value",
                    "minimum_paid",
                    "transferable",
                    "refund_rule",
                    "seizable_on_default",
                    "mapping_set_id",
                    "regulator_approval_reference",
                    "effective_from",
                    "status",
                ),
                changes.map { it.columnAffected }.toSet(),
            )
        }

        @Test
        fun `the permissions gate every route and no tenant sees another's`() {
            val tenant = fixture.tenant()
            val product = create(tenant, "ORD").expect(201).id()
            val key = uuidV7()
            val version = propose(tenant, product, key = key).expect(201).id()
            assertEquals(version, propose(tenant, product, key = key).expect(201).id())
            assertEquals(1, dsl.fetchCount(SHARE_PRODUCT_VERSION, versionsOf(product)))

            val outsider = token(tenant.id, fixture.outsider())
            val other = fixture.tenant()
            listOf(
                PRODUCTS,
                "$PRODUCTS/$product",
                "$PRODUCTS/$product/versions",
                "$VERSIONS/$version",
            ).forEach { path ->
                get(outsider, path).expect(403)
                if (path != PRODUCTS) get(other.maker(), path).expect(404)
            }
            post(outsider, PRODUCTS, body = productBody("NEW")).expect(403)
            propose(tenant, product, by = outsider).expect(403)
            propose(tenant, product, by = other.maker()).expect(404)
            listOf("approve", "reject", "withdraw").forEach { verb ->
                act(outsider, version, verb, "No").expect(403)
                act(other.checker(), version, verb, "No").expect(404)
            }
        }

        @Test
        fun `two simultaneous proposals make one pending version, decided once`() {
            val tenant = fixture.tenant()
            val product = create(tenant, "ORD").expect(201).id()
            assertEquals(
                listOf(201, 409),
                simultaneously { propose(tenant, product).andReturn().response.status },
            )
            val pending =
                get(tenant.maker(), "$PRODUCTS/$product/versions")
                    .expect(200)
                    .required("items")
                    .get(0)
                    .id()
            assertEquals(
                listOf(200, 409),
                simultaneously {
                    act(tenant.checker(), pending, "approve").andReturn().response.status
                },
            )
        }

        /** The terms a test varies; the rest are a plain, admissible compulsory product's. */
        private data class Terms(
            val from: LocalDate = ShareProductFixture.BUSINESS_DATE,
            val parValue: String = "20.00",
            val minimumPaid: String = "1000.00",
            val refundRule: String = "NEVER",
            val seizable: Boolean = false,
            val mappingSet: UUID? = null,
            val reference: String? = null,
        )

        private fun approved(
            tenant: Tenant,
            product: UUID,
        ) {
            val id = propose(tenant, product).expect(201).id()
            act(tenant.checker(), id, "approve").expect(200)
        }

        private fun simultaneously(request: () -> Int): List<Int> =
            (1..2)
                .map { CompletableFuture.supplyAsync(request) }
                .map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                .sorted()

        private fun create(
            tenant: Tenant,
            code: String,
            shareClass: String = "COMPULSORY",
        ): ResultActionsDsl = post(tenant.maker(), PRODUCTS, body = productBody(code, shareClass))

        private fun productBody(
            code: String,
            shareClass: String = "COMPULSORY",
        ) = mapOf("code" to code, "name" to "Ordinary shares", "share_class" to shareClass)

        private fun propose(
            tenant: Tenant,
            product: UUID,
            terms: Terms = Terms(),
            by: AppPrincipalAuthenticationToken = tenant.maker(),
            key: UUID = uuidV7(),
        ): ResultActionsDsl =
            post(
                by,
                "$PRODUCTS/$product/versions",
                key,
                mapOf(
                    "effective_from" to format(terms.from),
                    "par_value" to terms.parValue,
                    "minimum_paid" to terms.minimumPaid,
                    "transferable" to true,
                    "refund_rule" to terms.refundRule,
                    "seizable_on_default" to terms.seizable,
                    "mapping_set_id" to (terms.mappingSet ?: tenant.mappingSetId),
                    "regulator_approval_reference" to terms.reference,
                ),
            )

        private fun act(
            principal: AppPrincipalAuthenticationToken,
            id: UUID,
            verb: String,
            reason: String? = null,
        ): ResultActionsDsl =
            post(
                principal,
                "$VERSIONS/$id/$verb",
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

        private fun versionsOf(product: UUID) = SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID.eq(product)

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
                email = "$user@shares.test",
                fullName = "Share test",
                permissions =
                    setOf(
                        SharePermissions.PRODUCT_VIEW,
                        SharePermissions.PRODUCT_PROPOSE,
                        SharePermissions.PRODUCT_APPROVE,
                    ),
            ),
        )

        private companion object {
            const val TIMEOUT_SECONDS = 30L
            const val PRODUCTS = ApiPaths.SHARE_PRODUCTS
            const val VERSIONS = ApiPaths.SHARE_PRODUCT_VERSIONS
        }
    }
