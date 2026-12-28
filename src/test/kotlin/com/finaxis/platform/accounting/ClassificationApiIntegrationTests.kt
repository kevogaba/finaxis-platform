package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.accounting.support.ReportingLineFixture
import com.finaxis.platform.accounting.support.ReportingLineFixture.LineRow
import com.finaxis.platform.common.audit.ConfigurationChangeRows
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.REPORTING_LINE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * The classification REST surface over HTTP (#521): the real security chain, the idempotency
 * filter and SERIALIZABLE boundary, the services and PostgreSQL. The pack is fresh, of market `XA`
 * and the years 2089 to 2090, which are reserved to this class.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ClassificationApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    organisations: OrganisationProvisioningService,
    proposals: PackVersionProposalService,
    decisions: PackVersionDecisionService,
    private val database: IsolatedPostgresDatabase,
) {
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val bindings = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
    private val packs = RegulatoryQueryTestSupport(database.ownerDsl, proposals, decisions)
    private val lines = ReportingLineFixture(database.ownerDsl)
    private val changes = ConfigurationChangeRows(dsl)
    private val json = JsonMapper.builder().build()

    @Test
    fun `an account is classified, read back and replayed, and the reads follow`() {
        val tenant = tenant()
        val account = createAccount(tenant, "1010")
        val path = "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$account/classifications"
        val body = body(tenant.line)
        val key = uuidV7().toString()

        val first = put(tenant, path, body, key).andExpect { status { isOk() } }.body()
        val again = put(tenant, path, body, key).andExpect { status { isOk() } }.body()

        assertEquals(first, again)
        assertEquals(tenant.line.toString(), first.get(0).get("reporting_line_id").asString())
        assertEquals(
            1,
            changes
                .forEntity(tenant.organisationId, account)
                .count { it.tableAffected == "gl_account_classification" },
        )
        val read = get(tenant, path)
        assertEquals(1, read.get("page").get("total_items").asInt())
        val row = read.get("items").get(0)
        assertEquals("CASH_FLOW", row.get("scheme").asString())
        assertEquals("LINE_1", row.get("line_code").asString())
        assertEquals("Line", row.get("labels").get("en").asString())
        assertEquals(true, row.get("in_force").asBoolean())
        val beyond = get(tenant, "$path?page=1&size=1")
        assertEquals(0, beyond.get("items").size())
        assertEquals(1, beyond.get("page").get("total_items").asInt())

        val requirements = get(tenant, "$CLASSIFICATIONS/requirements")
        assertEquals(true, requirements.get("pack_bound").asBoolean())
        assertEquals("CASH_FLOW", requirements.get("required_schemes").get(0).asString())

        val linePage = get(tenant, "$CLASSIFICATIONS/reporting-lines?scheme=CASH_FLOW&size=5")
        assertEquals(1, linePage.get("page").get("total_items").asInt())
        assertEquals(
            "OPERATING",
            linePage
                .get("items")
                .get(0)
                .get("section")
                .asString(),
        )
        assertEquals(
            "01-01-2000",
            linePage
                .get("items")
                .get(0)
                .get("effective_from")
                .asString(),
        )
        val none =
            get(tenant, "$CLASSIFICATIONS/reporting-lines?statement_code=EQUITY_COMPONENT")
        assertEquals(0, none.get("page").get("total_items").asInt())

        assertReported(tenant, account)
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId)
    }

    @Test
    fun `two administrators replacing at once both succeed, one after the other`() {
        val tenant = tenant()
        val account = createAccount(tenant, "1010")
        val path = "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$account/classifications"
        val second = lines.line(LineRow(tenant.packId, lineCode = "LINE_2"))

        val statuses =
            whileRowIsLocked(account) {
                listOf(tenant.line, second).map { line ->
                    { put(tenant, path, body(line)).andReturn().response.status }
                }
            }

        assertEquals(listOf(200, 200), statuses)
        val rows =
            changes
                .forEntity(tenant.organisationId, account)
                .filter { it.tableAffected == "gl_account_classification" }
        assertEquals(listOf("ADD", "MODIFY"), rows.map { it.changeKind })
        assertEquals(
            rows.last().newText,
            get(tenant, path)
                .get("items")
                .single()
                .get("reporting_line_id")
                .asString(),
        )
    }

    @Test
    fun `a set that changed since it was read is not overwritten`() {
        val tenant = tenant()
        val account = createAccount(tenant, "1010")
        val path = "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$account/classifications"
        val second = lines.line(LineRow(tenant.packId, lineCode = "LINE_2"))

        // Both read an unclassified account; the first to save wins.
        put(tenant, path, expecting(tenant.line)).andExpect { status { isOk() } }
        put(tenant, path, expecting(second)).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.gl_account_classifications_changed") }
        }
        assertEquals(tenant.line, lineOf(tenant, path))

        put(tenant, path, expecting(second, tenant.line)).andExpect { status { isOk() } }
        assertEquals(second, lineOf(tenant, path))
    }

    @Test
    fun `a line shown as its successor is the one a save expects`() {
        val tenant = tenant()
        val account = createAccount(tenant, "1010")
        val path = "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$account/classifications"
        put(tenant, path, body(tenant.line)).andExpect { status { isOk() } }
        val successor = replaceLine(tenant)

        assertEquals(successor, lineOf(tenant, path))
        put(tenant, path, expecting(successor, tenant.line)).andExpect { status { isConflict() } }
        put(tenant, path, expecting(successor, successor)).andExpect { status { isOk() } }
    }

    /** Ends the tenant's line the day before the business date and adds one of the same code. */
    private fun replaceLine(tenant: Tenant): UUID {
        database.ownerDsl
            .update(REPORTING_LINE)
            .set(REPORTING_LINE.EFFECTIVE_TO, BUSINESS_DATE.minusDays(1))
            .where(REPORTING_LINE.ID.eq(tenant.line))
            .execute()
        return lines.line(LineRow(tenant.packId, effectiveFrom = BUSINESS_DATE))
    }

    private fun lineOf(
        tenant: Tenant,
        path: String,
    ): UUID =
        get(tenant, path)
            .get("items")
            .single()
            .get("reporting_line_id")
            .asString()
            .let(UUID::fromString)

    /** A set of [lineId] that says the account was read with the lines [read]. */
    private fun expecting(
        lineId: UUID,
        vararg read: UUID,
    ): String {
        val ids = read.joinToString { "\"$it\"" }
        return """{"classifications":[${item(lineId)}],"expected_reporting_line_ids":[$ids]}"""
    }

    /**
     * Holds the account's row, in the mode a foreign-key check does not wait for, until every
     * action is waiting on a lock, so the actions truly overlap, then releases it and returns
     * their results.
     */
    private fun <T> whileRowIsLocked(
        accountId: UUID,
        actions: () -> List<() -> T>,
    ): List<T> =
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val futures =
                database.ownerDsl.transactionResult { transaction ->
                    val owner = transaction.dsl()
                    owner
                        .selectFrom(GL_ACCOUNT)
                        .where(GL_ACCOUNT.ID.eq(accountId))
                        .forNoKeyUpdate()
                        .fetch()
                    val running = actions().map { action -> executor.submit(Callable { action() }) }
                    awaitLockWaiters(running.size)
                    running
                }
            futures.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }
        }

    private fun awaitLockWaiters(expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (lockWaiters() < expected) {
            check(System.nanoTime() < deadline) {
                "$expected requests never waited on a lock at once"
            }
            Thread.onSpinWait()
        }
    }

    private fun lockWaiters(): Int =
        database.ownerDsl
            .fetchSingle(
                "select count(*) from pg_catalog.pg_stat_activity " +
                    "where datname = current_database() and wait_event_type = 'Lock'",
            ).get(0, Int::class.java)

    @Test
    fun `every route refuses the wrong authority and another tenant's account is not found`() {
        val tenant = tenant()
        val other = tenant()
        val account = createAccount(other, "1010")
        val path = "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$account/classifications"

        put(tenant, path, body(tenant.line)).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("accounting.gl_account_not_found") }
        }
        mockMvc
            .get(path) { with(authentication(token(tenant))) }
            .andExpect { status { isNotFound() } }
        val nothing = emptySet<String>()
        listOf(
            path,
            "$CLASSIFICATIONS/reporting-lines",
            "$CLASSIFICATIONS/requirements",
            "$CLASSIFICATIONS/incomplete",
        ).forEach { route ->
            mockMvc
                .get(route) { with(authentication(token(other, nothing))) }
                .andExpect { status { isForbidden() } }
        }
        put(other, path, body(other.line), authorities = setOf("gl_account.view"))
            .andExpect { status { isForbidden() } }
    }

    @Test
    fun `an invalid body, page or scheme is refused`() {
        val tenant = tenant()
        val account = createAccount(tenant, "1010")
        val path = "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$account/classifications"

        put(tenant, path, """{}""").andExpect { status { isBadRequest() } }
        put(tenant, path, """{"classifications":[{"scheme":"CASH_FLOW"}]}""")
            .andExpect { status { isBadRequest() } }
        put(
            tenant,
            path,
            """{"classifications":[${List(51) { item(tenant.line) }.joinToString()}]}""",
        ).andExpect { status { isBadRequest() } }
        put(tenant, path, body(uuidV7())).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.classification_line_invalid") }
        }
        mockMvc
            .get("$CLASSIFICATIONS/incomplete?scheme=OTHER") {
                with(authentication(token(tenant)))
            }.andExpect { status { isBadRequest() } }
        mockMvc
            .get("$CLASSIFICATIONS/reporting-lines?size=100000") {
                with(authentication(token(tenant)))
            }.andExpect { status { isBadRequest() } }
    }

    private fun tenant(): Tenant {
        val pack = packs.freshPack(MARKET)
        val parameters =
            packs.parametersOf(pack).filterNot { it.parameterKey == SCHEMES_KEY } +
                ProposedParameter(SCHEMES_KEY, null, """["CASH_FLOW"]""", "ADR 0061 A5")
        packs.approved(
            tenants.createPlatformOperator("classification-api-maker"),
            tenants.createPlatformOperator("classification-api-checker"),
            pack,
            FROM,
            parameters,
        )
        val organisationId = bindings.insertOrganisation(market = MARKET, status = "ACTIVE")
        bindings.insertBusinessDate(organisationId, BUSINESS_DATE)
        bindings.insertBinding(organisationId, pack.id, "ACTIVE", effectiveFrom = FROM)
        val actor = packs.bareUser("classification-api-actor")
        tenants.grantTenantPermissionsWithViews(
            organisationId,
            actor,
            "gl_account.create",
            "gl_account.update",
            "gl_account.submit",
        )
        return Tenant(organisationId, actor, pack.id, lines.line(LineRow(pack.id)))
    }

    private fun createAccount(
        tenant: Tenant,
        code: String,
    ): UUID =
        mockMvc
            .post(ApiPaths.ACCOUNTING_GL_ACCOUNTS) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content =
                    """{"code":"$code","name":"Account","account_class":"ASSET",""" +
                    """"usage":"POSTABLE"}"""
                with(authentication(token(tenant)))
            }.andExpect { status { isCreated() } }
            .body()
            .get("id")
            .asString()
            .let(UUID::fromString)

    /** Once approved, the account is the one item of the RETURN_LINE report. */
    private fun assertReported(
        tenant: Tenant,
        account: UUID,
    ) {
        approve(tenant, account)
        val incomplete = get(tenant, "$CLASSIFICATIONS/incomplete?scheme=RETURN_LINE")
        assertEquals(1, incomplete.get("page").get("total_items").asInt())
        val item = incomplete.get("items").get(0)
        assertEquals(account.toString(), item.get("account_id").asString())
        assertEquals("1010", item.get("code").asString())
        assertEquals("Account", item.get("name").asString())
        assertEquals("ASSET", item.get("account_class").asString())
        assertEquals("ACTIVE", item.get("status").asString())
        assertEquals("RETURN_LINE", item.get("missing").get(0).asString())
    }

    private fun approve(
        tenant: Tenant,
        accountId: UUID,
    ) {
        val checker = packs.bareUser("classification-api-second")
        tenants.grantTenantPermissionsWithViews(
            tenant.organisationId,
            checker,
            "gl_account.approve",
        )
        transition(tenant, accountId, "submit")
        transition(tenant.asActor(checker), accountId, "approve")
    }

    private fun transition(
        tenant: Tenant,
        accountId: UUID,
        transition: String,
    ) {
        mockMvc
            .post("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$accountId/$transition") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                with(authentication(token(tenant, AUTHORITIES + "gl_account.$transition")))
            }.andExpect { status { isOk() } }
    }

    private fun body(lineId: UUID) = """{"classifications":[${item(lineId)}]}"""

    private fun item(lineId: UUID) =
        """{"scheme":"CASH_FLOW","statement_code":"CASH_FLOW","reporting_line_id":"$lineId"}"""

    private fun put(
        tenant: Tenant,
        path: String,
        body: String,
        key: String = uuidV7().toString(),
        authorities: Set<String> = AUTHORITIES,
    ): ResultActionsDsl =
        mockMvc.put(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token(tenant, authorities)))
        }

    private fun get(
        tenant: Tenant,
        path: String,
    ): JsonNode =
        mockMvc
            .get(path) { with(authentication(token(tenant))) }
            .andExpect { status { isOk() } }
            .body()

    private fun ResultActionsDsl.body(): JsonNode =
        andReturn().response.contentAsString.let { json.readTree(it) }

    private fun token(
        tenant: Tenant,
        authorities: Set<String> = AUTHORITIES,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = tenant.actor,
            keycloakSubject = "user-${tenant.actor}",
            organisationId = tenant.organisationId,
            membershipId = uuidV7(),
            branchId = null,
            email = "${tenant.actor}@classification.test",
            fullName = "Classification actor",
            permissions = authorities,
        ),
    )

    private class Tenant(
        val organisationId: UUID,
        val actor: UUID,
        val packId: UUID,
        val line: UUID,
    ) {
        fun asActor(other: UUID) = Tenant(organisationId, other, packId, line)
    }

    private companion object {
        const val CLASSIFICATIONS = ApiPaths.ACCOUNTING_CLASSIFICATIONS
        const val MARKET = "XA"
        const val WAIT_SECONDS = 20L
        const val SCHEMES_KEY = "required_classification_schemes"
        val AUTHORITIES = setOf("gl_account.view", "gl_account.create", "gl_account.update")
        val FROM: LocalDate = LocalDate.of(2089, 1, 1)
        val BUSINESS_DATE: LocalDate = LocalDate.of(2089, 6, 1)
    }
}
