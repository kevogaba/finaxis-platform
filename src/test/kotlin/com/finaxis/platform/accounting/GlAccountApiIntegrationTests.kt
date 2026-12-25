package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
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
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The chart-of-accounts REST surface over HTTP (#52, ADR 0051): the real security chain, the
 * idempotency filter and SERIALIZABLE boundary, the services and PostgreSQL.
 *
 * The token carries the coarse authority each route's `@PreAuthorize` reads; what a caller may
 * actually do is the database's grants, which the services check. A test that proves a service
 * refusal therefore gives the token the authority and the database role less.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class GlAccountApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val json = JsonMapper.builder().build()

    @Test
    fun `an account is created, submitted and approved by a second person over HTTP`() {
        val tenant = tenant("flow")

        val created = createAccount(tenant, tenant.maker, "1010")
        val id = created.id()
        assertEquals("DRAFT", created.text("status"))
        assertEquals("1010", created.text("code"))
        assertEquals("DEBIT", created.text("normal_balance"))

        act(tenant, tenant.maker, id, "submit").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("PENDING_APPROVAL") }
        }
        act(tenant, tenant.checker, id, "approve").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("ACTIVE") }
            jsonPath("$.created_by.id") { value(tenant.maker.toString()) }
            jsonPath("$.submitted_by.id") { value(tenant.maker.toString()) }
            jsonPath("$.approved_by.id") { value(tenant.checker.toString()) }
        }

        assertEquals(
            listOf("SUBMIT", "APPROVE"),
            dsl
                .select(GL_ACCOUNT_TRANSITION_LOG.TRANSITION_NAME)
                .from(GL_ACCOUNT_TRANSITION_LOG)
                .where(GL_ACCOUNT_TRANSITION_LOG.ENTITY_ID.eq(UUID.fromString(id)))
                .orderBy(GL_ACCOUNT_TRANSITION_LOG.CREATED_AT)
                .fetch(GL_ACCOUNT_TRANSITION_LOG.TRANSITION_NAME),
        )
    }

    @Test
    fun `the maker cannot approve the account they submitted`() {
        val tenant = tenant("self")
        val id = createAccount(tenant, tenant.maker, "1010").id()
        act(tenant, tenant.maker, id, "submit").andExpect { status { isOk() } }

        act(tenant, tenant.maker, id, "approve").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.gl_account_self_approval") }
        }

        assertEquals("PENDING_APPROVAL", statusOf(id))
    }

    @Test
    fun `a caller without gl_account create gets the named 403 and nothing is written`() {
        val tenant = tenant("nocreate")
        val viewer = seedUser()
        tenants.grantTenantPermissionsExactly(tenant.organisationId, viewer, "gl_account.view")

        // The token has the route authority, so the refusal is the service's, from the database.
        create(tenant, viewer, "1010").andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: gl_account.create.") }
        }

        assertEquals(0, rowCount(tenant.organisationId))
    }

    @Test
    fun `another tenant's account is a 404 on every read and act and stays unchanged`() {
        val mine = tenant("mine")
        val theirs = tenant("theirs")
        val foreign = createAccount(theirs, theirs.maker, "1010").id()
        val before = snapshot(foreign)

        listOf("", "/ancestry").forEach { suffix ->
            mockMvc
                .get("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$foreign$suffix") {
                    with(authentication(token(mine, mine.maker)))
                }.andExpect {
                    status { isNotFound() }
                    jsonPath("$.code") { value("accounting.gl_account_not_found") }
                }
        }
        post(
            mine,
            mine.maker,
            "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$foreign",
            """{"name":"Hijacked"}""",
            patch = true,
        ).andExpect { status { isNotFound() } }
        listOf("submit", "approve", "reject", "deactivate", "cancel").forEach { act ->
            act(mine, mine.maker, foreign, act).andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value("accounting.gl_account_not_found") }
            }
        }

        assertEquals(before, snapshot(foreign), "another tenant's row must not move")
    }

    @Test
    fun `a parent that is another tenant's header is refused and writes nothing`() {
        val mine = tenant("parentmine")
        val theirs = tenant("parenttheirs")
        val foreignHeader = createAccount(theirs, theirs.maker, "1000", usage = "HEADER").id()
        act(theirs, theirs.maker, foreignHeader, "submit").andExpect { status { isOk() } }
        act(theirs, theirs.checker, foreignHeader, "approve").andExpect { status { isOk() } }

        create(mine, mine.maker, "1010", parent = foreignHeader).andExpect {
            status { is4xxClientError() }
        }

        assertEquals(0, rowCount(mine.organisationId))
    }

    @Test
    fun `a rejected account returns to draft with its reason and can be cancelled by an admin`() {
        val tenant = tenant("reject")
        val id = createAccount(tenant, tenant.maker, "1010").id()
        act(tenant, tenant.maker, id, "submit").andExpect { status { isOk() } }

        act(tenant, tenant.checker, id, "reject", "Wrong class").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("DRAFT") }
            jsonPath("$.status_reason") { value("Wrong class") }
        }
        act(tenant, tenant.checker, id, "cancel", "Author left").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
        }

        assertEquals("CANCELLED", statusOf(id))
        assertTrue(list(tenant, "size=10").codes().isEmpty(), "a cancelled draft is not listed")
    }

    @Test
    fun `an active account is deactivated with a reason and kept`() {
        val tenant = tenant("deactivate")
        val id = createAccount(tenant, tenant.maker, "1010").id()
        act(tenant, tenant.maker, id, "submit").andExpect { status { isOk() } }
        act(tenant, tenant.checker, id, "approve").andExpect { status { isOk() } }

        act(tenant, tenant.maker, id, "deactivate", "Branch closed").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("INACTIVE") }
        }

        assertEquals("INACTIVE", statusOf(id))
        assertEquals(1, rowCount(tenant.organisationId))
    }

    @Test
    fun `a reject without a reason is refused and the account stays pending`() {
        val tenant = tenant("noreason")
        val id = createAccount(tenant, tenant.maker, "1010").id()
        act(tenant, tenant.maker, id, "submit").andExpect { status { isOk() } }

        post(tenant, tenant.checker, "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$id/reject", "{}")
            .andExpect { status { is4xxClientError() } }

        assertEquals("PENDING_APPROVAL", statusOf(id))
    }

    @Test
    fun `the PLATFORM organisation is refused on a read and a write over the real stack`() {
        val platform = Tenant(PlatformOrganisation.ID, seedUser(), seedUser())

        mockMvc
            .get(ApiPaths.ACCOUNTING_GL_ACCOUNTS) {
                with(authentication(token(platform, platform.maker)))
            }.andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("tenant_context_required") }
            }
        create(platform, platform.maker, "1010").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("tenant_context_required") }
        }

        assertEquals(0, rowCount(PlatformOrganisation.ID))
    }

    @Test
    fun `the same key with a different body is the platform's idempotency conflict`() {
        val tenant = tenant("reuse")
        val key = uuidV7().toString()
        create(tenant, tenant.maker, "1010", key).andExpect { status { isCreated() } }

        create(tenant, tenant.maker, "1020", key).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("idempotency_key_reused") }
        }

        assertEquals(1, rowCount(tenant.organisationId))
    }

    @Test
    fun `a malformed path id or page size is a 400, never a 500`() {
        val tenant = tenant("malformed")

        mockMvc
            .get("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/not-a-uuid") {
                with(authentication(token(tenant, tenant.maker)))
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("invalid_parameter") }
            }
        post(tenant, tenant.maker, "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/not-a-uuid/submit", "{}")
            .andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("invalid_parameter") }
            }
        listOf("0", "101", "x").forEach { size ->
            mockMvc
                .get("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}?size=$size") {
                    with(authentication(token(tenant, tenant.maker)))
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("invalid_parameter") }
                }
        }
    }

    @Test
    fun `a create replayed with the same key returns the same response and one row`() {
        val tenant = tenant("replay")
        val key = uuidV7().toString()

        val first = create(tenant, tenant.maker, "1010", key).andReturn().response
        val second = create(tenant, tenant.maker, "1010", key).andReturn().response

        assertEquals(201, first.status)
        assertEquals(201, second.status)
        assertEquals(first.contentAsString, second.contentAsString)
        assertEquals(first.getHeader("Location"), second.getHeader("Location"))
        assertNull(first.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals("true", second.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(1, rowCount(tenant.organisationId))
    }

    @Test
    fun `a duplicate code is a 409 and a malformed body a 400, neither a 500`() {
        val tenant = tenant("errors")
        createAccount(tenant, tenant.maker, "1010")

        create(tenant, tenant.maker, "1010").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.gl_account_duplicate_code") }
        }
        post(tenant, tenant.maker, ApiPaths.ACCOUNTING_GL_ACCOUNTS, """{"code":"bad code"}""")
            .andExpect { status { isBadRequest() } }
        assertEquals(1, rowCount(tenant.organisationId))
    }

    @Test
    fun `the list pages in code order with a next cursor and ends without one`() {
        val tenant = tenant("paging")
        listOf("1030", "1010", "1020").forEach { createAccount(tenant, tenant.maker, it) }

        val first = list(tenant, "size=2")
        assertEquals(listOf("1010", "1020"), first.codes())
        assertEquals("1020", first.text("next_cursor"))
        assertEquals(2, first.node("page_size").asInt())

        val second = list(tenant, "size=2&cursor=${first.text("next_cursor")}")
        assertEquals(listOf("1030"), second.codes())
        assertTrue(second.node("next_cursor").isNull)
    }

    @Test
    fun `the control filter lists only control accounts, still in code order and paged`() {
        val tenant = tenant("control-filter")
        createAccount(tenant, tenant.maker, "1010")
        listOf("2200", "2100", "2300").forEach { code ->
            post(
                tenant,
                tenant.maker,
                ApiPaths.ACCOUNTING_GL_ACCOUNTS,
                """{"code":"$code","name":"Control $code","account_class":"LIABILITY",""" +
                    """"usage":"POSTABLE","is_control_account":true,""" +
                    """"control_subledger_kind":"${kindOf(code)}"}""",
            ).andExpect { status { isCreated() } }
        }

        val first = list(tenant, "control=true&size=2")
        assertEquals(listOf("2100", "2200"), first.codes())
        assertEquals("2200", first.text("next_cursor"))
        val second = list(tenant, "control=true&size=2&cursor=2200")
        assertEquals(listOf("2300"), second.codes())
        assertTrue(second.node("next_cursor").isNull)
        assertEquals(listOf("1010"), list(tenant, "control=false").codes())
        assertEquals(
            listOf("1010", "2100", "2200", "2300"),
            list(tenant, "size=10").codes(),
            "no filter lists every account",
        )
    }

    @Test
    fun `an approved header is the ancestry of its child and an amendment is a patch`() {
        val tenant = tenant("ancestry")
        val header = createAccount(tenant, tenant.maker, "1000", usage = "HEADER").id()
        act(tenant, tenant.maker, header, "submit").andExpect { status { isOk() } }
        act(tenant, tenant.checker, header, "approve").andExpect { status { isOk() } }
        val child = createAccount(tenant, tenant.maker, "1010", parent = header).id()

        mockMvc
            .get("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$child/ancestry") {
                with(authentication(token(tenant, tenant.maker)))
            }.andExpect {
                status { isOk() }
                jsonPath("$.items.length()") { value(1) }
                jsonPath("$.items[0].code") { value("1000") }
            }

        post(
            tenant,
            tenant.maker,
            "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$child",
            """{"name":"Cash on hand","parent_account_id":null}""",
            patch = true,
        ).andExpect {
            status { isOk() }
            jsonPath("$.name") { value("Cash on hand") }
            jsonPath("$.parent_account_id") { value(null) }
            jsonPath("$.row_version") { value(1) }
        }
    }

    @Test
    fun `an omitted currency is the functional currency and an explicit one is kept`() {
        val tenant = tenant("ccy-create")

        val functional = createAccount(tenant, tenant.maker, "1010")
        val foreign =
            body(tenant, "1011", """"currency_code":"USD"""")
                .andExpect { status { isCreated() } }
                .andReturn()
                .response
                .contentAsString
                .let { ApiResult(json.readTree(it)) }

        assertEquals("KES", functional.text("currency_code"))
        assertTrue(functional.node("designation").isNull)
        assertEquals("USD", foreign.text("currency_code"))
        assertEquals("USD", storedCurrency(foreign.id()))
    }

    @Test
    fun `a malformed currency is a 400 and an unusable one a named 422, writing nothing`() {
        val tenant = tenant("ccy-bad")

        listOf("usd", "US", "USDX", "").forEach { code ->
            body(tenant, "1010", """"currency_code":"$code"""").andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("validation_failed") }
            }
        }
        listOf("ABC", "XXX", "XAU").forEach { code ->
            body(tenant, "1010", """"currency_code":"$code"""").andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value("accounting.currency_invalid") }
            }
        }
        body(tenant, "1010", """"designation":"NOPE"""").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("invalid_json") }
        }
        assertEquals(0, rowCount(tenant.organisationId))
    }

    @Test
    fun `the currency is patched on a draft, cannot be cleared and is frozen once approved`() {
        val tenant = tenant("ccy-patch")
        val id = createAccount(tenant, tenant.maker, "1010").id()
        val path = "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$id"

        post(tenant, tenant.maker, path, """{"currency_code":"EUR"}""", patch = true)
            .andExpect {
                status { isOk() }
                jsonPath("$.currency_code") { value("EUR") }
            }
        post(tenant, tenant.maker, path, """{"currency_code":null}""", patch = true)
            .andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("validation_failed") }
            }
        post(tenant, tenant.maker, path, """{"currency_code":"eur"}""", patch = true)
            .andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("validation_failed") }
            }
        post(tenant, tenant.maker, path, """{"currency_code":"XXX"}""", patch = true)
            .andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value("accounting.currency_invalid") }
            }
        assertEquals("EUR", storedCurrency(id))

        act(tenant, tenant.maker, id, "submit").andExpect { status { isOk() } }
        act(tenant, tenant.checker, id, "approve").andExpect { status { isOk() } }
        post(tenant, tenant.maker, path, """{"currency_code":"USD"}""", patch = true)
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("accounting.gl_account_not_amendable") }
            }
        assertEquals("EUR", storedCurrency(id))

        // Restating the current value is no change: 200, and the row is not touched.
        post(tenant, tenant.maker, path, """{"currency_code":"EUR"}""", patch = true)
            .andExpect {
                status { isOk() }
                jsonPath("$.row_version") { value(rowVersionOf(id)) }
            }
        val before = snapshot(id)
        post(tenant, tenant.maker, path, """{"currency_code":"EUR"}""", patch = true)
            .andExpect { status { isOk() } }
        assertEquals(before, snapshot(id))

        post(tenant, tenant.maker, path, """{"designation":"FX_ROUNDING"}""", patch = true)
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("accounting.gl_account_not_amendable") }
            }
        assertEquals(before, snapshot(id))
    }

    @Test
    fun `the FX rounding designation is set, held by one live account and cleared by null`() {
        val tenant = tenant("designation")
        val rounding =
            """"account_class":"INCOME","manual_posting_allowed":true,""" +
                """"designation":"FX_ROUNDING""""
        val first =
            body(tenant, "4010", rounding, accountClass = false)
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.designation") { value("FX_ROUNDING") }
                }.andReturn()
                .response
                .contentAsString
                .let { ApiResult(json.readTree(it)) }
                .id()

        body(tenant, "4011", rounding, accountClass = false).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.gl_account_designation_taken") }
        }
        assertEquals(1, rowCount(tenant.organisationId))

        post(
            tenant,
            tenant.maker,
            "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$first",
            """{"designation":null}""",
            patch = true,
        ).andExpect {
            status { isOk() }
            jsonPath("$.designation") { value(null) }
        }
        body(tenant, "4011", rounding, accountClass = false).andExpect { status { isCreated() } }
    }

    @Test
    fun `a foreign FX rounding account is a named 422`() {
        val tenant = tenant("designation-ccy")

        body(
            tenant,
            "4010",
            """"account_class":"INCOME","manual_posting_allowed":true,""" +
                """"designation":"FX_ROUNDING","currency_code":"USD"""",
            accountClass = false,
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.gl_account_designation_invalid") }
        }
        assertEquals(0, rowCount(tenant.organisationId))
    }

    private fun body(
        tenant: Tenant,
        code: String,
        extra: String,
        accountClass: Boolean = true,
    ): ResultActionsDsl {
        val klass = if (accountClass) """"account_class":"ASSET",""" else ""
        return post(
            tenant,
            tenant.maker,
            ApiPaths.ACCOUNTING_GL_ACCOUNTS,
            """{"code":"$code","name":"Account $code",$klass"usage":"POSTABLE",$extra}""",
        )
    }

    private fun rowVersionOf(id: String): Long =
        dsl
            .select(GL_ACCOUNT.ROW_VERSION)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.ID.eq(UUID.fromString(id)))
            .fetchOne(GL_ACCOUNT.ROW_VERSION) ?: error("missing account")

    private fun storedCurrency(id: String): String? =
        dsl
            .select(GL_ACCOUNT.CURRENCY_CODE)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.ID.eq(UUID.fromString(id)))
            .fetchOne(GL_ACCOUNT.CURRENCY_CODE)

    private fun createAccount(
        tenant: Tenant,
        actor: UUID,
        code: String,
        usage: String = "POSTABLE",
        parent: String? = null,
    ): ApiResult =
        create(tenant, actor, code, usage = usage, parent = parent)
            .andExpect { status { isCreated() } }
            .andReturn()
            .response
            .contentAsString
            .let { ApiResult(json.readTree(it)) }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun create(
        tenant: Tenant,
        actor: UUID,
        code: String,
        key: String = uuidV7().toString(),
        usage: String = "POSTABLE",
        parent: String? = null,
    ): ResultActionsDsl {
        val parentField = parent?.let { ""","parent_account_id":"$it"""" }.orEmpty()
        return post(
            tenant,
            actor,
            ApiPaths.ACCOUNTING_GL_ACCOUNTS,
            """{"code":"$code","name":"Account $code","account_class":"ASSET",""" +
                """"usage":"$usage"$parentField}""",
            key = key,
        )
    }

    private fun act(
        tenant: Tenant,
        actor: UUID,
        id: String,
        act: String,
        reason: String = "ok",
    ): ResultActionsDsl =
        post(
            tenant,
            actor,
            "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$id/$act",
            """{"reason":"$reason"}""",
        )

    private fun list(
        tenant: Tenant,
        query: String,
    ): ApiResult =
        mockMvc
            .get("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}?$query") {
                with(authentication(token(tenant, tenant.maker)))
            }.andExpect { status { isOk() } }
            .andReturn()
            .response
            .contentAsString
            .let { ApiResult(json.readTree(it)) }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun post(
        tenant: Tenant,
        actor: UUID,
        path: String,
        body: String,
        key: String = uuidV7().toString(),
        patch: Boolean = false,
    ): ResultActionsDsl =
        if (patch) {
            mockMvc.patch(path) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
                contentType = MediaType.APPLICATION_JSON
                content = body
                with(authentication(token(tenant, actor)))
            }
        } else {
            mockMvc.post(path) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
                contentType = MediaType.APPLICATION_JSON
                content = body
                with(authentication(token(tenant, actor)))
            }
        }

    private fun token(
        tenant: Tenant,
        actor: UUID,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = tenant.organisationId,
            membershipId = uuidV7(),
            branchId = null,
            email = "$actor@gl-api.test",
            fullName = "GL API actor",
            permissions = AUTHORITIES,
        ),
    )

    private fun tenant(label: String): Tenant {
        val maker = seedUser()
        val checker = seedUser()
        val organisationId = tenants.createActiveOrganisation("glapi-$label", maker)
        tenants.grantTenantAdmin(organisationId, checker)
        return Tenant(organisationId, maker, checker)
    }

    private fun kindOf(code: String): String =
        when (code) {
            "2100" -> "SAVINGS_DEPOSITS"
            "2200" -> "SHARE_CAPITAL"
            else -> "LOAN_PRINCIPAL"
        }

    private fun statusOf(id: String): String? =
        dsl
            .select(GL_ACCOUNT.STATUS)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.ID.eq(UUID.fromString(id)))
            .fetchOne(GL_ACCOUNT.STATUS)

    /** The status and row version, which any write to the row would move. */
    private fun snapshot(id: String) =
        dsl
            .select(GL_ACCOUNT.STATUS, GL_ACCOUNT.ROW_VERSION, GL_ACCOUNT.ACCOUNT_NAME)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.ID.eq(UUID.fromString(id)))
            .fetchOne()
            ?.intoList()

    private fun rowCount(organisationId: UUID): Int =
        dsl.fetchCount(GL_ACCOUNT, GL_ACCOUNT.ORGANISATION_ID.eq(organisationId))

    private fun seedUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "glapi-$id")
            .set(USER_ACCOUNT.EMAIL, "glapi-$id@seed.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "glapi")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private class Tenant(
        val organisationId: UUID,
        val maker: UUID,
        val checker: UUID,
    )

    private class ApiResult(
        private val root: tools.jackson.databind.JsonNode,
    ) {
        fun node(field: String): tools.jackson.databind.JsonNode = root.get(field)

        fun text(field: String): String = root.get(field).asString()

        fun id(): String = text("id")

        fun codes(): List<String> = root.get("items").values().map { it.get("code").asString() }
    }

    private companion object {
        val AUTHORITIES =
            setOf(
                "gl_account.view",
                "gl_account.create",
                "gl_account.update",
                "gl_account.submit",
                "gl_account.approve",
                "gl_account.deactivate",
                "accounting_draft.cancel",
            )
    }
}
