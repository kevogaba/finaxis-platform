package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountFilter
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountPage
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.ListGlAccountsCommand
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.RecordActors
import com.finaxis.platform.accounting.application.UpdateGlAccountCommand
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiExceptionHandler
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiProblemFactory
import com.finaxis.platform.common.web.api.ApiProblemWriter
import com.finaxis.platform.common.web.api.WebJsonConfiguration
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.idempotency.IdempotencyProperties
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.common.web.versioning.ApiVersioningConfiguration
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@WebMvcTest(controllers = [GlAccountController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    GlAccountControllerTests.TestSecurityConfiguration::class,
    GlAccountController::class,
)
@Suppress("TooManyFunctions", "LargeClass")
class GlAccountControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @org.springframework.boot.test.context.TestConfiguration
        @org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
        class TestSecurityConfiguration {
            @org.springframework.context.annotation.Bean
            fun testSecurityFilterChain(
                http: org.springframework.security.config.annotation.web.builders.HttpSecurity,
            ): org.springframework.security.web.SecurityFilterChain =
                http
                    .csrf { it.disable() }
                    .authorizeHttpRequests { it.anyRequest().authenticated() }
                    .build()

            @org.springframework.context.annotation.Bean
            fun idempotencyKeyFilter(
                problemFactory: ApiProblemFactory,
                jsonCodec: ApiJsonCodec,
            ): org.springframework.boot.web.servlet.FilterRegistrationBean<IdempotencyKeyFilter> =
                org.springframework.boot.web.servlet.FilterRegistrationBean(
                    IdempotencyKeyFilter(
                        IdempotencyProperties(),
                        ApiProblemWriter(problemFactory, jsonCodec),
                    ),
                )
        }

        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var chart: ChartOfAccountsService

        @MockitoBean
        private lateinit var lifecycle: GlAccountLifecycleService

        @MockitoBean
        private lateinit var actors: RecordActorQueryService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()

        @BeforeEach
        fun installContext() {
            doReturn(AccountingContext(organisationId, null, actorId)).whenever(contexts).require()
        }

        @Test
        fun `the list is a keyset page in snake case and its cursor is the last code`() {
            val first = account("1010", "Cash")
            val second = account("1020", "Bank", description = "Operating account")
            doReturn(GlAccountPage(listOf(first, second), AccountCode("1020"), 2))
                .whenever(chart)
                .list(any())
            val maker = ActorRef(uuidV7(), "Maker", member = true)
            doReturn(mapOf(first.id to RecordActors(maker, maker, null)))
                .whenever(actors)
                .ofGlAccounts(organisationId, actorId, listOf(first.id, second.id))

            mockMvc
                .get(ApiPaths.ACCOUNTING_GL_ACCOUNTS) {
                    param("cursor", "1000")
                    param("size", "2")
                    with(authentication(token("gl_account.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items.length()") { value(2) }
                    jsonPath("$.items[0].id") { value(first.id.toString()) }
                    jsonPath("$.items[0].code") { value("1010") }
                    jsonPath("$.items[0].account_class") { value("ASSET") }
                    jsonPath("$.items[0].usage") { value("POSTABLE") }
                    jsonPath("$.items[0].status") { value("ACTIVE") }
                    jsonPath("$.items[0].normal_balance") { value("DEBIT") }
                    jsonPath("$.items[0].is_contra_account") { value(false) }
                    jsonPath("$.items[0].manual_posting_allowed") { value(true) }
                    jsonPath("$.items[0].is_control_account") { value(false) }
                    jsonPath("$.items[0].row_version") { value(3) }
                    jsonPath("$.items[0].parent_account_id") { value(null) }
                    jsonPath("$.items[0].created_by.id") { value(maker.id.toString()) }
                    jsonPath("$.items[0].submitted_by.display_name") { value("Maker") }
                    jsonPath("$.items[0].approved_by") { value(null) }
                    jsonPath("$.items[1].created_by") { value(null) }
                    jsonPath("$.items[1].description") { value("Operating account") }
                    jsonPath("$.next_cursor") { value("1020") }
                    jsonPath("$.page_size") { value(2) }
                }

            val command = argumentCaptor<ListGlAccountsCommand>()
            verify(chart).list(command.capture())
            assertEquals(AccountCode("1000"), command.firstValue.afterCode)
            assertEquals(2, command.firstValue.pageSize)
            assertEquals(organisationId, command.firstValue.organisationId)
            assertEquals(actorId, command.firstValue.actorId)
        }

        @Test
        fun `the last page has no next cursor and the default size applies`() {
            doReturn(GlAccountPage(listOf(account("1010", "Cash")), null, 25))
                .whenever(chart)
                .list(any())

            mockMvc
                .get(ApiPaths.ACCOUNTING_GL_ACCOUNTS) {
                    with(authentication(token("gl_account.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.next_cursor") { value(null) }
                    jsonPath("$.page_size") { value(25) }
                }

            val command = argumentCaptor<ListGlAccountsCommand>()
            verify(chart).list(command.capture())
            assertNull(command.firstValue.afterCode)
            assertNull(command.firstValue.pageSize, "the service applies the platform default")
        }

        @Test
        fun `the control filter reaches the service as a flag and a bad value is a 400`() {
            doReturn(GlAccountPage(emptyList(), null, 25)).whenever(chart).list(any())

            listOf("true" to true, "false" to false).forEach { (raw, flag) ->
                mockMvc
                    .get(ApiPaths.ACCOUNTING_GL_ACCOUNTS) {
                        param("control", raw)
                        with(authentication(token("gl_account.view")))
                    }.andExpect { status { isOk() } }
                val command = argumentCaptor<ListGlAccountsCommand>()
                verify(chart, atLeastOnce()).list(command.capture())
                assertEquals(flag, command.lastValue.filter.isControlAccount)
            }
            mockMvc
                .get(ApiPaths.ACCOUNTING_GL_ACCOUNTS) {
                    param("control", "maybe")
                    with(authentication(token("gl_account.view")))
                }.andExpect { status { isBadRequest() } }
        }

        @Test
        fun `every filter reaches the service and an unknown value is a 400`() {
            doReturn(GlAccountPage(emptyList(), null, 25)).whenever(chart).list(any())

            mockMvc
                .get(ApiPaths.ACCOUNTING_GL_ACCOUNTS) {
                    param("q", "cash")
                    param("control", "true")
                    param("status", "ACTIVE")
                    param("account_class", "ASSET")
                    param("account_usage", "POSTABLE")
                    param("currency_code", "USD")
                    param("balance_watch", "CLEARING")
                    with(authentication(token("gl_account.view")))
                }.andExpect { status { isOk() } }

            val command = argumentCaptor<ListGlAccountsCommand>()
            verify(chart).list(command.capture())
            assertEquals(
                GlAccountFilter(
                    isControlAccount = true,
                    search = "cash",
                    status = GlAccountStatus.ACTIVE,
                    accountClass = AccountClass.ASSET,
                    usage = AccountUsage.POSTABLE,
                    currencyCode = "USD",
                    balanceWatch = BalanceWatchKind.CLEARING,
                ),
                command.firstValue.filter,
            )
            listOf("status", "account_class", "account_usage", "balance_watch").forEach { name ->
                mockMvc
                    .get(ApiPaths.ACCOUNTING_GL_ACCOUNTS) {
                        param(name, "SOMETHING")
                        with(authentication(token("gl_account.view")))
                    }.andExpect { status { isBadRequest() } }
            }
        }

        @Test
        fun `an unparseable cursor is a 400 invalid_parameter, never a 500`() {
            listOf("not a code", "a".repeat(AccountCode.MAX_LENGTH + 1), " ").forEach { cursor ->
                mockMvc
                    .get(ApiPaths.ACCOUNTING_GL_ACCOUNTS) {
                        param("cursor", cursor)
                        with(authentication(token("gl_account.view")))
                    }.andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("invalid_parameter") }
                    }
            }
            verify(chart, never()).list(any())
        }

        @Test
        fun `get and ancestry read through the gated service as the caller`() {
            val parent = account("1000", "Assets", usage = AccountUsage.HEADER)
            val child = account("1010", "Cash", parent = parent.id)
            doReturn(child).whenever(chart).get(organisationId, child.id, actorId)
            doReturn(listOf(parent)).whenever(chart).ancestry(organisationId, child.id, actorId)

            mockMvc
                .get("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/${child.id}") {
                    with(authentication(token("gl_account.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.parent_account_id") { value(parent.id.toString()) }
                }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/${child.id}/ancestry") {
                    with(authentication(token("gl_account.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items.length()") { value(1) }
                    jsonPath("$.items[0].code") { value("1000") }
                    jsonPath("$.items[0].usage") { value("HEADER") }
                }
        }

        @Test
        fun `create answers 201 with a Location and builds the command from the context only`() {
            val created = account("1010", "Cash", status = GlAccountStatus.DRAFT)
            doReturn(created).whenever(chart).create(any())
            doReturn(created).whenever(chart).get(organisationId, created.id, actorId)

            post(
                ApiPaths.ACCOUNTING_GL_ACCOUNTS,
                """
                {"code":"1010","name":"Cash","account_class":"ASSET","usage":"POSTABLE",
                 "manual_posting_allowed":true,"is_control_account":true,
                 "control_subledger_kind":"TELLER_CASH","is_contra_account":false}
                """.trimIndent(),
                "gl_account.create",
            ).andExpect {
                status { isCreated() }
                header { string("Location", "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/${created.id}") }
                jsonPath("$.status") { value("DRAFT") }
                jsonPath("$.id") { value(created.id.toString()) }
            }

            val command = argumentCaptor<CreateGlAccountCommand>()
            verify(chart).create(command.capture())
            with(command.firstValue) {
                assertEquals(organisationId, this.organisationId)
                assertEquals(actorId, this.actorId)
                assertEquals(AccountCode("1010"), code)
                assertEquals(AccountClass.ASSET, accountClass)
                assertTrue(manualPostingAllowed)
                assertTrue(isControlAccount)
                assertEquals(
                    com.finaxis.platform.accounting.ControlSubledgerKind.TELLER_CASH,
                    controlSubledgerKind,
                )
            }
        }

        @Test
        fun `the PLATFORM organisation is refused with tenant_context_required`() {
            doReturn(AccountingContext(PlatformOrganisation.ID, null, actorId))
                .whenever(contexts)
                .require()

            post(
                ApiPaths.ACCOUNTING_GL_ACCOUNTS,
                """{"code":"1010","name":"Cash","account_class":"ASSET","usage":"POSTABLE"}""",
                "gl_account.create",
            ).andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("tenant_context_required") }
            }
            mockMvc
                .get(ApiPaths.ACCOUNTING_GL_ACCOUNTS) {
                    with(authentication(token("gl_account.view")))
                }.andExpect {
                    status { isForbidden() }
                    jsonPath("$.code") { value("tenant_context_required") }
                }
            verify(chart, never()).create(any())
            verify(chart, never()).list(any())
        }

        @Test
        fun `malformed create bodies are 400s and never reach the service`() {
            val valid = """"account_class":"ASSET","usage":"POSTABLE""""
            val bodies =
                mapOf(
                    """{"code":"10 10","name":"Cash",$valid}""" to "validation_failed",
                    """{"code":"${"1".repeat(AccountCode.MAX_LENGTH + 1)}","name":"Cash",$valid}"""
                        to "validation_failed",
                    """{"code":"","name":"Cash",$valid}""" to "validation_failed",
                    """{"code":"1010","name":"${"n".repeat(201)}",$valid}""" to
                        "validation_failed",
                    """{"code":"1010","name":"  ",$valid}""" to "validation_failed",
                    """{"code":"1010","name":"Cash","usage":"POSTABLE"}""" to "validation_failed",
                    """{"code":"1010","name":"Cash","account_class":"NOPE","usage":"HEADER"}"""
                        to "invalid_json",
                    """{"code":"1010","name":"Cash",$valid,"organisation_id":"${uuidV7()}"}"""
                        to "invalid_json",
                    """{"code":"1010","name":"Cash",$valid,"actor_id":"${uuidV7()}"}""" to
                        "invalid_json",
                    """{"code":"1010","name":"Cash",$valid,"id":"${uuidV7()}"}""" to
                        "invalid_json",
                    """{"code":"1010","name":"Cash",$valid,"description":"${"d".repeat(1001)}"}"""
                        to "validation_failed",
                    """not json""" to "invalid_json",
                )

            bodies.forEach { (body, code) ->
                post(ApiPaths.ACCOUNTING_GL_ACCOUNTS, body, "gl_account.create")
                    .andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value(code) }
                    }
            }
            verify(chart, never()).create(any())
        }

        @Test
        fun `patch tells an absent field from an explicit null`() {
            val id = uuidV7()
            doReturn(account("1010", "Cash")).whenever(chart).get(organisationId, id, actorId)
            doReturn(account("1010", "Cash")).whenever(chart).update(any())

            patch(id, """{"name":"Renamed"}""").andExpect { status { isOk() } }
            patch(id, """{"description":null,"parent_account_id":null}""")
                .andExpect { status { isOk() } }
            patch(
                id,
                """{"description":"New","parent_account_id":"${uuidV7()}",""" +
                    """"control_subledger_kind":null,"is_control_account":false}""",
            ).andExpect { status { isOk() } }

            val commands = argumentCaptor<UpdateGlAccountCommand>()
            verify(chart, times(3)).update(commands.capture())
            val (renamed, cleared, assigned) = commands.allValues
            assertEquals("Renamed", renamed.name)
            assertEquals(Patch.Unchanged, renamed.description)
            assertEquals(Patch.Unchanged, renamed.parentAccountId)
            assertEquals(Patch.Unchanged, renamed.controlSubledgerKind)
            assertEquals(Patch.Set(null), cleared.description)
            assertEquals(Patch.Set(null), cleared.parentAccountId)
            assertNull(cleared.name)
            assertEquals(Patch.Set("New"), assigned.description)
            assertEquals(Patch.Set(null), assigned.controlSubledgerKind)
            assertEquals(false, assigned.isControlAccount)
            assertTrue(assigned.parentAccountId is Patch.Set)
            assertEquals(organisationId, renamed.organisationId)
            assertEquals(actorId, renamed.actorId)
            assertEquals(id, renamed.accountId)
        }

        @Test
        fun `create maps an omitted currency and designation to null and passes explicit ones`() {
            val created =
                account(
                    "4010",
                    "Rounding",
                    status = GlAccountStatus.DRAFT,
                    currencyCode = "USD",
                    designation = GlAccountDesignation.FX_ROUNDING,
                )
            doReturn(created).whenever(chart).create(any())
            doReturn(created).whenever(chart).get(organisationId, created.id, actorId)
            val base = """"code":"4010","name":"R","account_class":"INCOME","usage":"POSTABLE""""

            post(ApiPaths.ACCOUNTING_GL_ACCOUNTS, "{$base}", "gl_account.create")
                .andExpect { status { isCreated() } }
            post(
                ApiPaths.ACCOUNTING_GL_ACCOUNTS,
                """{$base,"currency_code":"USD","designation":"FX_ROUNDING"}""",
                "gl_account.create",
            ).andExpect {
                status { isCreated() }
                jsonPath("$.currency_code") { value("USD") }
                jsonPath("$.designation") { value("FX_ROUNDING") }
            }

            val commands = argumentCaptor<CreateGlAccountCommand>()
            verify(chart, times(2)).create(commands.capture())
            assertNull(commands.firstValue.currencyCode)
            assertNull(commands.firstValue.designation)
            assertEquals("USD", commands.secondValue.currencyCode)
            assertEquals(GlAccountDesignation.FX_ROUNDING, commands.secondValue.designation)
        }

        @Test
        fun `a malformed currency or unknown designation on create is a 400`() {
            val base = """"code":"4010","name":"R","account_class":"INCOME","usage":"POSTABLE""""
            mapOf(
                """{$base,"currency_code":"usd"}""" to "validation_failed",
                """{$base,"currency_code":"USDX"}""" to "validation_failed",
                """{$base,"designation":"NOPE"}""" to "invalid_json",
            ).forEach { (body, code) ->
                post(ApiPaths.ACCOUNTING_GL_ACCOUNTS, body, "gl_account.create").andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(code) }
                }
            }
            verify(chart, never()).create(any())
        }

        @Test
        fun `patch tells an absent currency and designation from an explicit null`() {
            val id = uuidV7()
            doReturn(account("1010", "Cash")).whenever(chart).get(organisationId, id, actorId)
            doReturn(account("1010", "Cash")).whenever(chart).update(any())

            patch(id, """{"name":"Renamed"}""").andExpect { status { isOk() } }
            patch(id, """{"currency_code":"USD","designation":null}""")
                .andExpect { status { isOk() } }
            patch(id, """{"designation":"FX_ROUNDING"}""").andExpect { status { isOk() } }

            val commands = argumentCaptor<UpdateGlAccountCommand>()
            verify(chart, times(3)).update(commands.capture())
            val (renamed, withCleared, assigned) = commands.allValues
            assertNull(renamed.currencyCode)
            assertEquals(Patch.Unchanged, renamed.designation)
            assertEquals("USD", withCleared.currencyCode)
            assertEquals(Patch.Set(null), withCleared.designation)
            assertNull(assigned.currencyCode)
            assertEquals(Patch.Set(GlAccountDesignation.FX_ROUNDING), assigned.designation)
        }

        @Test
        fun `a null, malformed or lower case currency on patch is a 400`() {
            val id = uuidV7()
            mapOf(
                """{"currency_code":null}""" to "validation_failed",
                """{"currency_code":"usd"}""" to "validation_failed",
                """{"currency_code":"US"}""" to "validation_failed",
                """{"designation":"NOPE"}""" to "invalid_json",
            ).forEach { (body, code) ->
                patch(id, body).andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(code) }
                }
            }
            verify(chart, never()).update(any())
        }

        @Test
        fun `a blank description is no description on create and patch`() {
            val id = uuidV7()
            val created = account("1010", "Cash", status = GlAccountStatus.DRAFT)
            doReturn(created).whenever(chart).create(any())
            doReturn(created).whenever(chart).get(organisationId, created.id, actorId)
            doReturn(created).whenever(chart).get(organisationId, id, actorId)
            doReturn(created).whenever(chart).update(any())

            post(
                ApiPaths.ACCOUNTING_GL_ACCOUNTS,
                """{"code":"1010","name":"Cash","account_class":"ASSET","usage":"POSTABLE",""" +
                    """"description":"   "}""",
                "gl_account.create",
            ).andExpect { status { isCreated() } }
            patch(id, """{"description":"  "}""").andExpect { status { isOk() } }

            val create = argumentCaptor<CreateGlAccountCommand>()
            verify(chart).create(create.capture())
            assertNull(create.firstValue.description)
            val update = argumentCaptor<UpdateGlAccountCommand>()
            verify(chart).update(update.capture())
            assertEquals(Patch.Set(null), update.firstValue.description)
        }

        @Test
        fun `an empty or malformed patch is a 400`() {
            val id = uuidV7()
            mapOf(
                "{}" to "validation_failed",
                """{"code":"bad code"}""" to "validation_failed",
                """{"name":"   "}""" to "validation_failed",
                """{"description":"${"d".repeat(1001)}"}""" to "validation_failed",
                """{"account_class":"LIABILITY"}""" to "invalid_json",
                """{"status":"ACTIVE"}""" to "invalid_json",
            ).forEach { (body, code) ->
                patch(id, body).andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(code) }
                }
            }
            verify(chart, never()).update(any())
        }

        @Test
        fun `each lifecycle act builds its command from the context and returns the account`() {
            val id = uuidV7()
            val account = account("1010", "Cash")
            doReturn(account).whenever(chart).get(organisationId, id, actorId)
            doReturn(account).whenever(lifecycle).submit(any())
            doReturn(account).whenever(lifecycle).approve(any())
            doReturn(account).whenever(lifecycle).reject(any())
            doReturn(account).whenever(lifecycle).deactivate(any())
            doReturn(account).whenever(lifecycle).cancelStranded(any())

            listOf(
                "submit" to "gl_account.submit",
                "approve" to "gl_account.approve",
                "reject" to "gl_account.approve",
                "deactivate" to "gl_account.deactivate",
                "cancel" to "accounting_draft.cancel",
            ).forEach { (act, authority) ->
                post(
                    "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$id/$act",
                    """{"reason":"because"}""",
                    authority,
                ).andExpect {
                    status { isOk() }
                    jsonPath("$.code") { value("1010") }
                }
            }

            val commands = argumentCaptor<GlAccountTransitionCommand>()
            verify(lifecycle).submit(commands.capture())
            verify(lifecycle).approve(commands.capture())
            verify(lifecycle).reject(commands.capture())
            verify(lifecycle).deactivate(commands.capture())
            verify(lifecycle).cancelStranded(commands.capture())
            commands.allValues.forEach {
                assertEquals(GlAccountTransitionCommand(organisationId, id, actorId, "because"), it)
            }
        }

        @Test
        fun `a lifecycle act needs no body`() {
            val id = uuidV7()
            doReturn(account("1010", "Cash")).whenever(chart).get(organisationId, id, actorId)
            doReturn(account("1010", "Cash")).whenever(lifecycle).submit(any())

            mockMvc
                .post("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$id/submit") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    with(authentication(token("gl_account.submit")))
                }.andExpect { status { isOk() } }
            verify(lifecycle).submit(
                eq(GlAccountTransitionCommand(organisationId, id, actorId, null)),
            )
        }

        @Test
        fun `a missing permission is a named 403 and a state conflict is a 409`() {
            doThrow(MissingPermissionException("gl_account.create"))
                .whenever(chart)
                .create(any())
            post(
                ApiPaths.ACCOUNTING_GL_ACCOUNTS,
                """{"code":"1010","name":"Cash","account_class":"ASSET","usage":"POSTABLE"}""",
                "gl_account.create",
            ).andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: gl_account.create.") }
            }

            val id = uuidV7()
            doThrow(ConflictException("accounting.gl_account_illegal_transition", "Not legal."))
                .whenever(lifecycle)
                .approve(any())
            post("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$id/approve", "{}", "gl_account.approve")
                .andExpect { status { isConflict() } }
        }

        @Test
        fun `a token without the route authority is refused before the service is asked`() {
            post(
                ApiPaths.ACCOUNTING_GL_ACCOUNTS,
                """{"code":"1010","name":"Cash","account_class":"ASSET","usage":"POSTABLE"}""",
                "gl_account.view",
            ).andExpect { status { isForbidden() } }
            verify(chart, never()).create(any())
        }

        private fun post(
            path: String,
            body: String,
            authority: String,
        ): ResultActionsDsl =
            mockMvc.post(path) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = body
                with(authentication(token(authority)))
            }

        private fun patch(
            id: UUID,
            body: String,
        ): ResultActionsDsl =
            mockMvc.patch("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$id") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = body
                with(authentication(token("gl_account.update")))
            }

        private fun token(authority: String) =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = actorId,
                    keycloakSubject = "user-$actorId",
                    organisationId = organisationId,
                    membershipId = uuidV7(),
                    email = "maker@acct.test",
                    fullName = "Maker",
                    permissions = setOf(authority),
                ),
            )

        @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
        private fun account(
            code: String,
            name: String,
            status: GlAccountStatus = GlAccountStatus.ACTIVE,
            usage: AccountUsage = AccountUsage.POSTABLE,
            parent: UUID? = null,
            description: String? = null,
            currencyCode: String = "KES",
            designation: GlAccountDesignation? = null,
        ) = GlAccount(
            id = uuidV7(),
            organisationId = organisationId,
            code = AccountCode(code),
            name = name,
            accountClass = AccountClass.ASSET,
            usage = usage,
            status = status,
            currencyCode = currencyCode,
            designation = designation,
            parentAccountId = parent,
            description = description,
            manualPostingAllowed = usage == AccountUsage.POSTABLE,
            rowVersion = 3,
        )
    }
