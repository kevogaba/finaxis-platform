package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.PostingRulePolicy
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiDateFormats
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.POSTING_RULE
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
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
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The posting-rule REST surface over HTTP (#52, ADR 0051): the real security chain, the
 * idempotency filter and SERIALIZABLE boundary, the services and PostgreSQL.
 *
 * The preview and the dry run declare `REPEATABLE READ` and `readOnly` on a service that now joins
 * the idempotency boundary's SERIALIZABLE read-write transaction; every test that calls them over
 * HTTP and gets a 200 is the proof that the join is safe (the snapshot guard accepts the stronger
 * level, and the declared read-only flag is ignored on a joined transaction).
 *
 * The token carries the coarse authority each route's `@PreAuthorize` reads; what a caller may
 * actually do is the database's grants, which the services check.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("TooManyFunctions", "LargeClass")
class PostingRuleApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    rules: PostingRuleService,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = PostingRuleFixture(dsl, rules, tenants, schema)
    private val json = JsonMapper.builder().build()

    @Test
    fun `a version is drafted, amended, previewed, submitted and approved by a second person`() {
        val tenant = fx.provisionTenant("api-flow", fx.newUser("api-flow"))

        val ruleId = createRule(tenant, "DEPOSIT-2", "DEPOSIT_TWO").id()
        val created =
            createVersion(tenant, ruleId, tenant.businessDate)
                .andExpect { status { isCreated() } }
                .body()
        val versionId = created.id()
        assertEquals("DRAFT", created.text("status"))
        assertEquals(1, created.node("version_number").asInt())
        assertEquals("100", created.node("legs").get(0).text("amount_percentage"))

        val amended =
            patch(
                tenant,
                tenant.maker,
                versionId,
                """{"row_version":0,"description":"Reviewed","legs":[""" +
                    leg("DEBIT", tenant.cashAccountId) + "," +
                    leg("CREDIT", tenant.feeAccountId, "60") + "," +
                    leg("CREDIT", tenant.liabilityAccountId, residual = true) + "]}",
            ).andExpect { status { isOk() } }.body()
        assertEquals(1, amended.node("row_version").asInt())
        assertEquals("Reviewed", amended.text("description"))
        assertEquals(3, amended.node("legs").size())
        assertEquals("60", amended.node("legs").get(1).text("amount_percentage"))

        action(tenant, tenant.maker, versionId, "preview", FACTS_BODY).andExpect {
            status { isOk() }
            jsonPath("$.version.status") { value("DRAFT") }
            jsonPath("$.rule.code") { value("DEPOSIT-2") }
            jsonPath("$.functional_currency") { value("KES") }
            jsonPath("$.legs.length()") { value(3) }
            jsonPath("$.legs[0].amount") { value("1000.00") }
            jsonPath("$.legs[1].amount") { value("600.00") }
            jsonPath("$.legs[2].amount") { value("400.00") }
            jsonPath("$.problem") { value(null) }
        }

        action(tenant, tenant.maker, versionId, "submit", """{"preview_facts":[$FACT]}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("PENDING_APPROVAL") }
            }
        action(tenant, tenant.maker, versionId, "approve", """{"reason":"Fine"}""").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_SELF_APPROVAL) }
        }
        assertEquals("PENDING_APPROVAL", statusOf(versionId))

        action(tenant, tenant.checker, versionId, "approve", """{"reason":"Fine"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("ACTIVE") }
            }

        assertEquals(
            listOf("SUBMIT", "APPROVE"),
            fx.transitionNames(tenant, UUID.fromString(versionId)),
        )
        assertEquals(0, fx.journalCount(tenant), "a preview posts nothing")
    }

    @Test
    fun `a draft is amended by its author only and only from its current row version`() {
        val tenant = fx.provisionTenant("api-amend", fx.newUser("api-amend"))
        val versionId = createVersion(tenant, tenant.ruleId, tenant.businessDate).body().id()
        patch(tenant, tenant.maker, versionId, """{"row_version":0,"description":"One"}""")
            .andExpect { status { isOk() } }

        patch(tenant, tenant.maker, versionId, """{"row_version":0,"description":"Stale"}""")
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_VERSION_STALE) }
            }
        patch(tenant, tenant.checker, versionId, """{"row_version":1,"description":"Mine"}""")
            .andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_NOT_THE_MAKER) }
            }

        val stale = """{"reason":"Read earlier","row_version":0}"""
        action(tenant, tenant.maker, versionId, "cancel", stale)
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_VERSION_STALE) }
            }

        assertEquals("One", snapshot(versionId)?.get(2))
        assertEquals(1L, snapshot(versionId)?.get(1))
    }

    @Test
    fun `an active version is retired on a date by a person who did not approve it`() {
        val tenant = fx.provisionTenant("api-retire", fx.newUser("api-retire"))
        val approver = fx.approver(tenant, "api-retire-third")
        val version = fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))
        val retirement = """{"reason":"Withdrawn","effective_to":"${date(tenant)}"}"""

        action(tenant, tenant.checker, version.id.toString(), "retire", retirement).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_SELF_APPROVAL) }
        }
        action(tenant, approver, version.id.toString(), "retire", """{"reason":"x"}""")
            .andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_EFFECTIVE_TO_REQUIRED) }
            }
        action(tenant, approver, version.id.toString(), "retire", retirement).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("RETIRED") }
            jsonPath("$.effective_to") { value(date(tenant)) }
        }

        assertEquals(
            listOf("SUBMIT", "APPROVE", "RETIRE"),
            fx.transitionNames(tenant, version.id),
        )
    }

    @Test
    fun `a rejected version returns to draft, a draft can be cancelled and frees the rule`() {
        val tenant = fx.provisionTenant("api-reject", fx.newUser("api-reject"))
        val first = createVersion(tenant, tenant.ruleId, tenant.businessDate).body().id()
        action(tenant, tenant.maker, first, "submit", """{"preview_facts":[$FACT]}""")
            .andExpect { status { isOk() } }

        action(tenant, tenant.checker, first, "reject", "{}").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_REASON_REQUIRED) }
        }
        action(tenant, tenant.checker, first, "reject", """{"reason":"Wrong accounts"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("DRAFT") }
                jsonPath("$.status_reason") { value("Wrong accounts") }
            }

        createVersion(tenant, tenant.ruleId, tenant.businessDate).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_VERSION_IN_PROGRESS) }
        }
        action(tenant, tenant.maker, first, "cancel", "{}").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_REASON_REQUIRED) }
        }
        action(tenant, tenant.maker, first, "cancel", """{"reason":"Superseded by a new draft"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("CANCELLED") }
            }

        val second = createVersion(tenant, tenant.ruleId, tenant.businessDate).body()
        assertEquals(2, second.node("version_number").asInt())
        val path = "${ApiPaths.ACCOUNTING_POSTING_RULES}/${tenant.ruleId}/versions"
        val versions = get(tenant, path)
        assertEquals(
            listOf("DRAFT", "CANCELLED"),
            versions.node("items").values().map { it.text("status") },
            "newest first",
        )
        assertEquals(null, versions.optText("next_cursor"), "a short page is the last")
        val newest = get(tenant, "$path?size=1")
        assertEquals("2", newest.text("next_cursor"))
        val oldest = get(tenant, "$path?size=1&cursor=2")
        assertEquals(
            1,
            oldest
                .node("items")
                .get(0)
                .get("version_number")
                .asInt(),
        )
        assertEquals("1", oldest.text("next_cursor"))
        assertEquals(0, get(tenant, "$path?size=1&cursor=1").node("items").size())
    }

    @Test
    fun `a submission without sample facts is refused with its named code`() {
        val tenant = fx.provisionTenant("api-nofacts", fx.newUser("api-nofacts"))
        val versionId = createVersion(tenant, tenant.ruleId, tenant.businessDate).body().id()

        action(tenant, tenant.maker, versionId, "submit", "{}").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_PREVIEW_REQUIRED) }
        }
        mockMvc
            .post("${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/$versionId/submit") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                with(authentication(token(tenant, tenant.maker)))
            }.andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_PREVIEW_REQUIRED) }
            }

        assertEquals("DRAFT", statusOf(versionId))
    }

    @Test
    fun `the dry run answers both modes and a replay returns the stored answer`() {
        val tenant = fx.provisionTenant("api-dryrun", fx.newUser("api-dryrun"))
        fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))

        val ok =
            dryRun(tenant, "100.00", "KES")
                .andExpect {
                    status { isOk() }
                    jsonPath("$.legs.length()") { value(2) }
                    jsonPath("$.legs[0].side") { value("DEBIT") }
                    jsonPath("$.legs[0].amount") { value("100.00") }
                    jsonPath("$.legs[1].side") { value("CREDIT") }
                    jsonPath("$.problem") { value(null) }
                }.body()
        assertTrue(ok.text("posting_rule_version_id").isNotBlank())

        dryRun(tenant, "100.00", "USD", mode = "STRICT").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY) }
        }
        dryRun(tenant, "100.00", "USD").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY) }
        }
        dryRun(tenant, "100.00", "USD", mode = "REPORT_PROBLEM").andExpect {
            status { isOk() }
            jsonPath("$.problem.code") {
                value(PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY)
            }
            jsonPath("$.legs.length()") { value(2) }
            jsonPath("$.legs[0].currency_code") { value("USD") }
        }
        dryRun(tenant, "100.00", "KES", event = "NO_SUCH_EVENT").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_NOT_FOUND) }
        }
        dryRun(tenant, "100.00", "KES", event = "NO_SUCH_EVENT", mode = "REPORT_PROBLEM")
            .andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_NOT_FOUND) }
            }

        val key = uuidV7().toString()
        val first = dryRun(tenant, "250.50", "KES", key = key).andReturn().response
        fx.deactivateAccount(tenant, tenant.cashAccountId)
        val replay = dryRun(tenant, "250.50", "KES", key = key).andReturn().response
        val fresh = dryRun(tenant, "250.50", "KES").andReturn().response

        assertEquals(200, first.status)
        assertEquals(200, replay.status)
        assertEquals(first.contentAsString, replay.contentAsString)
        assertEquals("true", replay.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(
            422,
            fresh.status,
            "the replay was the stored answer: a fresh key now sees the deactivated account",
        )
        assertEquals(0, fx.journalCount(tenant))
    }

    @Test
    fun `a foreign fact with a declared rate previews and dry-runs legs carrying the conversion`() {
        val tenant = fx.provisionTenant("api-fx-rate", fx.newUser("api-fx-rate"))
        val versionId = activateUsdRule(tenant)
        val facts = """"facts":[${usdFact("100.00", RATE)}]"""

        action(tenant, tenant.maker, versionId, "preview", "{$facts}").andExpect {
            status { isOk() }
            jsonPath("$.functional_currency") { value("KES") }
            jsonPath("$.selector_matches_facts_currency") { value(true) }
            jsonPath("$.problem") { value(null) }
            jsonPath("$.legs.length()") { value(2) }
            jsonPath("$.legs[0].currency_code") { value("USD") }
            jsonPath("$.legs[0].amount") { value("100.00") }
            jsonPath("$.legs[0].functional_per_unit_rate") { value("129.5") }
            jsonPath("$.legs[0].functional_amount") { value("12950.00") }
            jsonPath("$.legs[1].functional_per_unit_rate") { value("129.5") }
            jsonPath("$.legs[1].functional_amount") { value("12950.00") }
        }
        action(tenant, tenant.maker, versionId, "preview", """{"facts":[${usdFact("100.00")}]}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.selector_matches_facts_currency") { value(true) }
            }
        // The same USD facts do not select a KES-pinned rule: the flag is the facts' currency.
        val kesRule = createRule(tenant, "KES-PINNED", "SAVINGS_DEPOSIT", currency = "KES")
        val kesVersion = createVersion(tenant, kesRule.id(), tenant.businessDate).body().id()
        action(tenant, tenant.maker, kesVersion, "preview", "{$facts}").andExpect {
            status { isOk() }
            jsonPath("$.selector_matches_facts_currency") { value(false) }
        }

        dryRun(tenant, "100.00", "USD", rate = RATE).andExpect {
            status { isOk() }
            jsonPath("$.problem") { value(null) }
            jsonPath("$.legs[1].side") { value("CREDIT") }
            jsonPath("$.legs[1].functional_per_unit_rate") { value("129.5") }
            jsonPath("$.legs[1].functional_amount") { value("12950.00") }
        }
        assertEquals(0, fx.journalCount(tenant), "a preview and a dry run post nothing")
    }

    @Test
    fun `an exchange rule with a rounding leg is drafted, submitted, approved and dry-run`() {
        val tenant = fx.provisionTenant("api-exchange", fx.newUser("api-exchange"))
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val eur = schema.insertAccount(tenant.organisationId, "1030", "ASSET", "EUR")
        val roundingAccount = insertFxRoundingAccount(tenant)
        val rule = createRule(tenant, "FX-EXCHANGE", "FX_EXCHANGE")

        fun exchangeLegs(roundingOn: UUID) =
            "[" + leg("DEBIT", usd, source = "GIVEN") + "," +
                leg("CREDIT", eur, source = "RECEIVED") + "," +
                """{"rounding":true,"account_id":"$roundingOn"}]"""
        val exchangeFacts =
            fact("100.01", "USD", "GIVEN", "129.53") + "," +
                fact("100.00", "EUR", "RECEIVED", "129.542948")

        val created =
            createVersion(
                tenant,
                rule.id(),
                tenant.businessDate,
                legs = exchangeLegs(roundingAccount),
            ).andExpect { status { isCreated() } }.body()
        val versionId = created.id()
        val roundingLeg = created.node("legs").get(2)
        assertEquals(true, roundingLeg.get("is_rounding").asBoolean())
        assertNull(roundingLeg.get("side").takeUnless { it.isNull })
        assertNull(roundingLeg.get("amount_source").takeUnless { it.isNull })

        action(tenant, tenant.maker, versionId, "submit", """{"preview_facts":[$exchangeFacts]}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("PENDING_APPROVAL") }
            }
        action(tenant, tenant.checker, versionId, "approve", """{"reason":"Fine"}""")
            .andExpect { status { isOk() } }

        postRaw(
            tenant,
            tenant.maker,
            "${ApiPaths.ACCOUNTING_POSTING_RULES}/dry-run",
            """{"event_code":"FX_EXCHANGE","posting_date":"${date(tenant)}",""" +
                """"facts":[$exchangeFacts]}""",
        ).andExpect {
            status { isOk() }
            jsonPath("$.problem") { value(null) }
            jsonPath("$.legs.length()") { value(3) }
            jsonPath("$.legs[2].account_id") { value(roundingAccount.toString()) }
            jsonPath("$.legs[2].side") { value("CREDIT") }
            jsonPath("$.legs[2].amount") { value("0.01") }
            jsonPath("$.legs[2].currency_code") { value("KES") }
        }
        assertEquals(0, fx.journalCount(tenant), "a dry run posts nothing")
    }

    @Test
    fun `an exchange rule's rounding leg is refused with a named 422 where it is unfit`() {
        val tenant = fx.provisionTenant("api-exch-422", fx.newUser("api-exch-422"))
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val eur = schema.insertAccount(tenant.organisationId, "1030", "ASSET", "EUR")
        val roundingAccount = insertFxRoundingAccount(tenant)
        val rule = createRule(tenant, "FX-EXCHANGE", "FX_EXCHANGE")

        fun exchangeLegs(roundingOn: UUID) =
            "[" + leg("DEBIT", usd, source = "GIVEN") + "," +
                leg("CREDIT", eur, source = "RECEIVED") + "," +
                """{"rounding":true,"account_id":"$roundingOn"}]"""
        val exchangeFacts =
            fact("100.01", "USD", "GIVEN", "129.53") + "," +
                fact("100.00", "EUR", "RECEIVED", "129.542948")
        assertTrue(roundingAccount != tenant.feeAccountId)

        // A rounding leg that also names a side or a fact is a 422 and nothing is stored.
        createVersion(
            tenant,
            rule.id(),
            tenant.businessDate,
            legs = """[{"rounding":true,"account_id":"$roundingAccount","side":"DEBIT"}]""",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_LEGS_INVALID) }
        }
        assertEquals(
            0,
            dsl.fetchCount(
                POSTING_RULE_VERSION,
                POSTING_RULE_VERSION.ORGANISATION_ID.eq(tenant.organisationId),
            ),
        )

        // Any account but the FX-rounding one is refused where the chart is read: at submission.
        val misdirected =
            createVersion(
                tenant,
                rule.id(),
                tenant.businessDate,
                legs = exchangeLegs(tenant.feeAccountId),
            ).andExpect { status { isCreated() } }.body().id()
        action(
            tenant,
            tenant.maker,
            misdirected,
            "submit",
            """{"preview_facts":[$exchangeFacts]}""",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_LEGS_INVALID) }
        }
        action(tenant, tenant.maker, misdirected, "cancel", """{"reason":"Wrong account"}""")
            .andExpect { status { isOk() } }
    }

    @Test
    fun `an ordinary leg without a side or a fact is a 400`() {
        val tenant = fx.provisionTenant("api-leg-shape", fx.newUser("api-leg-shape"))

        createVersion(
            tenant,
            tenant.ruleId,
            tenant.businessDate,
            legs = """[{"account_id":"${tenant.cashAccountId}","amount_source":"PRINCIPAL"}]""",
        ).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("validation_failed") }
        }
    }

    @Test
    fun `a foreign fact without a rate is the engine's named refusal in both modes`() {
        val tenant = fx.provisionTenant("api-fx-norate", fx.newUser("api-fx-norate"))
        activateUsdRule(tenant)

        dryRun(tenant, "100.00", "USD", mode = "STRICT").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.EXCHANGE_RATE_REQUIRED) }
        }
        dryRun(tenant, "100.00", "USD", mode = "REPORT_PROBLEM").andExpect {
            status { isOk() }
            jsonPath("$.problem.code") { value(PostingErrorCodes.EXCHANGE_RATE_REQUIRED) }
            jsonPath("$.legs.length()") { value(2) }
        }
        // A rate that converts a leg to nothing is a named refusal as well, never a 500.
        dryRun(tenant, "0.01", "USD", rate = "0.01", mode = "STRICT").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.FUNCTIONAL_AMOUNT_ROUNDS_TO_ZERO) }
        }
        assertEquals(0, fx.journalCount(tenant))
    }

    @Test
    fun `a malformed declared rate is a 400 on every route that takes a fact`() {
        val tenant = fx.provisionTenant("api-fx-bad", fx.newUser("api-fx-bad"))
        val versionId = createVersion(tenant, tenant.ruleId, tenant.businessDate).body().id()
        listOf("0", "0.0", "-1", "1e3", "129,5", "12345678901", "1.12345678901", "").forEach {
            val fact = usdFact("100.00", it)
            action(tenant, tenant.maker, versionId, "preview", """{"facts":[$fact]}""")
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("validation_failed") }
                }
            action(tenant, tenant.maker, versionId, "submit", """{"preview_facts":[$fact]}""")
                .andExpect { status { isBadRequest() } }
            dryRun(tenant, "100.00", "USD", rate = it).andExpect { status { isBadRequest() } }
        }
        assertEquals("DRAFT", statusOf(versionId))
    }

    @Test
    fun `a dry run with the same key and another body is the platform's idempotency conflict`() {
        val tenant = fx.provisionTenant("api-dryreuse", fx.newUser("api-dryreuse"))
        fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))
        val key = uuidV7().toString()
        dryRun(tenant, "100.00", "KES", key = key).andExpect { status { isOk() } }

        dryRun(tenant, "200.00", "KES", key = key).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("idempotency_key_reused") }
        }
    }

    @Test
    fun `the preview of a draft with a bad fact set answers as designed`() {
        val tenant = fx.provisionTenant("api-preview", fx.newUser("api-preview"))
        val versionId = createVersion(tenant, tenant.ruleId, tenant.businessDate).body().id()
        fx.deactivateAccount(tenant, tenant.feeAccountId)
        patch(
            tenant,
            tenant.maker,
            versionId,
            """{"row_version":0,"legs":[""" + leg("DEBIT", tenant.cashAccountId) + "," +
                leg("CREDIT", tenant.liabilityAccountId) + "]}",
        ).andExpect { status { isOk() } }

        action(
            tenant,
            tenant.maker,
            versionId,
            "preview",
            """{"facts":[${fact("1000.00", "USD")}]}""",
        ).andExpect {
            status { isOk() }
            jsonPath("$.problem.code") {
                value(PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY)
            }
        }
        action(
            tenant,
            tenant.maker,
            versionId,
            "preview",
            """{"mode":"STRICT","facts":[${fact("1000.00", "USD")}]}""",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY) }
        }
        action(
            tenant,
            tenant.maker,
            versionId,
            "preview",
            """{"facts":[${fact("1000.00", "KES", code = "OTHER")}]}""",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingRulePolicy.FACT_UNUSED) }
        }
        action(
            tenant,
            tenant.maker,
            versionId,
            "preview",
            """{"facts":[${fact("1000.00", "KES")},${fact("5.00", "KES", code = "UNUSED")}]}""",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingRulePolicy.FACT_UNUSED) }
        }
    }

    @Test
    fun `a rule is created and read back, a duplicate is a 409 and the list filters and pages`() {
        val tenant = fx.provisionTenant("api-rules", fx.newUser("api-rules"))
        val created =
            createRule(tenant, "FEE-1", "FEE_EVENT", product = "LOANS:STD", currency = "KES")
        assertEquals("FEE-1", created.text("code"))
        assertEquals("LOANS:STD", created.node("selector").text("product_class"))
        assertEquals(0, created.node("row_version").asInt())
        createRule(tenant, "FEE-2", "FEE_EVENT", product = "LOANS:PLUS")
        createRule(tenant, "OTHER-1", "OTHER_EVENT")

        postRaw(
            tenant,
            tenant.maker,
            ApiPaths.ACCOUNTING_POSTING_RULES,
            ruleBody("FEE-1", "NEW_EVENT"),
        ).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_DUPLICATE) }
        }
        postRaw(
            tenant,
            tenant.maker,
            ApiPaths.ACCOUNTING_POSTING_RULES,
            ruleBody("FEE-3", "FEE_EVENT", product = "LOANS:STD", currency = "KES"),
        ).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_DUPLICATE) }
        }

        val byEvent = get(tenant, "${ApiPaths.ACCOUNTING_POSTING_RULES}?event_code=FEE_EVENT")
        assertEquals(
            listOf("FEE-1", "FEE-2"),
            byEvent.node("items").values().map { it.text("code") },
        )
        assertEquals(null, byEvent.optText("next_cursor"))

        val first = get(tenant, "${ApiPaths.ACCOUNTING_POSTING_RULES}?size=2")
        assertEquals(listOf("FEE-1", "FEE-2"), first.node("items").values().map { it.text("code") })
        assertEquals("FEE-2", first.text("next_cursor"))
        assertEquals(2, first.node("page_size").asInt())
        val second = get(tenant, "${ApiPaths.ACCOUNTING_POSTING_RULES}?size=2&cursor=FEE-2")
        assertEquals(
            listOf("OTHER-1", "SAVINGS-DEPOSIT"),
            second.node("items").values().map { it.text("code") },
        )
        val third =
            get(tenant, "${ApiPaths.ACCOUNTING_POSTING_RULES}?size=2&cursor=SAVINGS-DEPOSIT")
        assertEquals(0, third.node("items").size())
        assertEquals(null, third.optText("next_cursor"))
        assertEquals(4, rowCount(tenant.organisationId))
    }

    @Test
    fun `another tenant's rule and version are a 404 on every route and stay unchanged`() {
        val mine = fx.provisionTenant("api-mine", fx.newUser("api-mine"))
        val theirs = fx.provisionTenant("api-theirs", fx.newUser("api-theirs"))
        val foreignVersion = createVersion(theirs, theirs.ruleId, theirs.businessDate).body().id()
        val before = snapshot(foreignVersion)

        listOf("", "/versions").forEach { suffix ->
            getRaw(mine, mine.maker, "${ApiPaths.ACCOUNTING_POSTING_RULES}/${theirs.ruleId}$suffix")
                .andExpect {
                    status { isNotFound() }
                    jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_NOT_FOUND) }
                }
        }
        createVersion(mine, theirs.ruleId, mine.businessDate).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_NOT_FOUND) }
        }
        getRaw(mine, mine.maker, "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/$foreignVersion")
            .andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_VERSION_NOT_FOUND) }
            }
        patch(mine, mine.maker, foreignVersion, """{"row_version":0,"description":"Hijacked"}""")
            .andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_VERSION_NOT_FOUND) }
            }
        listOf(
            "submit" to """{"preview_facts":[$FACT]}""",
            "approve" to """{"reason":"x"}""",
            "reject" to """{"reason":"x"}""",
            "cancel" to """{"reason":"x"}""",
            "retire" to """{"reason":"x","effective_to":"${date(mine)}"}""",
            "preview" to FACTS_BODY,
        ).forEach { (act, body) ->
            action(mine, mine.maker, foreignVersion, act, body).andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_VERSION_NOT_FOUND) }
            }
        }

        assertEquals(before, snapshot(foreignVersion), "another tenant's row must not move")
    }

    @Test
    fun `a caller without the permission gets the named 403 and nothing is written`() {
        val tenant = fx.provisionTenant("api-403", fx.newUser("api-403"))
        val viewer = seedUser()
        tenants.grantTenantPermissionsExactly(tenant.organisationId, viewer, "posting_rule.view")
        val version = createVersion(tenant, tenant.ruleId, tenant.businessDate).body().id()
        val before = snapshot(version)

        // The token has the route authority, so each refusal is the service's, from the database.
        postRaw(tenant, viewer, ApiPaths.ACCOUNTING_POSTING_RULES, ruleBody("NEW-1", "NEW_EVENT"))
            .andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: posting_rule.create.") }
            }
        createVersion(tenant, tenant.ruleId, tenant.businessDate, actor = viewer).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: posting_rule.update.") }
        }
        patch(tenant, viewer, version, """{"row_version":0,"description":"x"}""").andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: posting_rule.update.") }
        }
        action(tenant, viewer, version, "submit", """{"preview_facts":[$FACT]}""").andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: posting_rule.submit.") }
        }
        action(tenant, viewer, version, "approve", "{}").andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: posting_rule.approve.") }
        }
        action(tenant, viewer, version, "cancel", """{"reason":"x"}""").andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: posting_rule.approve.") }
        }
        action(tenant, viewer, version, "reject", """{"reason":"x"}""").andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: posting_rule.approve.") }
        }
        action(
            tenant,
            viewer,
            version,
            "retire",
            """{"reason":"x","effective_to":"${date(tenant)}"}""",
        ).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: posting_rule.approve.") }
        }
        // Held: the view, so the reads and the read-only POSTs are answered.
        action(tenant, viewer, version, "preview", FACTS_BODY).andExpect { status { isOk() } }
        getRaw(tenant, viewer, "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/$version")
            .andExpect { status { isOk() } }

        assertEquals(1, rowCount(tenant.organisationId))
        assertEquals(before, snapshot(version))
    }

    @Test
    fun `a caller without the view is refused every read, naming the view`() {
        val tenant = fx.provisionTenant("api-noview", fx.newUser("api-noview"))
        val blind = seedUser()
        tenants.grantTenantPermissionsExactly(tenant.organisationId, blind, "gl_account.view")

        listOf(
            ApiPaths.ACCOUNTING_POSTING_RULES,
            "${ApiPaths.ACCOUNTING_POSTING_RULES}/${tenant.ruleId}",
            "${ApiPaths.ACCOUNTING_POSTING_RULES}/${tenant.ruleId}/versions",
            "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/${uuidV7()}",
        ).forEach { path ->
            getRaw(tenant, blind, path).andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: posting_rule.view.") }
            }
        }
    }

    @Test
    fun `the PLATFORM organisation is refused on reads and writes over the real stack`() {
        val platform =
            fx
                .provisionTenant(
                    "api-root-org",
                    fx.newUser("api-root-org"),
                ).copy(organisationId = PlatformOrganisation.ID)

        getRaw(platform, platform.maker, ApiPaths.ACCOUNTING_POSTING_RULES).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("tenant_context_required") }
        }
        postRaw(
            platform,
            platform.maker,
            ApiPaths.ACCOUNTING_POSTING_RULES,
            ruleBody("P-1", "P_EVENT"),
        ).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("tenant_context_required") }
        }
        dryRun(platform, "1.00", "KES").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("tenant_context_required") }
        }

        assertEquals(0, rowCount(PlatformOrganisation.ID))
    }

    @Test
    fun `a create replayed with the same key returns the same response and one row`() {
        val tenant = fx.provisionTenant("api-replay", fx.newUser("api-replay"))
        val key = uuidV7().toString()
        val body = ruleBody("R-REPLAY", "REPLAY_EVENT")

        val path = ApiPaths.ACCOUNTING_POSTING_RULES
        val first = postRaw(tenant, tenant.maker, path, body, key).andReturn().response
        val second = postRaw(tenant, tenant.maker, path, body, key).andReturn().response

        assertEquals(201, first.status)
        assertEquals(201, second.status)
        assertEquals(first.contentAsString, second.contentAsString)
        assertEquals(first.getHeader("Location"), second.getHeader("Location"))
        assertNull(first.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals("true", second.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(2, rowCount(tenant.organisationId))

        postRaw(
            tenant,
            tenant.maker,
            ApiPaths.ACCOUNTING_POSTING_RULES,
            ruleBody("R-OTHER", "REPLAY_EVENT"),
            key,
        ).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("idempotency_key_reused") }
        }
        assertEquals(2, rowCount(tenant.organisationId))
    }

    @Test
    fun `a transition replayed with the same key moves the version once`() {
        val tenant =
            fx.provisionTenant(
                "api-replay-transition",
                fx.newUser("api-replay-transition"),
            )
        val versionId = createVersion(tenant, tenant.ruleId, tenant.businessDate).body().id()
        val key = uuidV7().toString()
        val path = "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/$versionId/submit"

        val body = """{"preview_facts":[$FACT]}"""
        val first = postRaw(tenant, tenant.maker, path, body, key).andReturn().response
        val second = postRaw(tenant, tenant.maker, path, body, key).andReturn().response

        assertEquals(200, first.status)
        assertEquals(first.contentAsString, second.contentAsString)
        assertEquals("true", second.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(listOf("SUBMIT"), fx.transitionNames(tenant, UUID.fromString(versionId)))
    }

    @Test
    fun `malformed ids, pages and bodies are 400s, never 500s`() {
        val tenant = fx.provisionTenant("api-malformed", fx.newUser("api-malformed"))

        listOf(
            "${ApiPaths.ACCOUNTING_POSTING_RULES}/not-a-uuid",
            "${ApiPaths.ACCOUNTING_POSTING_RULES}/not-a-uuid/versions",
            "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/not-a-uuid",
        ).forEach { path ->
            getRaw(tenant, tenant.maker, path).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("invalid_parameter") }
            }
        }
        postRaw(
            tenant,
            tenant.maker,
            "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/not-a-uuid/approve",
            "{}",
        ).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("invalid_parameter") }
        }
        listOf("size=0", "size=101", "size=x", "cursor=%20", "cursor=a%2Fb").forEach { query ->
            getRaw(tenant, tenant.maker, "${ApiPaths.ACCOUNTING_POSTING_RULES}?$query").andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("invalid_parameter") }
            }
            getRaw(
                tenant,
                tenant.maker,
                "${ApiPaths.ACCOUNTING_POSTING_RULES}/${tenant.ruleId}/versions?$query",
            ).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("invalid_parameter") }
            }
        }
        getRaw(
            tenant,
            tenant.maker,
            "${ApiPaths.ACCOUNTING_POSTING_RULES}?event_code=lower",
        ).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("invalid_parameter") }
        }
        getRaw(
            tenant,
            tenant.maker,
            "${ApiPaths.ACCOUNTING_POSTING_RULES}/${tenant.ruleId}/versions?cursor=0",
        ).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("invalid_parameter") }
        }
        postRaw(tenant, tenant.maker, ApiPaths.ACCOUNTING_POSTING_RULES, """{"code":"bad code"}""")
            .andExpect { status { isBadRequest() } }
        createVersion(tenant, tenant.ruleId, tenant.businessDate, legs = "[]")
            .andExpect { status { isBadRequest() } }
        patch(tenant, tenant.maker, uuidV7().toString(), """{"row_version":0}""")
            .andExpect { status { isBadRequest() } }
        assertEquals(1, rowCount(tenant.organisationId))
    }

    @Test
    fun `a domain defect in a version body is a named 4xx, never a 500`() {
        val tenant = fx.provisionTenant("api-defects", fx.newUser("api-defects"))
        val missingAccount = uuidV7()

        createVersion(
            tenant,
            tenant.ruleId,
            tenant.businessDate,
            legs =
                "[" + leg("DEBIT", missingAccount) + "," +
                    leg("CREDIT", tenant.cashAccountId) + "]",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.ACCOUNT_NOT_POSTABLE) }
        }
        val twoResiduals =
            "[" + leg("DEBIT", tenant.cashAccountId, residual = true) + "," +
                leg("DEBIT", tenant.feeAccountId, residual = true) + "," +
                leg("CREDIT", tenant.cashAccountId) + "]"
        createVersion(tenant, tenant.ruleId, tenant.businessDate, legs = twoResiduals)
            .andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_LEGS_INVALID) }
            }
        val oneSided = createOneSidedVersion(tenant)
        action(
            tenant,
            tenant.maker,
            oneSided,
            "submit",
            """{"preview_facts":[$FACT]}""",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingRulePolicy.LEGS_ONE_SIDED) }
        }
        patch(tenant, tenant.maker, oneSided, """{"row_version":0,"legs":$twoResiduals}""")
            .andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_LEGS_INVALID) }
            }
        val retirement = """{"reason":"x","effective_to":"${date(tenant)}"}"""
        action(tenant, tenant.maker, oneSided, "retire", retirement).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value(PostingErrorCodes.POSTING_RULE_TRANSITION_NOT_ALLOWED) }
        }

        assertEquals(
            1,
            dsl.fetchCount(
                POSTING_RULE_VERSION,
                POSTING_RULE_VERSION.ORGANISATION_ID.eq(tenant.organisationId),
            ),
        )
    }

    @Test
    fun `a patch clears a description on an explicit null and keeps the legs it did not name`() {
        val tenant = fx.provisionTenant("api-patch", fx.newUser("api-patch"))
        val versionId = createVersion(tenant, tenant.ruleId, tenant.businessDate).body().id()
        patch(tenant, tenant.maker, versionId, """{"row_version":0,"description":"Kept words"}""")
            .andExpect { status { isOk() } }

        val onlyDescription =
            patch(tenant, tenant.maker, versionId, """{"row_version":1,"description":"More"}""")
                .andExpect { status { isOk() } }
                .body()
        assertEquals(2, onlyDescription.node("legs").size(), "the legs are carried over")
        assertEquals(
            date(tenant),
            onlyDescription.text("effective_from"),
            "the date is carried over",
        )

        val cleared =
            patch(tenant, tenant.maker, versionId, """{"row_version":2,"description":null}""")
                .andExpect { status { isOk() } }
                .body()
        assertEquals(null, cleared.optText("description"))
        assertEquals(2, cleared.node("legs").size())
        assertEquals(3, cleared.node("row_version").asInt())
    }

    @Test
    fun `a patch with an explicit null or a null element is a 400 and moves nothing`() {
        val tenant = fx.provisionTenant("api-patchnull", fx.newUser("api-patchnull"))
        val versionId = createVersion(tenant, tenant.ruleId, tenant.businessDate).body().id()
        val before = snapshot(versionId)

        listOf(
            """{"row_version":0,"legs":null}""",
            """{"row_version":0,"effective_from":null}""",
            """{"row_version":0,"legs":[null]}""",
            """{"row_version":null,"description":"x"}""",
        ).forEach { body ->
            patch(tenant, tenant.maker, versionId, body).andExpect { status { isBadRequest() } }
        }
        createVersion(tenant, tenant.ruleId, tenant.businessDate, legs = "[null]")
            .andExpect { status { isBadRequest() } }
        action(tenant, tenant.maker, versionId, "preview", """{"facts":[null]}""")
            .andExpect { status { isBadRequest() } }
        action(tenant, tenant.maker, versionId, "submit", """{"preview_facts":[null]}""")
            .andExpect { status { isBadRequest() } }

        assertEquals(before, snapshot(versionId))
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun ruleBody(
        code: String,
        event: String,
        product: String? = null,
        currency: String? = null,
    ): String {
        val dimensions =
            listOfNotNull(
                product?.let { ""","product_class":"$it"""" },
                currency?.let { ""","currency_code":"$it"""" },
            ).joinToString("")
        return """{"code":"$code","name":"Rule $code",""" +
            """"selector":{"event_code":"$event"$dimensions}}"""
    }

    private fun createRule(
        tenant: PostingRuleFixture.Tenant,
        code: String,
        event: String,
        product: String? = null,
        currency: String? = null,
    ): ApiResult =
        postRaw(
            tenant,
            tenant.maker,
            ApiPaths.ACCOUNTING_POSTING_RULES,
            ruleBody(code, event, product, currency),
        ).andExpect { status { isCreated() } }
            .body()

    /** Creates a draft version whose legs are all debits, which only a submission refuses. */
    private fun createOneSidedVersion(tenant: PostingRuleFixture.Tenant) =
        createVersion(
            tenant,
            tenant.ruleId,
            tenant.businessDate,
            legs =
                "[" + leg("DEBIT", tenant.cashAccountId) + "," +
                    leg("DEBIT", tenant.feeAccountId) + "]",
        ).andExpect { status { isCreated() } }.body().id()

    private fun createVersion(
        tenant: PostingRuleFixture.Tenant,
        ruleId: Any,
        from: LocalDate,
        actor: UUID = tenant.maker,
        legs: String =
            "[" + leg("DEBIT", tenant.cashAccountId) + "," +
                leg("CREDIT", tenant.liabilityAccountId) + "]",
    ): ResultActionsDsl =
        postRaw(
            tenant,
            actor,
            "${ApiPaths.ACCOUNTING_POSTING_RULES}/$ruleId/versions",
            """{"effective_from":"${from.format(ApiDateFormats.DATE)}","legs":$legs}""",
        )

    /** The tenant's one `FX_ROUNDING` account: a functional, postable expense account. */
    private fun insertFxRoundingAccount(tenant: PostingRuleFixture.Tenant): UUID =
        requireNotNull(
            dsl
                .insertInto(GL_ACCOUNT)
                .set(GL_ACCOUNT.IS_MONETARY, false)
                .set(GL_ACCOUNT.ORGANISATION_ID, tenant.organisationId)
                .set(GL_ACCOUNT.ACCOUNT_CODE, "5090")
                .set(GL_ACCOUNT.ACCOUNT_NAME, "FX rounding")
                .set(GL_ACCOUNT.ACCOUNT_CLASS, "EXPENSE")
                .set(GL_ACCOUNT.ACCOUNT_USAGE, "POSTABLE")
                .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, true)
                .set(GL_ACCOUNT.CURRENCY_CODE, "KES")
                .set(GL_ACCOUNT.DESIGNATION, "FX_ROUNDING")
                .set(GL_ACCOUNT.STATUS, "ACTIVE")
                .set(GL_ACCOUNT.CREATED_AT, OffsetDateTime.now())
                .set(GL_ACCOUNT.UPDATED_AT, OffsetDateTime.now())
                .returning(GL_ACCOUNT.ID)
                .fetchOne()
                ?.id,
        )

    private fun leg(
        side: String,
        account: UUID,
        percentage: String? = null,
        residual: Boolean = false,
        source: String = "PRINCIPAL",
    ): String {
        val share = percentage?.let { ""","amount_percentage":"$it"""" }.orEmpty()
        return """{"side":"$side","account_id":"$account","amount_source":"$source"$share,""" +
            """"is_residual":$residual}"""
    }

    private fun action(
        tenant: PostingRuleFixture.Tenant,
        actor: UUID,
        versionId: String,
        action: String,
        body: String,
    ): ResultActionsDsl =
        postRaw(
            tenant,
            actor,
            "${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/$versionId/$action",
            body,
        )

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun dryRun(
        tenant: PostingRuleFixture.Tenant,
        amount: String,
        currency: String,
        event: String = "SAVINGS_DEPOSIT",
        mode: String? = null,
        key: String = uuidV7().toString(),
        rate: String? = null,
    ): ResultActionsDsl {
        val modeField = mode?.let { ""","mode":"$it"""" }.orEmpty()
        return postRaw(
            tenant,
            tenant.maker,
            "${ApiPaths.ACCOUNTING_POSTING_RULES}/dry-run",
            """{"event_code":"$event","posting_date":"${date(tenant)}",""" +
                """"facts":[${fact(amount, currency, rate = rate)}]$modeField}""",
            key,
        )
    }

    private fun fact(
        amount: String,
        currency: String,
        code: String = "PRINCIPAL",
        rate: String? = null,
    ): String {
        val declared = rate?.let { ""","functional_per_unit_rate":"$it"""" }.orEmpty()
        return """{"code":"$code","amount":"$amount","currency_code":"$currency"$declared}"""
    }

    private fun usdFact(
        amount: String,
        rate: String? = null,
    ) = fact(amount, "USD", rate = rate)

    /**
     * Gives the tenant a USD asset and a USD liability, a rule pinned to USD over them and an
     * active version of it, approved by the checker over HTTP; returns the version's id.
     */
    private fun activateUsdRule(tenant: PostingRuleFixture.Tenant): String {
        val cash = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val savings = schema.insertAccount(tenant.organisationId, "2020", "LIABILITY", "USD")
        val rule = createRule(tenant, "SAVINGS-DEPOSIT-USD", "SAVINGS_DEPOSIT", currency = "USD")
        val versionId =
            createVersion(
                tenant,
                rule.id(),
                tenant.businessDate,
                legs = "[" + leg("DEBIT", cash) + "," + leg("CREDIT", savings) + "]",
            ).andExpect { status { isCreated() } }.body().id()
        val sample = """{"preview_facts":[${usdFact("100.00", RATE)}]}"""
        action(tenant, tenant.maker, versionId, "submit", sample)
            .andExpect { status { isOk() } }
        action(tenant, tenant.checker, versionId, "approve", """{"reason":"Fine"}""")
            .andExpect { status { isOk() } }
        return versionId
    }

    private fun date(tenant: PostingRuleFixture.Tenant): String =
        tenant.businessDate.format(ApiDateFormats.DATE)

    private fun postRaw(
        tenant: PostingRuleFixture.Tenant,
        actor: UUID,
        path: String,
        body: String,
        key: String = uuidV7().toString(),
    ): ResultActionsDsl =
        mockMvc.post(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token(tenant, actor)))
        }

    private fun patch(
        tenant: PostingRuleFixture.Tenant,
        actor: UUID,
        versionId: String,
        body: String,
    ): ResultActionsDsl =
        mockMvc.patch("${ApiPaths.ACCOUNTING_POSTING_RULE_VERSIONS}/$versionId") {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token(tenant, actor)))
        }

    private fun getRaw(
        tenant: PostingRuleFixture.Tenant,
        actor: UUID,
        path: String,
    ): ResultActionsDsl = mockMvc.get(path) { with(authentication(token(tenant, actor))) }

    private fun get(
        tenant: PostingRuleFixture.Tenant,
        path: String,
    ): ApiResult = getRaw(tenant, tenant.maker, path).andExpect { status { isOk() } }.body()

    private fun ResultActionsDsl.body(): ApiResult =
        ApiResult(json.readTree(andReturn().response.contentAsString))

    private fun token(
        tenant: PostingRuleFixture.Tenant,
        actor: UUID,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = tenant.organisationId,
            membershipId = uuidV7(),
            branchId = null,
            email = "$actor@rule-api.test",
            fullName = "Rule API actor",
            permissions = AUTHORITIES,
        ),
    )

    private fun statusOf(versionId: String): String? =
        dsl
            .select(POSTING_RULE_VERSION.STATUS)
            .from(POSTING_RULE_VERSION)
            .where(POSTING_RULE_VERSION.ID.eq(UUID.fromString(versionId)))
            .fetchOne(POSTING_RULE_VERSION.STATUS)

    /** The status, row version and description, which any write to the row would move. */
    private fun snapshot(versionId: String) =
        dsl
            .select(
                POSTING_RULE_VERSION.STATUS,
                POSTING_RULE_VERSION.ROW_VERSION,
                POSTING_RULE_VERSION.DESCRIPTION,
            ).from(POSTING_RULE_VERSION)
            .where(POSTING_RULE_VERSION.ID.eq(UUID.fromString(versionId)))
            .fetchOne()
            ?.intoList()

    private fun rowCount(organisationId: UUID): Int =
        dsl.fetchCount(POSTING_RULE, POSTING_RULE.ORGANISATION_ID.eq(organisationId))

    private fun seedUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "ruleapi-$id")
            .set(USER_ACCOUNT.EMAIL, "ruleapi-$id@seed.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "ruleapi")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private fun JsonNode.text(field: String): String = get(field).asString()

    private class ApiResult(
        private val root: JsonNode,
    ) {
        fun node(field: String): JsonNode = root.get(field)

        fun text(field: String): String = root.get(field).asString()

        fun optText(field: String): String? = root.get(field)?.takeUnless { it.isNull }?.asString()

        fun id(): String = text("id")
    }

    private companion object {
        const val FACT = """{"code":"PRINCIPAL","amount":"1000.00","currency_code":"KES"}"""
        const val FACTS_BODY = """{"facts":[$FACT]}"""
        const val RATE = "129.5"
        val AUTHORITIES =
            setOf(
                "posting_rule.view",
                "posting_rule.create",
                "posting_rule.update",
                "posting_rule.submit",
                "posting_rule.approve",
            )
    }
}
