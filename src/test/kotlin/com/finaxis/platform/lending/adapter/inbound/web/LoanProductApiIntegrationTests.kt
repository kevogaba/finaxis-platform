package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanProductFixture
import com.finaxis.platform.lending.LoanProductFixture.Society
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.id
import com.finaxis.platform.lending.items
import com.finaxis.platform.lending.text
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of the loan product routes (#605, ADR 0069 N1): products with terms of their
 * own, each version proposed by one person, checked and approved by another.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanProductApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = LoanProductFixture(context, dsl, database)
        private val api = LendingApi(mockMvc, codec, AUTHORITIES)

        @Test
        fun `two products with their own terms, charges and accounts are in force together`() {
            val at = fixture.society()
            val fees = fixture.account(at, "4021", "INCOME")
            val otherSet = fixture.mappingSet(at, at.accounts + (AccountRole.FEES to fees))
            val full = full(at)
            val emergency =
                terms(at) +
                    mapOf(
                        "mapping_set_id" to "$otherSet",
                        "interest" to
                            interest("FLAT", "1.5") + ("late_interest" to "AS_SCHEDULED"),
                    )
            val products = listOf("DEVELOPMENT" to full, "EMERGENCY" to emergency)
            val versions =
                products.associate { (code, terms) ->
                    val product = create(at, code)
                    val version = propose(at, product, terms).expect(201).id()
                    act(at, at.tenant.checker, version, "approve").expect(200)
                    code to version
                }

            val listed = get(at, PRODUCTS).expect(200).items()
            assertEquals(versions.keys.toList(), listed.map { it.text("code") })
            assertEquals(
                versions.values.map { "$it" },
                listed.map { it.text("version_in_force_id") },
            )
            products.forEach { (code, terms) ->
                val shown = get(at, "$VERSIONS/${versions.getValue(code)}").expect(200)
                assertStates(terms, shown.required("terms"))
                assertEquals("APPROVED", shown.required("decision").text("status"))
            }
        }

        @Test
        fun `the next version supersedes the approved one, whose terms stay`() {
            val at = fixture.society()
            val product = create(at, "DEVELOPMENT")
            val first = propose(at, product, full(at)).expect(201).id()
            propose(at, product, terms(at)).refused(409, "lending.pending_exists")
            act(at, at.tenant.checker, first, "approve").expect(200)
            act(at, at.tenant.checker, first, "approve").refused(409, "lending.not_pending")

            propose(at, product, terms(at)).refused(422, "lending.starts_before_predecessor")
            val start = at.tenant.today.plusDays(10)
            val next = terms(at) + ("effective_from" to start.asApiDate())
            val second = propose(at, product, next).expect(201).id()
            assertEquals(
                "$second",
                get(at, "$PRODUCTS/$product").expect(200).text("pending_version_id"),
            )
            act(at, at.tenant.checker, second, "approve").expect(200)

            val old = get(at, "$VERSIONS/$first").expect(200)
            assertStates(full(at), old.required("terms"))
            assertEquals("SUPERSEDED", old.required("decision").text("status"))
            assertEquals(start.minusDays(1).asApiDate(), old.text("effective_to"))
            assertEquals(
                "$first",
                get(at, "$PRODUCTS/$product").expect(200).text("version_in_force_id"),
            )
            assertEquals(
                listOf(second, first),
                get(at, "$PRODUCTS/$product/versions").expect(200).items().map { it.id() },
            )
            assertEquals(
                mapOf(
                    "loan_product.create" to 1,
                    "loan_product.propose" to 2,
                    "loan_product.approve" to 2,
                ),
                audited(at, "SUCCESS").groupingBy { it }.eachCount(),
            )
            assertEquals(setOf("loan_product", "loan_product_version"), changedTables(at))
        }

        @Test
        fun `terms no loan can have are refused with the field they are about`() {
            val at = fixture.society()
            val product = create(at, "DEVELOPMENT")
            val invalid = propose(at, product, terms(at) + ("amount_max" to "1")).expect(422)
            assertEquals("lending.product_terms_invalid", invalid.text("code"))
            assertEquals(
                "amount_max",
                invalid
                    .required("violations")
                    .values()
                    .single()
                    .text("field"),
            )
            propose(at, product, terms(at) + ("interest" to null)).expect(400)
            propose(at, product, terms(at) + ("interest" to mapOf("annual_rate" to "x")))
                .expect(400)
            val past =
                at.tenant.today
                    .minusDays(1)
                    .asApiDate()
            propose(at, product, terms(at) + ("effective_from" to past))
                .refused(422, "lending.effective_from_past")
            createAs(at, "DEVELOPMENT").refused(409, "lending.product_code_taken")
            createAs(at, "development").refused(422, "lending.field_invalid")
        }

        @Test
        fun `terms are held to the law of the market`() {
            val at =
                fixture.society(
                    mapOf(
                        "loan_max_term_months" to "12",
                        "loan_prepayment_charge_allowed" to "false",
                        "loan_security_rule" to "\"FULL\"",
                        "loan_product_needs_authority" to "true",
                    ),
                )
            val product = create(at, "DEVELOPMENT")
            val covered = listOf(mapOf("kind" to "DEPOSITS", "cover_percent" to "100"))
            val lawful =
                terms(at) +
                    mapOf(
                        "security" to covered,
                        "authority_approval_reference" to "TCDC/1",
                    )
            listOf(
                lawful + ("repayment" to repayment() + ("instalments_max" to 13)) to
                    "lending.term_too_long",
                lawful + ("charges" to listOf(charge("EARLY", "AT_PAYOFF"))) to
                    "lending.prepayment_charge_not_allowed",
                lawful + ("security" to listOf(covered.single() + ("cover_percent" to "99"))) to
                    "lending.security_insufficient",
                lawful - "authority_approval_reference" to "lending.authority_approval_required",
            ).forEach { (terms, code) -> propose(at, product, terms).refused(422, code) }
            propose(at, product, lawful).expect(201)
        }

        @Test
        fun `a rule is at least as strict as the by-laws`() {
            val at = fixture.society()
            fixture.approveBylaws(
                at.tenant,
                mapOf(
                    "loan_deposit_multiple" to "3",
                    "loan_minimum_net_pay_percent" to "33",
                    "loan_minimum_membership_months" to 6,
                    "loan_minimum_share_capital" to fixture.money("1000"),
                ),
            )
            val product = create(at, "DEVELOPMENT")
            mapOf(
                "DEPOSIT_MULTIPLE" to "3.5",
                "NET_PAY" to "30",
                "TENURE" to "5",
                "SHARES" to "999",
            ).forEach { (type, limit) ->
                propose(at, product, terms(at, type to limit))
                    .refused(422, "lending.looser_than_bylaw")
            }
            val strict =
                arrayOf("DEPOSIT_MULTIPLE" to "3", "NET_PAY" to "40", "EXISTING_LOANS" to "1")
            propose(at, product, terms(at, *strict)).expect(201)
        }

        @Test
        fun `terms need receipts, a policy in force and accounts that prove a loan`() {
            val early = fixture.society(receiptsOnly = false)
            propose(early, create(early, "DEVELOPMENT"), terms(early))
                .refused(409, "lending.receipts_required")

            val at = fixture.society()
            val product = create(at, "DEVELOPMENT")
            val later =
                fixture.approvedPolicy(at.tenant, at.tenant.today.plusDays(5), code = "LATER")
            propose(at, product, terms(at) + ("approval_policy_id" to "$later"))
                .refused(422, "lending.policy_not_in_force")
            val plain = fixture.account(at, "1190", "ASSET")
            val unproven =
                fixture.mappingSet(at, at.accounts + (AccountRole.PRINCIPAL to plain))
            propose(at, product, terms(at) + ("mapping_set_id" to "$unproven"))
                .refused(422, "lending.control_account_wrong")
            val partial = fixture.mappingSet(at, at.accounts - AccountRole.PENALTY_INCOME)
            propose(at, product, full(at) + ("mapping_set_id" to "$partial")).expect(422)
            propose(at, product, terms(at) + ("mapping_set_id" to "$partial")).expect(201)
        }

        @Test
        fun `nobody approves or rejects their own terms, unless the society switched that off`() {
            val at = fixture.society()
            val tenant = at.tenant
            val product = create(at, "DEVELOPMENT")
            val version = propose(at, product, terms(at)).expect(201).id()
            act(at, tenant.maker, version, "approve").refused(403, "lending.self_decision")
            act(at, tenant.checker, version, "withdraw").refused(403, "lending.not_proposer")
            assertEquals(
                listOf("loan_product.approve", "loan_product.withdraw"),
                audited(at, "DENIED").sorted(),
            )
            act(at, tenant.checker, version, "reject").refused(422, "lending.reason_required")
            act(at, tenant.checker, version, "reject", "Too dear").expect(200)
            val withdrawn = propose(at, product, terms(at)).expect(201).id()
            act(at, tenant.maker, withdrawn, "withdraw").expect(200)

            fixture.lending.switchOff(tenant, "require_maker_checker_for_loan_products")
            val own = propose(at, product, terms(at)).expect(201).id()
            act(at, tenant.maker, own, "approve").expect(200)
            val decision = get(at, "$VERSIONS/$own").expect(200).required("decision")
            assertEquals("true", decision.text("self_approved"))
        }

        @Test
        fun `each act needs its own code, and another society's product is not found`() {
            val at = fixture.society()
            val other = fixture.society()
            val product = create(at, "DEVELOPMENT")
            val version = propose(at, product, terms(at)).expect(201).id()
            val tenant = at.tenant
            val viewer = fixture.lending.officer(tenant.id, LendingPermissions.PRODUCT_VIEW)
            val nobody = fixture.lending.officer(tenant.id)
            val reads =
                listOf("$PRODUCTS/$product", "$PRODUCTS/$product/versions", "$VERSIONS/$version")
            reads.forEach {
                api.get(tenant.id, viewer, it).expect(200)
                api.get(tenant.id, nobody, it).refused(403, "forbidden")
                get(other, it).expect(404)
            }
            api.get(tenant.id, nobody, PRODUCTS).refused(403, "forbidden")
            val named = mapOf("code" to "OTHER", "name" to "Other")
            api.post(tenant.id, viewer, PRODUCTS, named).refused(403, "forbidden")
            api
                .post(tenant.id, viewer, "$PRODUCTS/$product/versions", terms(at))
                .refused(403, "forbidden")
            act(at, viewer, version, "approve").refused(403, "forbidden")
            act(at, viewer, version, "withdraw").refused(403, "forbidden")
            propose(other, product, terms(other)).expect(404)
            act(other, other.tenant.checker, version, "approve").expect(404)
            // Nor may terms refer to another society's policy or accounts.
            val mine = create(other, "DEVELOPMENT")
            propose(other, mine, terms(other) + ("approval_policy_id" to "${at.policy}"))
                .refused(422, "lending.policy_not_in_force")
            assertTrue(
                propose(other, mine, terms(other) + ("mapping_set_id" to "${at.mappingSet}"))
                    .status in CLIENT_ERRORS,
            )
        }

        @Test
        fun `the calculator shows a loan under a version of any status`() {
            val at = fixture.society()
            val charges = listOf(charge("FEE", "DEDUCTED"), charge("LEDGER", "PERIODIC"))
            val version =
                propose(at, create(at, "DEVELOPMENT"), terms(at) + ("charges" to charges))
                    .expect(201)
                    .id()
            val quote = "$VERSIONS/$version/quote"

            val shown = get(at, "$quote?amount=10000&instalments=4").expect(200)
            assertStates(
                mapOf(
                    "amount" to "10000.00",
                    "deducted_charges" to "250.00",
                    "capitalised_charges" to "0.00",
                    "net_payout" to "9750.00",
                    "principal" to "10000.00",
                    "total_instalment_charges" to "750.00",
                ),
                shown,
            )
            val lines = shown.required("schedule").values()
            val totals = lines.map { it.text("total_due").toBigDecimal() }
            assertEquals("0.00", "${totals.first()}")
            assertEquals(shown.text("total_payable"), "${totals.sumOf { it }}")
            assertEquals("0.00", lines.last().text("principal_after"))
            val tomorrow =
                at.tenant.today
                    .plusDays(1)
                    .asApiDate()
            get(at, "$quote?amount=10000&instalments=4&starts_on=$tomorrow").expect(200)

            mapOf(
                "amount=999&instalments=4" to "amount",
                "amount=10000&instalments=13" to "instalments",
                "amount=10000&instalments=4&starts_on=01-01-2020" to "starts_on",
            ).forEach { (asked, field) ->
                val refused = get(at, "$quote?$asked").expect(422)
                assertEquals("lending.quote_invalid", refused.text("code"))
                val violation = refused.required("violations").values().single()
                assertEquals(field, violation.text("field"))
            }
            get(at, "$quote?amount=x&instalments=4").expect(400)
            get(at, "$quote?amount=10000&instalments=4&starts_on=2027-01-01").expect(400)
            val nobody = fixture.lending.officer(at.tenant.id)
            api
                .get(at.tenant.id, nobody, "$quote?amount=10000&instalments=4")
                .refused(403, "forbidden")
            get(fixture.society(), "$quote?amount=10000&instalments=4").expect(404)
        }

        private fun createAs(
            at: Society,
            code: String,
        ) = api.post(
            at.tenant.id,
            at.tenant.maker,
            PRODUCTS,
            mapOf("code" to code, "name" to "Product $code"),
        )

        private fun create(
            at: Society,
            code: String,
        ): UUID = createAs(at, code).expect(201).id()

        private fun propose(
            at: Society,
            product: UUID,
            terms: Map<String, Any?>,
        ) = api.post(at.tenant.id, at.tenant.maker, "$PRODUCTS/$product/versions", terms)

        private fun act(
            at: Society,
            person: UUID,
            version: UUID,
            verb: String,
            reason: String? = null,
        ) = api.post(
            at.tenant.id,
            person,
            "$VERSIONS/$version/$verb",
            if (verb == "reject") mapOf("reason" to reason) else null,
        )

        private fun get(
            at: Society,
            path: String,
        ) = api.get(at.tenant.id, at.tenant.maker, path)

        /** Terms without security, charges or a penalty, asking for [rules]. */
        private fun terms(
            at: Society,
            vararg rules: Pair<String, String>,
        ): Map<String, Any?> =
            mapOf(
                "effective_from" to at.tenant.today.asApiDate(),
                "amount_min" to "1000.00",
                "amount_max" to "500000.00",
                "interest" to interest("REDUCING_ANNUITY", "12"),
                "repayment" to repayment(),
                "appraisal" to
                    mapOf(
                        "rules" to rules.map { mapOf("type" to it.first, "limit" to it.second) },
                        "route" to listOf("APPRAISAL"),
                    ),
                "offer" to mapOf("acceptance_methods" to listOf("SIGNED_AGREEMENT"), "days" to 30),
                "mapping_set_id" to "${at.mappingSet}",
                "approval_policy_id" to "${at.policy}",
            )

        /** Terms that state everything there is to state. */
        private fun full(at: Society): Map<String, Any?> =
            terms(at) +
                mapOf(
                    "appraisal" to
                        mapOf(
                            "rules" to listOf(mapOf("type" to "EXISTING_LOANS", "limit" to "2")),
                            "route" to
                                listOf(
                                    "EMPLOYER_CONFIRMATION",
                                    "APPRAISAL",
                                    "SECURITY_CONFIRMATION",
                                ),
                            "new_member_months" to 6,
                        ),
                    "security" to
                        listOf(
                            mapOf("kind" to "DEPOSITS", "cover_percent" to "33.5"),
                            mapOf("kind" to "GUARANTORS", "cover_percent" to "66.5"),
                        ),
                    "charges" to
                        listOf(
                            charge("COVER", "PERIODIC") + ("role" to "INSURANCE_PAYABLE"),
                            charge("PROCESSING", "DEDUCTED") +
                                mapOf(
                                    "basis" to "PERCENT",
                                    "value" to "1.5",
                                    "minimum" to "100.00",
                                    "maximum" to "5000.00",
                                ),
                        ),
                    "penalty" to
                        mapOf(
                            "basis" to "PERCENT",
                            "value" to "2",
                            "base" to "PRINCIPAL",
                            "grace_days" to 5,
                            "monthly" to true,
                            "maximum" to "1000.00",
                        ),
                    "top_up_allowed" to true,
                    "tranches_allowed" to true,
                    "authority_approval_reference" to "REF/1",
                )

        private fun interest(
            method: String,
            rate: String,
        ): Map<String, Any?> =
            mapOf(
                "method" to method,
                "annual_rate" to rate,
                "late_interest" to "ACTUAL_BALANCE",
                "day_count" to "ACTUAL_365",
            )

        private fun repayment(): Map<String, Any?> =
            mapOf(
                "frequency" to "MONTHLY",
                "instalments_min" to 3,
                "instalments_max" to 12,
                "principal_grace" to 2,
                "interest_grace" to 1,
                "due_day" to 28,
                "first_instalment_days" to 14,
                "rounding_step" to "10.00",
                "allocation_order" to listOf("PENALTY", "INTEREST", "FEE", "PRINCIPAL"),
                "prepayment_mode" to "REDUCE_INSTALMENT",
            )

        private fun charge(
            code: String,
            timing: String,
        ): Map<String, Any?> =
            mapOf(
                "code" to code,
                "name" to "Charge $code",
                "basis" to "FLAT",
                "value" to "250.00",
                "timing" to timing,
            )

        /** Everything [stated] is what a read [shown] answers, however deep. */
        private fun assertStates(
            stated: Map<String, Any?>,
            shown: JsonNode,
        ) {
            stated.forEach { (field, value) -> assertStates(field, value, shown.required(field)) }
        }

        private fun assertStates(
            field: String,
            value: Any?,
            shown: JsonNode,
        ) {
            when (value) {
                is Map<*, *> -> {
                    value.forEach { (key, inner) ->
                        assertStates("$field.$key", inner, shown.required("$key"))
                    }
                }

                is List<*> -> {
                    assertEquals(value.size, shown.size(), field)
                    value.forEachIndexed { index, inner ->
                        assertStates("$field[$index]", inner, shown.required(index))
                    }
                }

                else -> {
                    assertEquals(codec.mapper.valueToTree<JsonNode>(value), shown, field)
                }
            }
        }

        private fun audited(
            at: Society,
            outcome: String,
        ): List<String> =
            dsl
                .select(AUDIT_EVENT.ACTION)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id))
                .and(AUDIT_EVENT.OUTCOME.eq(outcome))
                .and(AUDIT_EVENT.ACTION.startsWith("loan_product."))
                .fetch { it.value1()!! }

        private fun changedTables(at: Society): Set<String> =
            dsl
                .selectDistinct(CONFIGURATION_CHANGE.TABLE_AFFECTED)
                .from(CONFIGURATION_CHANGE)
                .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(at.tenant.id))
                .and(CONFIGURATION_CHANGE.TABLE_AFFECTED.startsWith("loan_product"))
                .fetchSet { it.value1()!! }

        private companion object {
            const val PRODUCTS = ApiPaths.LOAN_PRODUCTS
            const val VERSIONS = ApiPaths.LOAN_PRODUCT_VERSIONS
            val CLIENT_ERRORS = 400..499
            val AUTHORITIES =
                setOf(
                    LendingPermissions.PRODUCT_VIEW,
                    LendingPermissions.PRODUCT_PROPOSE,
                    LendingPermissions.PRODUCT_APPROVE,
                )
        }
    }
