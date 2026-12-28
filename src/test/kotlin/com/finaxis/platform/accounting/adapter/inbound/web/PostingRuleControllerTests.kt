package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleCommand
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.ListPostingRuleVersionsQuery
import com.finaxis.platform.accounting.application.rules.ListPostingRulesQuery
import com.finaxis.platform.accounting.application.rules.PatchPostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDraftPatchService
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunProblem
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunResult
import com.finaxis.platform.accounting.application.rules.PostingRulePage
import com.finaxis.platform.accounting.application.rules.PostingRuleQueryService
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.application.rules.PostingRuleVersionDetail
import com.finaxis.platform.accounting.application.rules.PostingRuleVersionPreview
import com.finaxis.platform.accounting.application.rules.PostingRuleVersionTransitionCommand
import com.finaxis.platform.accounting.application.rules.PreviewPostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.SubmitPostingRuleVersionCommand
import com.finaxis.platform.accounting.domain.AccountResolution
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingRule
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiExceptionHandler
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiProblemFactory
import com.finaxis.platform.common.web.api.WebJsonConfiguration
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.common.web.versioning.ApiVersioningConfiguration
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.never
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
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@WebMvcTest(
    controllers = [PostingRuleController::class, PostingRuleVersionController::class],
    useDefaultFilters = false,
)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AccountingWebTestConfiguration::class,
    PostingRuleController::class,
    PostingRuleVersionController::class,
)
@Suppress("TooManyFunctions", "LargeClass")
class PostingRuleControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var rules: PostingRuleService

        @MockitoBean
        private lateinit var queries: PostingRuleQueryService

        @MockitoBean
        private lateinit var drafts: PostingRuleDraftPatchService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()

        @BeforeEach
        fun installContext() {
            doReturn(AccountingContext(organisationId, null, actorId)).whenever(contexts).require()
        }

        @Test
        fun `the rule list is a keyset page in snake case and passes its filter and bounds`() {
            val rule = rule("SAVINGS-DEPOSIT", "SAVINGS_DEPOSIT", productClass = "SAVINGS:REGULAR")
            doReturn(PostingRulePage(listOf(rule), nextCursor = "SAVINGS-DEPOSIT", pageSize = 5))
                .whenever(queries)
                .listRules(any())

            mockMvc
                .get(ApiPaths.ACCOUNTING_POSTING_RULES) {
                    param("cursor", "AAA-1")
                    param("size", "5")
                    param("event_code", "SAVINGS_DEPOSIT")
                    with(authentication(token("posting_rule.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].id") { value(rule.id.toString()) }
                    jsonPath("$.items[0].code") { value("SAVINGS-DEPOSIT") }
                    jsonPath("$.items[0].selector.event_code") { value("SAVINGS_DEPOSIT") }
                    jsonPath("$.items[0].selector.product_class") { value("SAVINGS:REGULAR") }
                    jsonPath("$.items[0].selector.currency_code") { value(null) }
                    jsonPath("$.items[0].row_version") { value(2) }
                    jsonPath("$.next_cursor") { value("SAVINGS-DEPOSIT") }
                    jsonPath("$.page_size") { value(5) }
                }

            val query = argumentCaptor<ListPostingRulesQuery>()
            verify(queries).listRules(query.capture())
            assertEquals(
                ListPostingRulesQuery(organisationId, actorId, "SAVINGS_DEPOSIT", "AAA-1", 5),
                query.firstValue,
            )
        }

        @Test
        fun `a malformed cursor, filter or size is a 400, never a 500`() {
            listOf(
                "size" to "x",
                "cursor" to "has space",
                "event_code" to "lower",
            ).forEach { (name, value) ->
                mockMvc
                    .get(ApiPaths.ACCOUNTING_POSTING_RULES) {
                        param(name, value)
                        with(authentication(token("posting_rule.view")))
                    }.andExpect { status { isBadRequest() } }
            }
            verify(queries, never()).listRules(any())
        }

        @Test
        fun `a rule is read by key and its versions are a page, both through the gated reads`() {
            val rule = rule("R1", "EVENT_A")
            val version = version(rule.id, 2, PostingRuleVersionStatus.ACTIVE)
            doReturn(rule).whenever(queries).getRule(organisationId, rule.id, actorId)
            doReturn(PostingRulePage(listOf(version), null, 25))
                .whenever(queries)
                .listVersions(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_POSTING_RULES}/${rule.id}") {
                    with(authentication(token("posting_rule.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.code") { value("R1") }
                }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_POSTING_RULES}/${rule.id}/versions") {
                    with(authentication(token("posting_rule.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].id") { value(version.id.toString()) }
                    jsonPath("$.items[0].rule_id") { value(rule.id.toString()) }
                    jsonPath("$.items[0].version_number") { value(2) }
                    jsonPath("$.items[0].status") { value("ACTIVE") }
                    jsonPath("$.items[0].effective_from") { value("01-01-2027") }
                    jsonPath("$.items[0].effective_to") { value(null) }
                    jsonPath("$.items[0].legs") { doesNotExist() }
                }

            val query = argumentCaptor<ListPostingRuleVersionsQuery>()
            verify(queries).listVersions(query.capture())
            assertEquals(rule.id, query.firstValue.ruleId)
            assertNull(query.firstValue.pageSize, "the service applies the platform default")
        }

        @Test
        fun `a malformed id is a 400 invalid_parameter on every id route`() {
            listOf(
                "${ApiPaths.ACCOUNTING_POSTING_RULES}/nope",
                "${ApiPaths.ACCOUNTING_POSTING_RULES}/nope/versions",
                "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/nope",
            ).forEach { path ->
                mockMvc
                    .get(path) { with(authentication(token("posting_rule.view"))) }
                    .andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("invalid_parameter") }
                    }
            }
            post(
                "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/nope/approve",
                "{}",
                "posting_rule.approve",
            ).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("invalid_parameter") }
            }
        }

        @Test
        fun `create rule answers 201 with a Location and builds the command from the context`() {
            val created = rule("R1", "EVENT_A", currency = "KES")
            doReturn(created).whenever(rules).createRule(any())
            doReturn(created).whenever(queries).getRule(organisationId, created.id, actorId)

            post(
                ApiPaths.ACCOUNTING_POSTING_RULES,
                """
                {"code":"R1","name":"Deposit","description":"  ",
                 "selector":{"event_code":"EVENT_A","currency_code":"KES"}}
                """.trimIndent(),
                "posting_rule.create",
            ).andExpect {
                status { isCreated() }
                header { string("Location", "${ApiPaths.ACCOUNTING_POSTING_RULES}/${created.id}") }
                jsonPath("$.selector.currency_code") { value("KES") }
            }

            val command = argumentCaptor<CreatePostingRuleCommand>()
            verify(rules).createRule(command.capture())
            with(command.firstValue) {
                assertEquals(organisationId, this.organisationId)
                assertEquals(actorId, this.actorId)
                assertEquals("R1", code)
                assertEquals(PostingRuleSelector("EVENT_A", null, "KES"), selector)
                assertNull(description, "a blank description is no description")
            }
        }

        @Test
        fun `malformed rule bodies are 400s and never reach the service`() {
            val selector = """"selector":{"event_code":"EVENT_A"}"""
            mapOf(
                """{"code":"bad code","name":"N",$selector}""" to "validation_failed",
                """{"code":"","name":"N",$selector}""" to "validation_failed",
                """{"code":"${"c".repeat(65)}","name":"N",$selector}""" to "validation_failed",
                """{"code":"R1","name":" ",$selector}""" to "validation_failed",
                """{"code":"R1","name":"${"n".repeat(201)}",$selector}""" to "validation_failed",
                """{"code":"R1","name":"N","description":"${"d".repeat(1001)}",$selector}"""
                    to "validation_failed",
                """{"code":"R1","name":"N"}""" to "validation_failed",
                """{"code":"R1","name":"N","selector":{}}""" to "validation_failed",
                """{"code":"R1","name":"N","selector":{"event_code":"event_a"}}""" to
                    "validation_failed",
                """{"code":"R1","name":"N","selector":{"event_code":"A","currency_code":"kes"}}"""
                    to "validation_failed",
                """{"code":"R1","name":"N","selector":{"event_code":"A","product_class":"x y"}}"""
                    to "validation_failed",
                """{"code":"R1","name":"N",$selector,"organisation_id":"${uuidV7()}"}""" to
                    "invalid_json",
                """{"code":"R1","name":"N",$selector,"id":"${uuidV7()}"}""" to "invalid_json",
                "not json" to "invalid_json",
            ).forEach { (body, code) ->
                post(ApiPaths.ACCOUNTING_POSTING_RULES, body, "posting_rule.create").andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(code) }
                }
            }
            verify(rules, never()).createRule(any())
        }

        @Test
        fun `create version numbers legs by position, defaults the percentage and reads back`() {
            val rule = rule("R1", "EVENT_A")
            val version = version(rule.id, 1, PostingRuleVersionStatus.DRAFT)
            val legs = listOf(leg(1, PostingSide.DEBIT), leg(2, PostingSide.CREDIT, "50.5"))
            doReturn(version).whenever(rules).createVersion(any())
            doReturn(PostingRuleVersionDetail(version, legs))
                .whenever(queries)
                .getVersionWithLegs(organisationId, version.id, actorId)
            val debit = uuidV7()
            val credit = uuidV7()

            post(
                "${ApiPaths.ACCOUNTING_POSTING_RULES}/${rule.id}/versions",
                """
                {"effective_from":"01-01-2027","description":"First","legs":[
                  {"side":"DEBIT","account_id":"$debit","amount_source":"PRINCIPAL"},
                  {"side":"CREDIT","account_id":"$credit","amount_source":"PRINCIPAL",
                   "amount_percentage":"50.5","is_residual":false,"narrative":"Fee"}]}
                """.trimIndent(),
                "posting_rule.update",
            ).andExpect {
                status { isCreated() }
                header {
                    string(
                        "Location",
                        "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${version.id}",
                    )
                }
                jsonPath("$.status") { value("DRAFT") }
                jsonPath("$.legs.length()") { value(2) }
                jsonPath("$.legs[1].amount_percentage") { value("50.5") }
                jsonPath("$.legs[1].account_resolution") { value("FIXED_ACCOUNT") }
            }

            val command = argumentCaptor<CreatePostingRuleVersionCommand>()
            verify(rules).createVersion(command.capture())
            with(command.firstValue) {
                assertEquals(rule.id, ruleId)
                assertEquals(LocalDate.of(2027, 1, 1), effectiveFrom)
                assertEquals(listOf(1, 2), this.legs.map { it.legNumber })
                assertEquals(BigDecimal(100), this.legs[0].amountPercentage)
                assertEquals(BigDecimal("50.5"), this.legs[1].amountPercentage)
                assertEquals(credit, this.legs[1].fixedAccountId)
                assertEquals("Fee", this.legs[1].narrative)
                assertEquals(AccountResolution.FIXED_ACCOUNT, this.legs[0].accountResolution)
            }
        }

        @Test
        fun `a rounding leg maps to the rounding shape and a bare one is a 400`() {
            val rule = rule("R1", "EVENT_A")
            val version = version(rule.id, 1, PostingRuleVersionStatus.DRAFT)
            val rounding = uuidV7()
            val account = uuidV7()
            val roundingLeg =
                PostingRuleLeg(
                    3,
                    null,
                    LegAccount.Fixed(rounding),
                    null,
                    BigDecimal(100),
                    isResidual = false,
                    narrative = null,
                    isRounding = true,
                )
            doReturn(version).whenever(rules).createVersion(any())
            doReturn(
                PostingRuleVersionDetail(
                    version,
                    listOf(leg(1, PostingSide.DEBIT), leg(2, PostingSide.CREDIT), roundingLeg),
                ),
            ).whenever(queries).getVersionWithLegs(organisationId, version.id, actorId)
            val path = "${ApiPaths.ACCOUNTING_POSTING_RULES}/${rule.id}/versions"
            val ordinary =
                """{"side":"DEBIT","account_id":"$account","amount_source":"GIVEN"},""" +
                    """{"side":"CREDIT","account_id":"$account","amount_source":"RECEIVED"},"""

            post(
                path,
                """{"effective_from":"01-01-2027","legs":[$ordinary""" +
                    """{"rounding":true,"account_id":"$rounding"}]}""",
                "posting_rule.update",
            ).andExpect {
                status { isCreated() }
                jsonPath("$.legs[2].is_rounding") { value(true) }
                jsonPath("$.legs[2].side") { value(null) }
                jsonPath("$.legs[2].amount_source") { value(null) }
            }
            val command = argumentCaptor<CreatePostingRuleVersionCommand>()
            verify(rules).createVersion(command.capture())
            with(command.firstValue.legs[2]) {
                assertTrue(isRounding)
                assertNull(side)
                assertNull(amountSource)
                assertEquals(rounding, fixedAccountId)
                assertEquals(BigDecimal(100), amountPercentage)
                assertEquals(false, isResidual)
            }
            assertTrue(
                command.firstValue.legs
                    .take(2)
                    .none { it.isRounding },
            )

            verify(rules).createVersion(any())
        }

        @Test
        fun `a rounding leg that also names a side, fact, share or residual flag is a 422`() {
            val rounding = uuidV7()
            val account = uuidV7()
            val path = "${ApiPaths.ACCOUNTING_POSTING_RULES}/${uuidV7()}/versions"
            val ordinary =
                """{"side":"DEBIT","account_id":"$account","amount_source":"GIVEN"},""" +
                    """{"side":"CREDIT","account_id":"$account","amount_source":"RECEIVED"},"""

            listOf(
                """"side":"DEBIT"""",
                """"amount_source":"GIVEN"""",
                """"amount_percentage":"50"""",
                """"is_residual":true""",
            ).forEach { extra ->
                post(
                    path,
                    """{"effective_from":"01-01-2027","legs":[$ordinary""" +
                        """{"rounding":true,"account_id":"$rounding",$extra}]}""",
                    "posting_rule.update",
                ).andExpect {
                    status { isUnprocessableContent() }
                    jsonPath("$.code") { value("accounting.posting_rule_legs_invalid") }
                }
            }
            post(
                path,
                """{"effective_from":"01-01-2027","legs":[{"rounding":true}]}""",
                "posting_rule.update",
            ).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("validation_failed") }
            }
            verify(rules, never()).createVersion(any())
        }

        @Test
        fun `malformed version bodies are 400s and never reach the service`() {
            val account = uuidV7()
            val goodLeg = """{"side":"DEBIT","account_id":"$account","amount_source":"PRINCIPAL"}"""
            val tooMany = List(51) { goodLeg }.joinToString(",")
            mapOf(
                """{"legs":[$goodLeg]}""" to "validation_failed",
                """{"effective_from":"01-01-2027"}""" to "validation_failed",
                """{"effective_from":"01-01-2027","legs":[]}""" to "validation_failed",
                """{"effective_from":"01-01-2027","legs":[$tooMany]}""" to "validation_failed",
                """{"effective_from":"31-02-2027","legs":[$goodLeg]}""" to "invalid_json",
                """{"effective_from":"2027-01-01","legs":[$goodLeg]}""" to "invalid_json",
                legBody(""""account_id":"$account","amount_source":"P"""") to "validation_failed",
                legBody(""""side":"DEBIT","amount_source":"P"""") to "validation_failed",
                legBody(""""side":"DEBIT","account_id":"$account"""") to "validation_failed",
                legBody(
                    """"side":"SIDEWAYS","account_id":"$account","amount_source":"P"""",
                ) to "invalid_json",
                legBody(
                    """"side":"DEBIT","account_id":"$account","amount_source":"lower"""",
                ) to "validation_failed",
                legBody(
                    """"side":"DEBIT","account_id":"$account","amount_source":"P",""" +
                        """"amount_percentage":"0"""",
                ) to "validation_failed",
                legBody(
                    """"side":"DEBIT","account_id":"$account","amount_source":"P",""" +
                        """"amount_percentage":"100.01"""",
                ) to "validation_failed",
                legBody(
                    """"side":"DEBIT","account_id":"$account","amount_source":"P",""" +
                        """"amount_percentage":"1.1234567"""",
                ) to "validation_failed",
                legBody(
                    """"side":"DEBIT","account_id":"$account","amount_source":"P",""" +
                        """"amount_percentage":"1e1"""",
                ) to "validation_failed",
                legBody(
                    """"side":"DEBIT","account_id":"$account","amount_source":"P",""" +
                        """"narrative":"${"n".repeat(201)}"""",
                ) to "validation_failed",
                legBody(
                    """"side":"DEBIT","account_id":"$account","amount_source":"P",""" +
                        """"account_resolution":"FIXED_ACCOUNT"""",
                ) to "invalid_json",
            ).forEach { (body, code) ->
                post(
                    "${ApiPaths.ACCOUNTING_POSTING_RULES}/${uuidV7()}/versions",
                    body,
                    "posting_rule.update",
                ).andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(code) }
                }
            }
            verify(rules, never()).createVersion(any())
        }

        @Test
        fun `a version is read with its legs inline and plain decimal strings`() {
            val version = version(uuidV7(), 3, PostingRuleVersionStatus.PENDING_APPROVAL)
            doReturn(PostingRuleVersionDetail(version, listOf(leg(1, PostingSide.DEBIT))))
                .whenever(queries)
                .getVersionWithLegs(organisationId, version.id, actorId)

            mockMvc
                .get("${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${version.id}") {
                    with(authentication(token("posting_rule.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.status") { value("PENDING_APPROVAL") }
                    jsonPath("$.row_version") { value(4) }
                    jsonPath("$.legs[0].leg_number") { value(1) }
                    jsonPath("$.legs[0].side") { value("DEBIT") }
                    jsonPath("$.legs[0].amount_source") { value("PRINCIPAL") }
                    jsonPath("$.legs[0].amount_percentage") { value("100") }
                    jsonPath("$.legs[0].is_residual") { value(false) }
                }
        }

        @Test
        fun `patch tells an absent field from an explicit null and maps the legs`() {
            val version = version(uuidV7(), 1, PostingRuleVersionStatus.DRAFT)
            doReturn(version).whenever(drafts).patch(any())
            doReturn(PostingRuleVersionDetail(version, emptyList<PostingRuleLeg>()))
                .whenever(queries)
                .getVersionWithLegs(organisationId, version.id, actorId)
            val account = uuidV7()

            patch(version.id, """{"row_version":4,"effective_from":"02-02-2027"}""")
                .andExpect { status { isOk() } }
            patch(version.id, """{"row_version":4,"description":null}""")
                .andExpect { status { isOk() } }
            patch(version.id, """{"row_version":4,"description":"  "}""")
                .andExpect { status { isOk() } }
            patch(
                version.id,
                """{"row_version":4,"legs":[{"side":"CREDIT","account_id":"$account",""" +
                    """"amount_source":"FEE","is_residual":true}]}""",
            ).andExpect { status { isOk() } }

            val commands = argumentCaptor<PatchPostingRuleVersionCommand>()
            verify(drafts, org.mockito.kotlin.times(4)).patch(commands.capture())
            val dated = commands.allValues[0]
            val cleared = commands.allValues[1]
            val blank = commands.allValues[2]
            val legged = commands.allValues[3]
            assertEquals(LocalDate.of(2027, 2, 2), dated.effectiveFrom)
            assertEquals(Patch.Unchanged, dated.description)
            assertNull(dated.legs)
            assertEquals(4L, dated.expectedRowVersion)
            assertEquals(organisationId, dated.organisationId)
            assertEquals(actorId, dated.actorId)
            assertEquals(Patch.Set(null), cleared.description)
            assertEquals(Patch.Set(null), blank.description)
            assertNull(legged.effectiveFrom)
            assertEquals(1, legged.legs?.size)
            assertTrue(legged.legs!![0].isResidual)
            assertEquals(BigDecimal(100), legged.legs[0].amountPercentage)
        }

        @Test
        fun `an empty or malformed patch is a 400`() {
            val id = uuidV7()
            mapOf(
                "{}" to "validation_failed",
                """{"row_version":1}""" to "validation_failed",
                """{"effective_from":"01-01-2027"}""" to "validation_failed",
                """{"row_version":-1,"effective_from":"01-01-2027"}""" to "validation_failed",
                """{"row_version":1,"legs":[]}""" to "validation_failed",
                """{"row_version":1,"description":"${"d".repeat(1001)}"}""" to
                    "validation_failed",
                """{"row_version":1,"status":"ACTIVE"}""" to "invalid_json",
                """{"row_version":1,"effective_from":"nope"}""" to "invalid_json",
            ).forEach { (body, code) ->
                patch(id, body).andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(code) }
                }
            }
            verify(drafts, never()).patch(any())
        }

        @Test
        fun `submit maps the preview facts and needs no body`() {
            val version = version(uuidV7(), 1, PostingRuleVersionStatus.PENDING_APPROVAL)
            doReturn(version).whenever(rules).submit(any())
            doReturn(PostingRuleVersionDetail(version, emptyList<PostingRuleLeg>()))
                .whenever(queries)
                .getVersionWithLegs(organisationId, version.id, actorId)

            post(
                "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${version.id}/submit",
                """{"preview_facts":[{"code":"PRINCIPAL","amount":"1000.50",""" +
                    """"currency_code":"KES","position_reference":"ACC-1"}]}""",
                "posting_rule.submit",
            ).andExpect { status { isOk() } }
            mockMvc
                .post("${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${version.id}/submit") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    with(authentication(token("posting_rule.submit")))
                }.andExpect { status { isOk() } }

            val commands = argumentCaptor<SubmitPostingRuleVersionCommand>()
            verify(rules, org.mockito.kotlin.times(2)).submit(commands.capture())
            assertEquals(
                listOf(
                    FinancialFact(
                        "PRINCIPAL",
                        MonetaryAmount(BigDecimal("1000.50"), "KES"),
                        "ACC-1",
                    ),
                ),
                commands.firstValue.previewFacts,
            )
            assertTrue(
                commands.secondValue.previewFacts.isEmpty(),
                "the service answers a submission with no facts",
            )
            assertEquals(actorId, commands.firstValue.actorId)
            assertEquals(organisationId, commands.firstValue.organisationId)
        }

        @Test
        fun `malformed facts are 400s on submit, preview and dry run`() {
            val id = uuidV7()
            val facts =
                listOf(
                    """{"code":"PRINCIPAL","amount":"1e3","currency_code":"KES"}""",
                    """{"code":"PRINCIPAL","amount":"abc","currency_code":"KES"}""",
                    """{"code":"PRINCIPAL","amount":"1.1234567","currency_code":"KES"}""",
                    """{"code":"PRINCIPAL","amount":"${"9".repeat(18)}","currency_code":"KES"}""",
                    """{"code":"PRINCIPAL","amount":"1","currency_code":"kes"}""",
                    """{"code":"PRINCIPAL","amount":"1"}""",
                    """{"code":"principal","amount":"1","currency_code":"KES"}""",
                    """{"amount":"1","currency_code":"KES"}""",
                    """{"code":"PRINCIPAL","amount":1000,"currency_code":"KES","extra":1}""",
                    """{"code":"PRINCIPAL","amount":"1","currency_code":"KES",""" +
                        """"position_reference":"${"p".repeat(201)}"}""",
                )
            facts.forEach { fact ->
                post(
                    "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/$id/submit",
                    """{"preview_facts":[$fact]}""",
                    "posting_rule.submit",
                ).andExpect { status { isBadRequest() } }
                post(
                    "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/$id/preview",
                    """{"facts":[$fact]}""",
                    "posting_rule.view",
                ).andExpect { status { isBadRequest() } }
                post(
                    "${ApiPaths.ACCOUNTING_POSTING_RULES}/dry-run",
                    """{"event_code":"E","posting_date":"01-01-2027","facts":[$fact]}""",
                    "posting_rule.view",
                ).andExpect { status { isBadRequest() } }
            }
            post(
                "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/$id/preview",
                """{"facts":[]}""",
                "posting_rule.view",
            ).andExpect { status { isBadRequest() } }
            verify(rules, never()).submit(any())
            verify(rules, never()).previewVersion(any())
            verify(rules, never()).dryRun(any())
        }

        @Test
        fun `each lifecycle act builds its command from the context and returns the version`() {
            val version = version(uuidV7(), 1, PostingRuleVersionStatus.ACTIVE)
            doReturn(version).whenever(rules).approve(any())
            doReturn(version).whenever(rules).reject(any())
            doReturn(version).whenever(rules).cancel(any())
            doReturn(version).whenever(rules).retire(any())
            doReturn(PostingRuleVersionDetail(version, emptyList<PostingRuleLeg>()))
                .whenever(queries)
                .getVersionWithLegs(organisationId, version.id, actorId)

            listOf(
                "approve" to "posting_rule.approve",
                "reject" to "posting_rule.approve",
                "cancel" to "posting_rule.update",
                "cancel" to "posting_rule.approve",
            ).forEach { (act, authority) ->
                post(
                    "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${version.id}/$act",
                    """{"reason":"because","row_version":4}""",
                    authority,
                ).andExpect {
                    status { isOk() }
                    jsonPath("$.id") { value(version.id.toString()) }
                }
            }
            post(
                "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${version.id}/retire",
                """{"reason":"Withdrawn","effective_to":"31-12-2027"}""",
                "posting_rule.approve",
            ).andExpect { status { isOk() } }

            val commands = argumentCaptor<PostingRuleVersionTransitionCommand>()
            verify(rules).approve(commands.capture())
            verify(rules).reject(commands.capture())
            verify(rules, org.mockito.kotlin.times(2)).cancel(commands.capture())
            verify(rules).retire(commands.capture())
            val plain =
                PostingRuleVersionTransitionCommand(
                    organisationId,
                    actorId,
                    version.id,
                    "because",
                    expectedRowVersion = 4,
                )
            assertEquals(plain, commands.allValues[0])
            assertEquals(plain, commands.allValues[1])
            assertEquals(plain, commands.allValues[2])
            assertEquals(plain, commands.allValues[3])
            assertEquals(
                plain.copy(
                    reason = "Withdrawn",
                    effectiveTo = LocalDate.of(2027, 12, 31),
                    expectedRowVersion = null,
                ),
                commands.allValues[4],
            )
        }

        @Test
        fun `a malformed declared rate is a 400 and the service is not asked`() {
            val malformed =
                listOf("0", "0.0", "-1", "1e3", "129,5", "12345678901", "1.12345678901", "x", "")
            malformed.forEach {
                post(
                    "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${uuidV7()}/preview",
                    """{"facts":[{"code":"P","amount":"1","currency_code":"USD",""" +
                        """"functional_per_unit_rate":"$it"}]}""",
                    "posting_rule.view",
                ).andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("validation_failed") }
                }
            }
            // A JSON number is read as its text, so an exponent is the same 400 and never a 500.
            post(
                "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${uuidV7()}/preview",
                """{"facts":[{"code":"P","amount":"1","currency_code":"USD",""" +
                    """"functional_per_unit_rate":1e3}]}""",
                "posting_rule.view",
            ).andExpect { status { isBadRequest() } }
            verify(rules, never()).previewVersion(any())
        }

        @Test
        fun `a malformed retirement date is a 400 and the service is not asked`() {
            listOf("2027-12-31", "31-02-2027", "x").forEach { date ->
                post(
                    "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${uuidV7()}/retire",
                    """{"reason":"r","effective_to":"$date"}""",
                    "posting_rule.approve",
                ).andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("invalid_json") }
                }
            }
            verify(rules, never()).retire(any())
        }

        /** One debit in KES written in scientific notation and one credit converted from USD. */
        private fun previewLegs() =
            listOf(
                PostingLeg(
                    uuidV7(),
                    PostingSide.DEBIT,
                    MonetaryAmount(BigDecimal("1.0E+3"), "KES"),
                    "Cash",
                    "ACC-1",
                ),
                PostingLeg(
                    uuidV7(),
                    PostingSide.CREDIT,
                    MonetaryAmount(BigDecimal("100.00"), "USD"),
                    functionalPerUnitRate = BigDecimal("129.5000000000"),
                    functionalAmount = BigDecimal("12950.00"),
                ),
            )

        @Test
        fun `preview defaults to REPORT_PROBLEM, reports its problem and prints plain decimals`() {
            val rule = rule("R1", "EVENT_A")
            val version = version(rule.id, 1, PostingRuleVersionStatus.DRAFT)
            doReturn(
                PostingRuleVersionPreview(
                    version = version,
                    rule = rule,
                    functionalCurrency = "KES",
                    selectorMatchesFactsCurrency = true,
                    legs = previewLegs(),
                    problem = PostingRuleDryRunProblem("accounting.account_not_postable", "No."),
                ),
            ).whenever(rules).previewVersion(any())

            post(
                "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${version.id}/preview",
                """{"facts":[{"code":"PRINCIPAL","amount":"1000.00","currency_code":"KES"}]}""",
                "posting_rule.view",
            ).andExpect {
                status { isOk() }
                jsonPath("$.version.status") { value("DRAFT") }
                jsonPath("$.rule.code") { value("R1") }
                jsonPath("$.functional_currency") { value("KES") }
                jsonPath("$.selector_matches_facts_currency") { value(true) }
                jsonPath("$.legs[0].amount") { value("1000") }
                jsonPath("$.legs[0].currency_code") { value("KES") }
                jsonPath("$.legs[0].subledger_reference") { value("ACC-1") }
                jsonPath("$.legs[0].functional_per_unit_rate") { value(null) }
                jsonPath("$.legs[0].functional_amount") { value(null) }
                jsonPath("$.legs[1].functional_per_unit_rate") { value("129.5000000000") }
                jsonPath("$.legs[1].functional_amount") { value("12950.00") }
                jsonPath("$.problem.code") { value("accounting.account_not_postable") }
            }
            post(
                "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${version.id}/preview",
                """{"mode":"STRICT","facts":[{"code":"P","amount":"1","currency_code":"KES"}]}""",
                "posting_rule.view",
            ).andExpect { status { isOk() } }

            val commands = argumentCaptor<PreviewPostingRuleVersionCommand>()
            verify(rules, org.mockito.kotlin.times(2)).previewVersion(commands.capture())
            assertEquals(PostingRuleDryRunMode.REPORT_PROBLEM, commands.firstValue.mode)
            assertEquals(PostingRuleDryRunMode.STRICT, commands.secondValue.mode)
            assertEquals(version.id, commands.firstValue.versionId)
            assertEquals(organisationId, commands.firstValue.organisationId)
        }

        @Test
        fun `dry run defaults to STRICT, builds the intent and takes the context as the caller`() {
            val versionId = uuidV7()
            doReturn(
                PostingRuleDryRunResult(
                    versionId,
                    listOf(
                        PostingLeg(
                            uuidV7(),
                            PostingSide.CREDIT,
                            MonetaryAmount(BigDecimal("250.50"), "KES"),
                        ),
                    ),
                ),
            ).whenever(rules).dryRun(any())

            post(
                "${ApiPaths.ACCOUNTING_POSTING_RULES}/dry-run",
                """
                {"event_code":"SAVINGS_DEPOSIT","product_class":"SAVINGS:REGULAR",
                 "posting_date":"15-01-2027",
                 "facts":[{"code":"PRINCIPAL","amount":"250.50","currency_code":"KES"}]}
                """.trimIndent(),
                "posting_rule.view",
            ).andExpect {
                status { isOk() }
                jsonPath("$.posting_rule_version_id") { value(versionId.toString()) }
                jsonPath("$.legs[0].side") { value("CREDIT") }
                jsonPath("$.legs[0].amount") { value("250.50") }
                jsonPath("$.problem") { value(null) }
            }

            val command = argumentCaptor<PostingRuleDryRunCommand>()
            verify(rules).dryRun(command.capture())
            with(command.firstValue) {
                assertEquals(AccountingContext(organisationId, null, actorId), context)
                assertEquals("SAVINGS_DEPOSIT", intent.eventCode)
                assertEquals("SAVINGS:REGULAR", intent.productClass)
                assertEquals(LocalDate.of(2027, 1, 15), postingDate)
                assertEquals(PostingRuleDryRunMode.STRICT, mode)
            }
        }

        @Test
        fun `a malformed dry-run body is a 400`() {
            val fact = """{"code":"P","amount":"1","currency_code":"KES"}"""
            mapOf(
                """{"posting_date":"01-01-2027","facts":[$fact]}""" to "validation_failed",
                """{"event_code":"E","facts":[$fact]}""" to "validation_failed",
                """{"event_code":"E","posting_date":"01-01-2027"}""" to "validation_failed",
                """{"event_code":"E","posting_date":"01-01-2027","facts":[]}""" to
                    "validation_failed",
                """{"event_code":"e","posting_date":"01-01-2027","facts":[$fact]}""" to
                    "validation_failed",
                """{"event_code":"E","posting_date":"2027-01-01","facts":[$fact]}""" to
                    "invalid_json",
                """{"event_code":"E","posting_date":"01-01-2027","facts":[$fact],"mode":"X"}"""
                    to "invalid_json",
                """{"event_code":"E","posting_date":"01-01-2027","facts":[$fact],"actor_id":"a"}"""
                    to "invalid_json",
            ).forEach { (body, code) ->
                post(ApiPaths.ACCOUNTING_POSTING_RULES + "/dry-run", body, "posting_rule.view")
                    .andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value(code) }
                    }
            }
            verify(rules, never()).dryRun(any())
        }

        @Test
        fun `the PLATFORM organisation is refused with tenant_context_required on every route`() {
            doReturn(AccountingContext(PlatformOrganisation.ID, null, actorId))
                .whenever(contexts)
                .require()
            val fact = """{"code":"P","amount":"1","currency_code":"KES"}"""

            listOf(
                Triple(
                    ApiPaths.ACCOUNTING_POSTING_RULES,
                    """{"code":"R","name":"N",""" +
                        """"selector":{"event_code":"E"}}""",
                    "posting_rule.create",
                ),
                Triple(
                    "${ApiPaths.ACCOUNTING_POSTING_RULES}/dry-run",
                    """{"event_code":"E","posting_date":"01-01-2027","facts":[$fact]}""",
                    "posting_rule.view",
                ),
                Triple(
                    "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${uuidV7()}/approve",
                    "{}",
                    "posting_rule.approve",
                ),
            ).forEach { (path, body, authority) ->
                post(path, body, authority).andExpect {
                    status { isForbidden() }
                    jsonPath("$.code") { value("tenant_context_required") }
                }
            }
            listOf(
                ApiPaths.ACCOUNTING_POSTING_RULES,
                "${ApiPaths.ACCOUNTING_POSTING_RULES}/${uuidV7()}",
                "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${uuidV7()}",
            ).forEach { path ->
                mockMvc
                    .get(path) { with(authentication(token("posting_rule.view"))) }
                    .andExpect {
                        status { isForbidden() }
                        jsonPath("$.code") { value("tenant_context_required") }
                    }
            }
            verify(rules, never()).createRule(any())
            verify(rules, never()).approve(any())
            verify(rules, never()).dryRun(any())
            verify(queries, never()).listRules(any())
        }

        @Test
        fun `a missing permission is a named 403 and a state conflict is a 409`() {
            doThrow(MissingPermissionException("posting_rule.create"))
                .whenever(rules)
                .createRule(any())
            post(
                ApiPaths.ACCOUNTING_POSTING_RULES,
                """{"code":"R","name":"N","selector":{"event_code":"E"}}""",
                "posting_rule.create",
            ).andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: posting_rule.create.") }
            }

            doThrow(ConflictException("accounting.posting_rule_transition_not_allowed", "No."))
                .whenever(rules)
                .approve(any())
            post(
                "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${uuidV7()}/approve",
                "{}",
                "posting_rule.approve",
            ).andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("accounting.posting_rule_transition_not_allowed") }
            }
        }

        @Test
        fun `a token without the route authority is refused on the rule routes`() {
            val fact = """{"code":"P","amount":"1","currency_code":"KES"}"""
            val version =
                """{"effective_from":"01-01-2027","legs":[{"side":"DEBIT",""" +
                    """"account_id":"${uuidV7()}","amount_source":"P"}]}"""
            val rulesPath = ApiPaths.ACCOUNTING_POSTING_RULES

            mapOf(
                rulesPath to
                    ("""{"code":"R","name":"N","selector":{"event_code":"E"}}""" to "view"),
                "$rulesPath/${uuidV7()}/versions" to (version to "view"),
                "$rulesPath/dry-run" to
                    (
                        """{"event_code":"E","posting_date":"01-01-2027","facts":[$fact]}"""
                            to "create"
                    ),
            ).forEach { (path, bodyAndAuthority) ->
                post(path, bodyAndAuthority.first, "posting_rule.${bodyAndAuthority.second}")
                    .andExpect { status { isForbidden() } }
            }
            mockMvc
                .get(rulesPath) { with(authentication(token("posting_rule.update"))) }
                .andExpect { status { isForbidden() } }
            verify(rules, never()).createRule(any())
            verify(rules, never()).createVersion(any())
            verify(rules, never()).dryRun(any())
            verify(queries, never()).listRules(any())
        }

        @Test
        fun `a token without the route authority is refused on the version routes`() {
            val id = uuidV7()
            val versions = ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS
            val preview = """{"facts":[{"code":"P","amount":"1","currency_code":"KES"}]}"""

            listOf(
                "submit" to "view",
                "approve" to "submit",
                "reject" to "update",
                "retire" to "update",
                "cancel" to "view",
                "preview" to "update",
            ).forEach { (act, authority) ->
                post(
                    "$versions/$id/$act",
                    if (act ==
                        "preview"
                    ) {
                        preview
                    } else {
                        "{}"
                    },
                    "posting_rule.$authority",
                ).andExpect { status { isForbidden() } }
            }
            patch(id, """{"row_version":1,"effective_from":"01-01-2027"}""", "posting_rule.submit")
                .andExpect { status { isForbidden() } }
            verify(rules, never()).submit(any())
            verify(rules, never()).approve(any())
            verify(rules, never()).reject(any())
            verify(rules, never()).retire(any())
            verify(rules, never()).cancel(any())
            verify(rules, never()).previewVersion(any())
            verify(drafts, never()).patch(any())
        }

        private fun legBody(leg: String) = """{"effective_from":"01-01-2027","legs":[{$leg}]}"""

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
            authority: String = "posting_rule.update",
        ): ResultActionsDsl =
            mockMvc.patch("${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/$id") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = body
                with(authentication(token(authority)))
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

        private fun rule(
            code: String,
            event: String,
            productClass: String? = null,
            currency: String? = null,
        ) = PostingRule(
            id = uuidV7(),
            organisationId = organisationId,
            code = code,
            name = "Rule $code",
            description = null,
            selector = PostingRuleSelector(event, productClass, currency),
            rowVersion = 2,
        )

        private fun version(
            ruleId: UUID,
            number: Int,
            status: PostingRuleVersionStatus,
        ) = PostingRuleVersion(
            id = uuidV7(),
            organisationId = organisationId,
            ruleId = ruleId,
            versionNumber = number,
            status = status,
            effectiveFrom = LocalDate.of(2027, 1, 1),
            effectiveTo = null,
            description = null,
            rowVersion = 4,
        )

        private fun leg(
            number: Int,
            side: PostingSide,
            percentage: String = "100",
        ) = PostingRuleLeg(
            legNumber = number,
            side = side,
            account = LegAccount.Fixed(uuidV7()),
            amountSource = "PRINCIPAL",
            amountPercentage = BigDecimal(percentage),
            isResidual = false,
            narrative = null,
        )
    }
