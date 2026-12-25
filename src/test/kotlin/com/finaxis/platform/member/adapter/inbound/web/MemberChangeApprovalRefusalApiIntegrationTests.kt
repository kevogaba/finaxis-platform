package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import com.finaxis.platform.jooq.tables.references.MEMBER_REVISION
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.domain.MemberPermissions
import org.awaitility.Awaitility.await
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MockMvc
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WAIT_SECONDS = 20L

/** What an approval writes or refuses, leaving the member as it was when it refuses (#545c). */
class MemberChangeApprovalRefusalApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberChangeApprovalTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Test
        fun `an old value that no longer holds is refused, an unrelated write is not`() {
            val case = admittedMember()
            val change = propose(case, "preferred_language" to "sw")
            dsl
                .update(MEMBER)
                .set(MEMBER.PREFERRED_LANGUAGE, "sw")
                .where(MEMBER.ID.eq(case.member))
                .execute()

            assertEquals(
                "member.change_stale",
                approveChange(case.checker, case, change, 0).expect(409).text("code"),
            )

            dsl
                .update(MEMBER)
                .set(MEMBER.PREFERRED_LANGUAGE, "en")
                .set(MEMBER.ROW_VERSION, MEMBER.ROW_VERSION.plus(5))
                .where(MEMBER.ID.eq(case.member))
                .execute()
            approveChange(case.checker, case, change, 0).expect(200)
        }

        @Test
        fun `a file added after the change was read, or a decided change, is not approved`() {
            val case = admittedMember()
            val change = propose(case, "documents" to true)
            assertEquals(
                "member.change_empty",
                approveChange(case.checker, case, change, 0).expect(422).text("code"),
            )
            val first = upload(case, change, "SIGNED_FORM", 0)
            upload(case, change, "ID_SCAN", first.second)

            assertEquals(
                "member.change_stale",
                approveChange(case.checker, case, change, first.second).expect(409).text("code"),
            )
            send(
                case.maker,
                "${path(case)}/changes/$change/withdraw",
                json("row_version" to 2),
            ).expect(200)
            assertEquals(
                "member.change_not_pending",
                approveChange(case.checker, case, change, 3).expect(409).text("code"),
            )
        }

        @Test
        fun `an erased member's change cannot be approved`() {
            val case = admittedMember()
            val change = propose(case, "preferred_language" to "sw")
            retain(case.society.tenant, "5")
            val officer = officer(case.tenant)
            val approver = officer(case.tenant)
            val today = today(case.tenant)
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "EXITED")
                .set(MEMBER.EXITED_ON, today.minusYears(20))
                .where(MEMBER.ID.eq(case.member))
                .execute()
            val erasure =
                open(officer, case.member, "ERASURE", today, today.plusDays(10))
                    .expect(201)
                    .text("id")
            approve(approver, erasure, confirmationFor(erasure)).expect(200)

            val current =
                checkNotNull(
                    dsl.fetchValue(
                        MEMBER_REVISION.ROW_VERSION,
                        MEMBER_REVISION.ID.eq(UUID.fromString(change)),
                    ),
                )
            assertEquals(
                "member.erased",
                approveChange(case.checker, case, change, current).expect(409).text("code"),
            )
        }

        @Test
        fun `an approval that races an erasure waits for it and is refused`() {
            val case = admittedMember()
            val change = propose(case, "preferred_language" to "sw")
            retain(case.society.tenant, "5")
            val officer = officer(case.tenant)
            val approver = officer(case.tenant)
            val today = today(case.tenant)
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "EXITED")
                .set(MEMBER.EXITED_ON, today.minusYears(20))
                .where(MEMBER.ID.eq(case.member))
                .execute()
            val erasure =
                open(officer, case.member, "ERASURE", today, today.plusDays(10))
                    .expect(201)
                    .text("id")
            val pool = Executors.newFixedThreadPool(2)
            try {
                var erasing: Future<Int> = CompletableFuture()
                var approving: Future<Pair<Int, String>> = CompletableFuture()
                transactions.executeWithoutResult {
                    // Holds the erasure where it has the member and not yet the change.
                    dsl
                        .select(MEMBER_REVISION.ID)
                        .from(MEMBER_REVISION)
                        .where(MEMBER_REVISION.ID.eq(UUID.fromString(change)))
                        .forUpdate()
                        .fetch()
                    erasing =
                        pool.submit<Int> {
                            approve(approver, erasure, confirmationFor(erasure))
                                .andReturn()
                                .response.status
                        }
                    awaitLockWaiters(1, erasing)
                    approving =
                        pool.submit<Pair<Int, String>> {
                            val response =
                                approveChange(case.checker, case, change, 0).andReturn().response
                            response.status to response.contentAsString
                        }
                    awaitLockWaiters(2, approving)
                }

                assertEquals(200, erasing.get(WAIT_SECONDS, TimeUnit.SECONDS))
                val (status, body) = approving.get(WAIT_SECONDS, TimeUnit.SECONDS)
                assertEquals(409, status, body)
                assertTrue("member.change_stale" in body, body)
                assertEquals("en", member(case.member).preferredLanguage)
                assertEquals("PENDING", revisionStatus(change))
                assertEquals(0, audits(case.tenant, "member.change_approve"))
            } finally {
                pool.shutdownNow()
            }
        }

        /** Waits until [count] statements of this database wait for a lock. */
        private fun awaitLockWaiters(
            count: Int,
            latest: Future<*>,
        ) {
            await().atMost(Duration.ofSeconds(WAIT_SECONDS)).until {
                latest.isDone || lockWaiters() >= count
            }
            assertFalse(latest.isDone, "The act did not wait for the lock")
        }

        private fun lockWaiters(): Int =
            database.ownerDsl
                .fetch(
                    "SELECT 1 FROM pg_catalog.pg_stat_activity " +
                        "WHERE datname = pg_catalog.current_database() " +
                        "AND wait_event_type = 'Lock'",
                ).size

        @Test
        fun `an employment change ends the old row and writes the new one`() {
            val society = society()
            val registry = registry(society)
            val employer = approved(registry, "ACME", "Acme Ltd", null)
            val case =
                admittedMember(society) { member ->
                    replace(
                        society.maker,
                        member,
                        employments(version(member), employment(employer, "P-1", "01-01-2020")),
                    ).expect(200)
                }
            val old = checkNotNull(rows(case.member).single().id)
            val change =
                propose(
                    case,
                    "employments" to listOf(employment(employer, "P-2", "01-01-2022")),
                )

            approveChange(case.checker, case, change, 0).expect(200)

            val written = rows(case.member)
            assertEquals(2, written.size)
            assertNotNull(written.single { it.id == old }.endedAt)
            val current = written.single { it.id != old }
            assertNull(current.endedAt)
            assertEquals(LocalDate.of(2022, 1, 1), current.fromDate)
        }

        @Test
        fun `what a change removes must leave the member complete`() {
            val case = admittedMember()

            assertEquals(
                "member.identity_identifier_required",
                refused(case, "identifiers" to emptyList<Any>(), "SIGNED_FORM"),
            )
            assertEquals(
                "member.address_required",
                refused(case, "addresses" to emptyList<Any>()),
            )
            assertEquals(
                "member.next_of_kin_required",
                refused(case, "related_parties" to emptyList<Any>()),
            )
            // The request is checked against the real clock and the rule against the business
            // date, so the date is moved back to make a past birth date a minor's.
            businessDate(case, LocalDate.of(2030, 1, 1))
            assertEquals(
                "member.under_age",
                refused(case, "identity" to mapOf("person" to person("Zawadi", "01-06-2020"))),
            )
            businessDate(case, TODAY)
        }

        @Test
        fun `a payee change needs the signed request and nominees that total a hundred`() {
            val case = admittedMember()

            val halfNominee =
                listOf(
                    kin("Neema Kin"),
                    nominee("Juma Kin", "50.00"),
                )
            assertEquals(
                "member.document_required",
                refused(case, "related_parties" to halfNominee),
            )
            assertEquals(
                "member.allocation_incomplete",
                refused(case, "related_parties" to halfNominee, "SIGNED_FORM"),
            )
            assertEquals(
                0,
                dsl.fetchCount(
                    MEMBER_RELATED_PARTY,
                    MEMBER_RELATED_PARTY.MEMBER_ID
                        .eq(case.member)
                        .and(MEMBER_RELATED_PARTY.ENDED_AT.isNotNull),
                ),
            )

            val change =
                propose(
                    case,
                    "related_parties" to listOf(kin("Neema Kin"), nominee("Juma Kin", "100.00")),
                    "documents" to true,
                )
            val signed = upload(case, change, "SIGNED_FORM", 0)
            approveChange(case.checker, case, change, signed.second).expect(200)
            assertEquals(
                2,
                dsl.fetchCount(
                    MEMBER_RELATED_PARTY,
                    MEMBER_RELATED_PARTY.MEMBER_ID
                        .eq(case.member)
                        .and(MEMBER_RELATED_PARTY.ENDED_AT.isNull),
                ),
            )
        }

        @Test
        fun `a move needs the checker's permission at both branches`() {
            val case = admittedMember()
            val other = branch(case.tenant)
            val change = propose(case, "home_branch_id" to other)
            val scoped = seedUser("change-branch")
            fixture.grantBranchPermissionsWithViews(
                case.tenant,
                case.society.branch,
                scoped,
                MemberPermissions.CHANGE_APPROVE,
            )
            val token =
                token(
                    case.tenant,
                    scoped,
                    setOf(MemberPermissions.CHANGE_APPROVE, MemberPermissions.VIEW),
                )

            approveChange(token, case, change, 0).expect(403)
            assertEquals(case.society.branch, member(case.member).homeBranchId)

            fixture.grantBranchPermissionsWithViews(
                case.tenant,
                other,
                scoped,
                MemberPermissions.CHANGE_APPROVE,
            )
            approveChange(token, case, change, 0).expect(200)
            assertEquals(other, member(case.member).homeBranchId)
        }

        @Test
        fun `a payroll number another employment holds refuses the change`() {
            val society = society()
            val registry = registry(society)
            val employer = approved(registry, "ACME", "Acme Ltd", null)
            admittedMember(society, "19800101AA", "+255712000444") { holder ->
                replace(
                    society.maker,
                    holder,
                    employments(version(holder), employment(employer, "P-1", "01-01-2020")),
                ).expect(200)
            }
            val case = admittedMember(society)
            val change =
                propose(
                    case,
                    "employments" to listOf(employment(employer, "P-1", "01-01-2021")),
                )

            assertEquals(
                "member.payroll_number_duplicate",
                approveChange(case.checker, case, change, 0).expect(409).text("code"),
            )
            assertEquals("PENDING", revisionStatus(change))
            assertEquals(1, denied(case, "member.change_approve"))
            assertEquals(0, rows(case.member).size)
        }
    }
