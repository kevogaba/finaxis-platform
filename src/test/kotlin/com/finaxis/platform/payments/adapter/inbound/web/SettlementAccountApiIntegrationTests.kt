package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.payments.PaymentFixture
import com.finaxis.platform.payments.PaymentFixture.Tenant
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.adapter.outbound.persistence.SettlementAccountCiphertextSource
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/tenant/settlement-accounts` (#568, ADR 0067 M2, M3): a second
 * person approves an account, what they decided on never changes, and the society's own account
 * number leaves the store masked only.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class SettlementAccountApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val numbers: SettlementAccountCiphertextSource,
        private val keys: TenantDataKeyService,
        context: ApplicationContext,
    ) {
        private val cipher = context.getBean(TenantDataCipher::class.java)
        private val transactions = context.getBean(TransactionTemplate::class.java)
        private val fixture = PaymentFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)

        @Test
        fun `a second person approves, and the account then stands on the mapped GL account`() =
            with(requests) {
                val tenant = fixture.tenant()
                val pending = propose(tenant).expect(201)
                assertEquals("PENDING", pending.text("status"))
                assertEquals(tenant.glAccount.toString(), pending.text("gl_account_id"))
                assertEquals("KES", pending.text("currency_code"))
                assertEquals("50000.00", pending.text("float_minimum"))

                val approved = act(tenant.checker(), pending.id(), "approve").expect(200)
                assertEquals("APPROVED", approved.text("status"))
                assertEquals(tenant.checker.toString(), approved.text("decided_by"))
                assertEquals("false", approved.text("self_approved"))
                assertEquals(
                    approved,
                    get(tenant.maker(), "$ACCOUNTS/${pending.id()}").expect(200),
                )
                act(tenant.checker(), pending.id(), "approve").refused(409, NOT_PENDING)
            }

        @Test
        fun `the account number is sealed, masked, and in no audit or change row`() =
            with(requests) {
                val tenant = fixture.tenant()
                val account = propose(tenant).expect(201)
                assertTrue(account.text("account_number_masked").endsWith("4821"))
                assertTrue(NUMBER !in account.toString())

                val version = TenantCiphertext.keyVersionOf(sealed(account.id()))
                assertEquals(mapOf(version to 1L), numbers.countByKeyVersion(tenant.id))

                val audit =
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                        .and(AUDIT_EVENT.ACTION.like("settlement_account.%"))
                        .fetch()
                        .formatJSON()
                        .withoutIdsAndTimes()
                val changes =
                    dsl
                        .selectFrom(CONFIGURATION_CHANGE)
                        .where(CONFIGURATION_CHANGE.ENTITY_ID.eq(account.id()))
                        .fetch()
                assertTrue("settlement_account.propose" in audit)
                assertTrue(NUMBER !in audit && "50000" !in audit)
                val change = changes.single { it.columnAffected == "account_number_enc" }
                assertEquals(true, change.valueMasked)
                assertTrue("4821" !in changes.formatJSON().withoutIdsAndTimes())
            }

        @Test
        fun `a key rotation seals every account number again, a withdrawn one included`(): Unit =
            with(requests) {
                val tenant = fixture.tenant()
                val withdrawn = propose(tenant).expect(201).id()
                act(tenant.maker(), withdrawn, "withdraw").expect(200)
                val live = propose(tenant).expect(201).id()
                keys.rotate(tenant.id, tenant.maker, "rotate")

                val moved =
                    List(3) {
                        checkNotNull(
                            transactions.execute {
                                TenantDataScope.within(tenant.id) {
                                    numbers.reencryptBatch(tenant.id, 2, 1)
                                }
                            },
                        )
                    }

                assertEquals(listOf(1, 1, 0), moved)
                assertEquals(mapOf(2 to 2L), numbers.countByKeyVersion(tenant.id))
                TenantDataScope.within(tenant.id) {
                    val number = cipher.decryptText(tenant.id, contextOf(live), sealed(live))
                    assertEquals(NUMBER, number)
                }
            }

        @Test
        fun `the proposer decides nothing, only they withdraw, and a refusal is one row`(): Unit =
            with(requests) {
                val tenant = fixture.tenant()
                val id = propose(tenant).expect(201).id()
                listOf("approve", "reject").forEach { verb ->
                    act(tenant.maker(), id, verb, "No").refused(403, SELF)
                }
                act(tenant.checker(), id, "withdraw")
                    .refused(403, "payments.settlement_account_not_proposer")
                assertEquals(
                    listOf(
                        "settlement_account.approve",
                        "settlement_account.reject",
                        "settlement_account.withdraw",
                    ),
                    dsl
                        .select(AUDIT_EVENT.ACTION)
                        .from(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                        .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                        .orderBy(AUDIT_EVENT.ACTION)
                        .fetch(AUDIT_EVENT.ACTION),
                )
                act(tenant.maker(), id, "withdraw").expect(200)
            }

        @Test
        fun `with the switch off the proposer approves, marked, but never rejects`() =
            with(requests) {
                val tenant = fixture.tenant()
                fixture.switchOff(tenant, "require_maker_checker_for_settlement_accounts")
                val id = propose(tenant).expect(201).id()
                act(tenant.maker(), id, "reject", "No").refused(403, SELF)
                val approved = act(tenant.maker(), id, "approve").expect(200)
                assertEquals("true", approved.text("self_approved"))

                val row =
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                        .and(AUDIT_EVENT.ACTION.eq("settlement_account.approve"))
                        .fetchSingle()
                assertEquals("HIGH", row.severity)
                assertTrue("selfApproved" in row.metadataJsonb.toString())
            }

        @Test
        fun `a rejection needs a reason, which stays on the account alone`(): Unit =
            with(requests) {
                val tenant = fixture.tenant()
                val id = propose(tenant).expect(201).id()
                act(tenant.checker(), id, "reject", " ").refused(422, "payments.reason_required")
                act(tenant.checker(), id, "reject", "x".repeat(501))
                    .refused(422, "payments.reason_too_long")
                val rejected = act(tenant.checker(), id, "reject", "Wrong branch").expect(200)
                assertEquals("Wrong branch", rejected.text("decision_reason"))
                val audit =
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                        .fetch()
                        .formatJSON()
                assertTrue("Wrong branch" !in audit)
                propose(tenant).expect(201)
            }

        @Test
        fun `one live account stands on a GL account, and a code is used once for good`() =
            with(requests) {
                val tenant = fixture.tenant()
                val id = propose(tenant).expect(201).id()
                val second = fixture.settlementSet(tenant, "1011")
                propose(tenant, "code" to "OTHER")
                    .refused(409, "payments.settlement_account_gl_account_taken")
                propose(tenant, "mapping_set_id" to second)
                    .refused(409, "payments.settlement_account_code_taken")

                act(tenant.checker(), id, "close")
                    .refused(409, "payments.settlement_account_not_approved")
                act(tenant.checker(), id, "approve").expect(200)
                assertEquals(
                    "CLOSED",
                    act(tenant.checker(), id, "close").expect(200).text("status"),
                )
                propose(tenant, "code" to "OTHER").expect(201)
                propose(tenant, "mapping_set_id" to second)
                    .refused(409, "payments.settlement_account_code_taken")
            }

        @Test
        fun `the mapping set, its currency and the branch are checked`() =
            with(requests) {
                val tenant = fixture.tenant()
                val other = fixture.tenant()
                val unmapped =
                    fixture.mappingSet(tenant, AccountRole.CLEARING to tenant.glAccount)
                val foreign = fixture.settlementSet(tenant, "1012", currency = "USD")
                propose(tenant, "mapping_set_id" to unmapped)
                    .refused(422, "payments.settlement_account_not_mapped")
                propose(tenant, "mapping_set_id" to foreign)
                    .refused(422, "payments.settlement_account_currency_not_functional")
                propose(tenant, "mapping_set_id" to other.mappingSet)
                    .refused(404, "accounting.mapping_set_not_found")
                propose(tenant, "branch_id" to other.branch).refused(422, BRANCH_CODE)

                val id = propose(tenant).expect(201).id()
                dsl
                    .update(BRANCH)
                    .set(BRANCH.STATUS, "SUSPENDED")
                    .where(BRANCH.ID.eq(tenant.branch))
                    .execute()
                act(tenant.checker(), id, "approve").refused(422, BRANCH_CODE)
            }

        @Test
        fun `what the columns cannot hold is refused before it reaches the database`(): Unit =
            with(requests) {
                val tenant = fixture.tenant()
                listOf(
                    "account_number" to "12",
                    "account_number" to "0110 48<21",
                    "provider_code" to " ",
                    "provider_code" to "x".repeat(41),
                    "float_minimum" to "50000.001",
                    "float_maximum" to "49999.99",
                    "statement_expected" to true,
                ).forEach { change ->
                    propose(tenant, change).refused(422, "payments.settlement_account_invalid")
                }
                propose(tenant, "code" to "main").refused(422, "payments.code_invalid")
                propose(tenant, "name" to "x".repeat(201)).refused(422, "payments.name_invalid")
                propose(tenant, "float_minimum" to "-1").expect(400)
            }

        @Test
        fun `a file profile is active, of the right kind, and not retired while it is used`() =
            with(requests) {
                val tenant = fixture.tenant()
                val statement = statementProfile(tenant, "STMT")
                propose(tenant, "payout_profile_id" to statement).refused(422, NOT_USABLE)
                propose(tenant, "statement_profile_id" to uuidV7()).refused(422, NOT_USABLE)
                val id =
                    propose(
                        tenant,
                        "statement_profile_id" to statement,
                        "statement_expected" to true,
                    ).expect(201).id()
                send(tenant.maker(), "$PROFILES/$statement/retire")
                    .refused(409, "payments.file_profile_in_use")
                act(tenant.maker(), id, "withdraw").expect(200)
                send(tenant.maker(), "$PROFILES/$statement/retire").expect(200)
                propose(tenant, "statement_profile_id" to statement).refused(422, NOT_USABLE)
            }

        @Test
        fun `the settings of an approved account are edited from the version that was read`() =
            with(requests) {
                val tenant = fixture.tenant()
                val pending = propose(tenant).expect(201)
                settings(tenant, pending.id(), 0)
                    .refused(409, "payments.settlement_account_not_approved")
                val approved = act(tenant.checker(), pending.id(), "approve").expect(200)
                val version = approved.required("row_version").asLong()

                val edited = settings(tenant, pending.id(), version).expect(200)
                assertEquals("Renamed", edited.text("name"))
                assertTrue(edited.required("float_minimum").isNull)
                assertEquals("900000.00", edited.text("float_maximum"))
                assertEquals(approved.text("branch_id"), edited.text("branch_id"))
                settings(tenant, pending.id(), version)
                    .refused(409, "payments.settlement_account_stale")
            }

        @Test
        fun `the permissions gate every route and no tenant sees another's`(): Unit =
            with(requests) {
                val tenant = fixture.tenant()
                val key = uuidV7()
                val id = propose(tenant, key = key).expect(201).id()
                assertEquals(id, propose(tenant, key = key).expect(201).id())

                val outsider = Caller(tenant.id, fixture.outsider())
                val other = fixture.tenant()
                get(outsider, ACCOUNTS).expect(403)
                get(outsider, "$ACCOUNTS/$id").expect(403)
                get(other.maker(), "$ACCOUNTS/$id").expect(404)
                val mine = get(tenant.maker(), "$ACCOUNTS?status=PENDING").expect(200)
                assertEquals(listOf(id), mine.required("items").values().map { it.id() })
                val theirs = get(other.maker(), ACCOUNTS).expect(200)
                assertEquals(0, theirs.required("items").size())
                listOf("approve", "reject", "withdraw", "close").forEach { verb ->
                    act(outsider, id, verb, "No").expect(403)
                    act(other.checker(), id, verb, "No").expect(404)
                }
                settings(tenant, id, 0, outsider).expect(403)
                settings(tenant, id, 0, other.maker()).expect(404)
            }

        @Test
        fun `two simultaneous proposals make one account, decided once`() {
            val tenant = fixture.tenant()
            assertEquals(
                listOf(201, 409),
                simultaneously { propose(tenant).andReturn().response.status },
            )
            val id =
                checkNotNull(
                    dsl.fetchValue(
                        SETTLEMENT_ACCOUNT.ID,
                        SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(tenant.id),
                    ),
                )
            assertEquals(
                listOf(200, 409),
                simultaneously {
                    act(tenant.checker(), id, "approve").andReturn().response.status
                },
            )
        }

        private fun sealed(id: UUID): String =
            checkNotNull(
                dsl.fetchValue(
                    SETTLEMENT_ACCOUNT.ACCOUNT_NUMBER_ENC,
                    SETTLEMENT_ACCOUNT.ID.eq(id),
                ),
            )

        private fun contextOf(id: UUID) = SettlementAccountCiphertextSource.numberContext(id)

        private fun simultaneously(request: () -> Int): List<Int> =
            (1..2)
                .map { CompletableFuture.supplyAsync(request) }
                .map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                .sorted()

        /** Proposes a plain, admissible account of [tenant] with [changes]. */
        private fun propose(
            tenant: Tenant,
            vararg changes: Pair<String, Any?>,
            key: UUID = uuidV7(),
        ): ResultActionsDsl =
            requests.send(
                tenant.maker(),
                ACCOUNTS,
                mapOf(
                    "code" to "MAIN",
                    "name" to "Main account",
                    "kind" to "BANK",
                    "branch_id" to tenant.branch,
                    "mapping_set_id" to tenant.mappingSet,
                    "provider_code" to "OUR_BANK",
                    "account_number" to NUMBER,
                    "float_minimum" to "50000",
                    "float_maximum" to "2000000",
                ) + changes,
                key = key,
            )

        private fun act(
            caller: Caller,
            id: UUID,
            verb: String,
            reason: String? = null,
        ): ResultActionsDsl =
            requests.send(
                caller,
                "$ACCOUNTS/$id/$verb",
                if (verb == "reject") mapOf("reason" to reason) else null,
            )

        private fun settings(
            tenant: Tenant,
            id: UUID,
            version: Long,
            by: Caller = tenant.maker(),
        ): ResultActionsDsl =
            requests.send(
                by,
                "$ACCOUNTS/$id/settings",
                mapOf(
                    "row_version" to version,
                    "name" to "Renamed",
                    "statement_expected" to false,
                    "float_maximum" to "900000",
                ),
                HttpMethod.PUT,
            )

        private fun statementProfile(
            tenant: Tenant,
            code: String,
        ): UUID =
            with(requests) {
                send(
                    tenant.maker(),
                    PROFILES,
                    mapOf(
                        "code" to code,
                        "name" to "Statement",
                        "kind" to "STATEMENT",
                        "format" to "MT940",
                    ),
                ).expect(201).id()
            }

        private fun Tenant.maker() = Caller(id, maker)

        private fun Tenant.checker() = Caller(id, checker)

        private companion object {
            const val TIMEOUT_SECONDS = 30L
            const val ACCOUNTS = ApiPaths.SETTLEMENT_ACCOUNTS
            const val PROFILES = ApiPaths.PAYMENT_FILE_PROFILES
            const val NUMBER = "0110 9988 4821"
            const val SELF = "payments.settlement_account_self_decision"
            const val NOT_PENDING = "payments.settlement_account_not_pending"
            const val NOT_USABLE = "payments.file_profile_not_usable"
            const val BRANCH_CODE = "payments.settlement_account_branch_not_active"
        }
    }
