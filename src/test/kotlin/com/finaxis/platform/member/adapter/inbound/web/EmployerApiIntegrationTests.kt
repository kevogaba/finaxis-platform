package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.application.employer.EmployerService
import com.finaxis.platform.member.application.employer.EmployerTarget
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberPermissions
import org.awaitility.Awaitility.await
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/tenant/employers` (#540, ADR 0062 P15): every employer change needs
 * a second person, and the register is read with the view at any branch.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class EmployerApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
        private val employers: EmployerService,
        private val transaction: TransactionTemplate,
    ) : EmployerApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Test
        fun `a second person approves an employer and its changes, never the proposer`() {
            val tenant = registry()
            val id = create(tenant.maker, "E-1", "Mlima Estates", "CO-1").expect(201).id()

            assertEquals(
                "member.employer_self_decision",
                decide(tenant.maker, id, "approve", 0).expect(403).text("code"),
            )
            val approved = decide(tenant.checker, id, "approve", 0).expect(200)
            assertEquals("ACTIVE", approved.text("status"))
            assertEquals("1", approved.text("row_version"))

            val changed =
                change(tenant.maker, id, 1, "Mlima Estates Ltd", null).expect(200)
            assertEquals("Mlima Estates", changed.text("name"))
            assertEquals("Mlima Estates Ltd", changed.text("proposed_name"))
            assertEquals(
                "member.employer_change_pending",
                change(tenant.maker, id, 2, "Other", null).expect(409).text("code"),
            )
            decide(tenant.maker, id, "approve", 2).expect(403)
            val applied = decide(tenant.checker, id, "approve", 2).expect(200)
            assertEquals("Mlima Estates Ltd", applied.text("name"))
            assertTrue(applied.path("check_off_code").isNull)
            assertTrue(applied.path("proposed_name").isNull)
            // A write answers with ids; the read names them.
            assertNull(applied.nullable("people"))
            assertEquals(
                listOf(tenant.maker.principal.userId, tenant.checker.principal.userId),
                read(tenant.maker, id).expect(200).people(),
            )

            assertTrue(
                audits(tenant.id).count {
                    it.first == "employer.approve" && it.second == "DENIED"
                } == 2,
            )
        }

        @Test
        fun `with the switch off the proposer approves and rejects, audited as their own`() {
            val tenant = registry()
            dsl.switchSecondPersonOff(tenant.id, SWITCH)
            val id = create(tenant.maker, "E-1", "Mlima", null).expect(201).id()
            assertEquals(
                "ACTIVE",
                decide(tenant.maker, id, "approve", 0).expect(200).text("status"),
            )
            change(tenant.maker, id, 1, "Changed", null).expect(200)
            val rejected = decide(tenant.maker, id, "reject", 2, "No").expect(200)
            assertEquals("Mlima", rejected.text("name"))
            assertFalse(rejected.required("proposal_withdrawn").asBoolean())

            listOf("employer.approve", "employer.reject").forEach { action ->
                assertEquals(listOf("HIGH" to true), dsl.selfApprovals(tenant.id, action))
            }
        }

        @Test
        fun `an officer who captures members picks an active employer without the register`() {
            val tenant = registry()
            val active = approved(tenant, "E-1", "Mlima Estates", "CO-1")
            create(tenant.maker, "E-2", "Mlima Tea", null).expect(201)
            val officer = seedUser("employer-picker")
            fixture.grantTenantPermissionsWithViews(tenant.id, officer, MemberPermissions.CAPTURE)

            fun options(user: UUID) =
                mockMvc.get("${ApiPaths.EMPLOYERS}/capture-options?q=mlima") {
                    with(authentication(token(tenant.id, user)))
                }
            // The second one waits for its approval, so it cannot be named yet.
            val option = options(officer).expect(200).required("items").single()
            assertEquals(setOf("id", "code", "name"), option.fields())
            assertEquals("$active", option.text("id"))
            read(token(tenant.id, officer), active).expect(403)
            options(seedUser("employer-stranger")).expect(403)
        }

        @Test
        fun `with the switch off a proposer without the approve permission is still refused`() {
            val tenant = registry()
            dsl.switchSecondPersonOff(tenant.id, SWITCH)
            val user = seedUser("employer-proposer-only")
            fixture.grantTenantPermissionsWithViews(
                tenant.id,
                user,
                MemberPermissions.EMPLOYER_MANAGE,
            )
            // The token passes the route gate; the service reads the grants.
            val proposer =
                token(
                    tenant.id,
                    user,
                    setOf(
                        MemberPermissions.EMPLOYER_VIEW,
                        MemberPermissions.EMPLOYER_MANAGE,
                        MemberPermissions.EMPLOYER_APPROVE,
                    ),
                )
            val id = create(proposer, "E-1", "Mlima", null).expect(201).id()

            decide(proposer, id, "approve", 0).expect(403)
            decide(proposer, id, "reject", 0, "No").expect(403)
            assertEquals(
                "PENDING_APPROVAL",
                read(tenant.maker, id).expect(200).text("status"),
            )
        }

        @Test
        fun `a rejection needs a reason and leaves the approved employer as it was`() {
            val tenant = registry()
            val id = approved(tenant, "E-1", "Mlima", "CO-1")
            change(tenant.maker, id, 1, "Changed", "CO-2").expect(200)
            assertEquals(
                "member.employer_reason_required",
                decide(tenant.checker, id, "reject", 2, " ").expect(422).text("code"),
            )
            val rejected = decide(tenant.checker, id, "reject", 2, "Secret grounds").expect(200)
            assertEquals("ACTIVE", rejected.text("status"))
            assertEquals("Mlima", rejected.text("name"))
            assertTrue(rejected.path("proposed_name").isNull)
            assertEquals("Secret grounds", rejected.text("decision_reason"))
            assertFalse(
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .fetch()
                    .formatJSON()
                    .contains("Secret grounds"),
            )

            val refused = create(tenant.maker, "E-2", "Refused", null).expect(201).id()
            assertEquals(
                "REJECTED",
                decide(tenant.checker, refused, "reject", 0, "Unknown").expect(200).text("status"),
            )
            // A rejected registration frees its code.
            create(tenant.maker, "E-2", "Second try", null).expect(201)
        }

        @Test
        fun `deactivating and reactivating need a second person`() {
            val tenant = registry()
            val id = approved(tenant, "E-1", "Mlima", "CO-1")

            val pending = status(tenant.maker, id, "deactivate", 1).expect(200)
            assertEquals("ACTIVE", pending.text("status"))
            assertEquals("INACTIVE", pending.text("proposed_status"))
            decide(tenant.maker, id, "approve", 2).expect(403)
            assertEquals(
                "INACTIVE",
                decide(tenant.checker, id, "approve", 2).expect(200).text("status"),
            )
            assertEquals(
                "member.employer_not_changeable",
                status(tenant.maker, id, "deactivate", 3).expect(409).text("code"),
            )

            status(tenant.maker, id, "reactivate", 3).expect(200)
            assertEquals(
                "ACTIVE",
                decide(tenant.checker, id, "approve", 4).expect(200).text("status"),
            )
        }

        @Test
        fun `a stale version, a taken code and a missing permission are refused`() {
            val tenant = registry()
            val id = create(tenant.maker, "E-1", "Mlima", "CO-1").expect(201).id()
            assertEquals(
                "member.employer_stale",
                decide(tenant.checker, id, "approve", 5).expect(409).text("code"),
            )
            assertEquals(
                "member.employer_code_taken",
                create(tenant.maker, "E-1", "Other", null).expect(409).text("code"),
            )
            // Two employers may share a check-off code.
            create(tenant.maker, "E-2", "Other", "CO-1").expect(201)

            val outsider = token(tenant.id, seedUser("employer-outsider"))
            create(outsider, "E-3", "No", null).expect(403)
            list(outsider).expect(403)
            read(outsider, id).expect(403)
            decide(outsider, id, "approve", 0).expect(403)

            val other = registry()
            read(other.maker, id).expect(404)
            decide(other.checker, id, "approve", 0).expect(404)
            assertEquals(2, list(tenant.maker).expect(200).required("items").size())
        }

        @Test
        fun `codes are canonical and blank or hidden text is refused`() {
            val tenant = registry()
            val created = create(tenant.maker, " e-1 ", "Mlima", "co 1").expect(201)
            assertEquals("E-1", created.text("code"))
            assertEquals("CO1", created.text("check_off_code"))
            assertEquals(
                "member.employer_code_taken",
                create(tenant.maker, "E-1", "Other", null).expect(409).text("code"),
            )
            assertEquals(
                "member.employer_value_invalid",
                create(tenant.maker, "E-2", "\u00A0", null).expect(422).text("code"),
            )
            assertEquals(
                "member.employer_reason_required",
                decide(tenant.checker, created.id(), "reject", 0, "\u00A0")
                    .expect(422)
                    .text("code"),
            )
        }

        @Test
        fun `the authority without the grant is refused, as is rejecting one's own proposal`() {
            val tenant = registry()
            val id = create(tenant.maker, "E-1", "Mlima", null).expect(201).id()
            val ungranted =
                token(
                    tenant.id,
                    seedUser("employer-ungranted"),
                    setOf(
                        MemberPermissions.EMPLOYER_VIEW,
                        MemberPermissions.EMPLOYER_MANAGE,
                        MemberPermissions.EMPLOYER_APPROVE,
                    ),
                )

            create(ungranted, "E-2", "No", null).expect(403)
            change(ungranted, id, 0, "No", null).expect(403)
            status(ungranted, id, "deactivate", 0).expect(403)
            decide(ungranted, id, "approve", 0).expect(403)
            decide(ungranted, id, "reject", 0, "No").expect(403)
            list(ungranted).expect(403)

            assertEquals(
                "member.employer_self_decision",
                decide(tenant.maker, id, "reject", 0, "No").expect(403).text("code"),
            )
        }

        @Test
        fun `the view at one branch reads the register and writes nothing`() {
            val tenant = registry()
            val id = approved(tenant, "E-1", "Mlima", "CO-1")
            val officer = seedUser("employer-officer")
            fixture.grantBranchPermissionsWithViews(
                tenant.id,
                branch(tenant.id),
                officer,
                MemberPermissions.EMPLOYER_VIEW,
            )
            val principal =
                token(
                    tenant.id,
                    officer,
                    setOf(MemberPermissions.EMPLOYER_VIEW, MemberPermissions.EMPLOYER_MANAGE),
                )

            assertEquals(1, list(principal).expect(200).required("items").size())
            read(principal, id).expect(200)
            create(principal, "E-2", "No", null).expect(403)
        }

        @Test
        fun `a new employment waits for a deactivation in flight and is then refused`() {
            val tenant = registry()
            val employer = approved(tenant, "E-1", "Mlima", "CO-1")
            val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            status(tenant.maker, employer, "deactivate", 1).expect(200)
            val body = employments(0, employment(employer, "A1", "01-01-2020"))
            val pool = Executors.newSingleThreadExecutor()
            try {
                val racing =
                    transaction.execute {
                        withRequestContext {
                            employers.approve(
                                EmployerTarget(
                                    MemberActor(tenant.checker.userId(), tenant.id),
                                    employer,
                                    2,
                                ),
                            )
                        }
                        val racing =
                            pool.submit(Callable { replace(tenant.maker, id, body).expect(422) })
                        // The employment is blocked on the employer's row, not merely slow.
                        await().atMost(Duration.ofSeconds(30)).until { lockWaits() > 0 }
                        racing
                    }!!
                assertEquals(
                    "member.employment_employer_unavailable",
                    racing.get(30, TimeUnit.SECONDS).text("code"),
                )
                assertEquals(0, rows(id).size)
            } finally {
                pool.shutdownNow()
            }
        }

        @Test
        fun `the proposer withdraws a change or a status proposal, leaving it as it was`() {
            val tenant = registry()
            val id = approved(tenant, "E-1", "Mlima", "CO-1")

            change(tenant.maker, id, 1, "Typo", "CO-9").expect(200)
            assertEquals(
                "member.employer_not_proposer",
                decide(tenant.checker, id, "withdraw", 2).expect(403).text("code"),
            )
            val changed = decide(tenant.maker, id, "withdraw", 2).expect(200)
            assertEquals("ACTIVE", changed.text("status"))
            assertEquals("Mlima", changed.text("name"))
            assertEquals("CO-1", changed.text("check_off_code"))
            assertTrue(changed.path("proposed_name").isNull)
            assertTrue(changed.path("proposed_check_off_code").isNull)
            assertTrue(changed.required("proposal_withdrawn").asBoolean())

            status(tenant.maker, id, "deactivate", 3).expect(200)
            val kept = decide(tenant.maker, id, "withdraw", 4).expect(200)
            assertEquals("ACTIVE", kept.text("status"))
            assertTrue(kept.path("proposed_status").isNull)

            status(tenant.maker, id, "deactivate", 5).expect(200)
            val deactivated = decide(tenant.checker, id, "approve", 6).expect(200)
            assertFalse(deactivated.required("proposal_withdrawn").asBoolean())
            status(tenant.maker, id, "reactivate", 7).expect(200)
            val inactive = decide(tenant.maker, id, "withdraw", 8).expect(200)
            assertEquals("INACTIVE", inactive.text("status"))
            assertTrue(inactive.path("proposed_status").isNull)

            assertEquals(
                "member.employer_not_pending",
                decide(tenant.maker, id, "withdraw", 9).expect(409).text("code"),
            )
            val rows = audits(tenant.id).filter { it.first == "employer.withdraw" }
            assertEquals(1, rows.count { it.second == "DENIED" })
            assertEquals(3, rows.count { it.second == "SUCCESS" })
        }

        @Test
        fun `the audit row of what ends a proposal names the proposal`() {
            val tenant = registry()
            val id = create(tenant.maker, "E-1", "Mlima", null).expect(201).id()
            decide(tenant.checker, id, "approve", 0).expect(200)
            change(tenant.maker, id, 1, "Changed", null).expect(200)
            decide(tenant.checker, id, "reject", 2, "No").expect(200)
            status(tenant.maker, id, "deactivate", 3).expect(200)
            decide(tenant.maker, id, "withdraw", 4).expect(200)

            assertEquals("REGISTRATION", proposalOf(tenant.id, "employer.approve"))
            assertEquals("CHANGE", proposalOf(tenant.id, "employer.reject"))
            assertEquals("DEACTIVATION", proposalOf(tenant.id, "employer.withdraw"))
        }

        @Test
        fun `a withdrawal and an approval of one version leave exactly one of them`() {
            val tenant = registry()
            val id = create(tenant.maker, "E-1", "Mlima", null).expect(201).id()
            val pool = Executors.newFixedThreadPool(2)
            try {
                val racing =
                    transaction.execute {
                        dsl
                            .selectFrom(EMPLOYER)
                            .where(EMPLOYER.ID.eq(id))
                            .forUpdate()
                            .fetch()

                        fun end(
                            principal: AppPrincipalAuthenticationToken,
                            verb: String,
                        ) = pool.submit(
                            Callable { decide(principal, id, verb, 0).andReturn().response },
                        )
                        val racing =
                            listOf(end(tenant.maker, "withdraw"), end(tenant.checker, "approve"))
                        // Both wait for the employer's row, so neither has read it yet.
                        await().atMost(Duration.ofSeconds(30)).until { lockWaits() == 2 }
                        racing
                    }
                val answers = racing.map { it.get(30, TimeUnit.SECONDS) }
                assertEquals(listOf(200, 409), answers.map { it.status }.sorted())
                assertTrue(
                    answers
                        .single { it.status == 409 }
                        .contentAsString
                        .contains("member.employer_stale"),
                )
                val ended =
                    audits(tenant.id).filter {
                        it.first == "employer.approve" || it.first == "employer.withdraw"
                    }
                assertEquals(listOf("SUCCESS"), ended.map { it.second })
            } finally {
                pool.shutdownNow()
            }
        }

        private fun proposalOf(
            organisation: UUID,
            action: String,
        ): String =
            apiJsonCodec.mapper
                .readTree(
                    dsl
                        .select(AUDIT_EVENT.METADATA_JSONB)
                        .from(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
                        .and(AUDIT_EVENT.ACTION.eq(action))
                        .fetchSingle()
                        .value1()!!
                        .data(),
                ).path("proposal")
                .asString()

        @Test
        fun `a withdrawn registration frees its code`() {
            val tenant = registry()
            val id = create(tenant.maker, "E-1", "Typo", null).expect(201).id()

            decide(tenant.checker, id, "withdraw", 0).expect(403)
            assertEquals(
                "member.employer_stale",
                decide(tenant.maker, id, "withdraw", 7).expect(409).text("code"),
            )
            val withdrawn = decide(tenant.maker, id, "withdraw", 0).expect(200)
            assertEquals("WITHDRAWN", withdrawn.text("status"))
            decide(tenant.checker, id, "approve", 1).expect(409)
            change(tenant.maker, id, 1, "Again", null).expect(409)

            create(tenant.maker, "E-1", "Mlima", null).expect(201)
        }

        @Test
        fun `everything awaiting a decision is listed in one request`() {
            val tenant = registry()
            val changing = approved(tenant, "E-1", "Changing", null)
            val leaving = approved(tenant, "E-2", "Leaving", null)
            val returning = approved(tenant, "E-3", "Returning", null)
            approved(tenant, "E-4", "Quiet", null)
            status(tenant.maker, returning, "deactivate", 1).expect(200)
            decide(tenant.checker, returning, "approve", 2).expect(200)
            change(tenant.maker, changing, 1, "Changed", null).expect(200)
            status(tenant.maker, leaving, "deactivate", 1).expect(200)
            status(tenant.maker, returning, "reactivate", 3).expect(200)
            create(tenant.maker, "E-5", "New", null).expect(201)
            val dropped = create(tenant.maker, "E-6", "Dropped", null).expect(201).id()
            decide(tenant.maker, dropped, "withdraw", 0).expect(200)

            assertEquals(
                listOf("E-1", "E-2", "E-3", "E-5"),
                codes(tenant.checker, "pending" to "true"),
            )
            assertEquals(listOf("E-4", "E-6"), codes(tenant.checker, "pending" to "false"))
            assertEquals(
                listOf("E-3"),
                codes(tenant.checker, "pending" to "true", "status" to "INACTIVE"),
            )
        }

        @Test
        fun `part of a name or code in any case finds an employer, with status and paging`() {
            val tenant = registry()
            approved(tenant, "TEA-1", "Mlima Estates", null)
            approved(tenant, "TEA-2", "Pwani Sisal", null)
            create(tenant.maker, "COF-3", "Mlima Coffee", null).expect(201)
            approved(tenant, "X-4", "100% Cotton_Co", null)

            assertEquals(listOf("COF-3", "TEA-1"), codes(tenant.maker, "q" to "mLiMa"))
            assertEquals(listOf("TEA-1", "TEA-2"), codes(tenant.maker, "q" to "tea-"))
            assertEquals(
                listOf("TEA-1"),
                codes(tenant.maker, "q" to "mlima", "status" to "ACTIVE"),
            )
            val second =
                list(tenant.maker, "q" to "mlima", "page" to "1", "size" to "1").expect(200)
            assertEquals("TEA-1", second.required("items").get(0).text("code"))
            assertEquals("2", second.required("page").text("total_items"))
            // LIKE wildcards are ordinary characters.
            assertEquals(listOf("X-4"), codes(tenant.maker, "q" to "%"))
            assertEquals(listOf("X-4"), codes(tenant.maker, "q" to "n_C"))
            assertEquals(emptyList(), codes(tenant.maker, "q" to "a_E"))
            assertEquals(4, codes(tenant.maker, "q" to "  ").size)
            listOf("a".repeat(201), "a\u0000b").forEach {
                assertEquals(
                    "member.employer_value_invalid",
                    list(tenant.maker, "q" to it).expect(422).text("code"),
                )
            }
        }

        private fun codes(
            principal: AppPrincipalAuthenticationToken,
            vararg query: Pair<String, String>,
        ): List<String> =
            list(principal, *query)
                .expect(200)
                .required("items")
                .values()
                .map { it.text("code") }

        private fun lockWaits(): Int =
            dsl
                .fetchSingle(
                    "SELECT count(*) FROM pg_catalog.pg_locks l " +
                        "JOIN pg_catalog.pg_stat_activity a ON a.pid = l.pid " +
                        "WHERE NOT l.granted AND a.datname = pg_catalog.current_database()",
                ).get(0, Int::class.java)

        private companion object {
            const val SWITCH = "require_maker_checker_for_employers"
        }
    }
