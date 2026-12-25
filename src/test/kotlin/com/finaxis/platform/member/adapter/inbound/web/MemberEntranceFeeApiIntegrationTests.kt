package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.application.MemberActCommand
import com.finaxis.platform.member.application.MemberAdmissionService
import com.finaxis.platform.member.application.privacy.MemberConsentService
import com.finaxis.platform.member.application.privacy.RecordConsentCommand
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.ConsentMethod
import org.jooq.DSLContext
import org.jooq.TableField
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The entrance fee posted at admission (#544): the journal, what refuses it, that it commits or
 * rolls back with the admission, the fee read, and what may change while an admission waits.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberEntranceFeeApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberEntranceFeeTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Autowired private lateinit var admissions: MemberAdmissionService

        @Autowired private lateinit var consentService: MemberConsentService

        @Autowired private lateinit var transactionManager: PlatformTransactionManager

        @Test
        fun `admission posts the fee to the home branch and the read shows the journal`() {
            val society = society(fee = "500")
            val books = books(society)
            val member = approvedWithProof(society)
            val due = fee(society, member)
            assertEquals("DUE", due.text("state"))
            assertEquals("500", due.text("amount"))
            assertEquals("TZS", due.text("currency_code"))
            assertTrue(due.required("payment_reference_recorded").asBoolean())
            assertEquals(listOf("member.admission_branch_not_selected"), problems(due))

            act(inBranch(society), member, "admit").expect(200)

            val number = checkNotNull(member(member).memberNumber)
            val entry =
                dsl
                    .selectFrom(JOURNAL_ENTRY)
                    .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(society.tenant.id))
                    .fetchSingle()
            assertEquals(society.branch, entry.branchId)
            assertEquals(TODAY, entry.postingDate)
            val lines =
                dsl
                    .selectFrom(JOURNAL_LINE)
                    .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(entry.id))
                    .orderBy(JOURNAL_LINE.LINE_NUMBER)
                    .fetch { Triple(it.direction, it.glAccountId, it.functionalAmount?.toInt()) }
            assertEquals(
                listOf(Triple("DEBIT", books.cash, 500), Triple("CREDIT", books.income, 500)),
                lines,
            )
            val request =
                dsl
                    .selectFrom(POSTING_REQUEST)
                    .where(POSTING_REQUEST.ORGANISATION_ID.eq(society.tenant.id))
                    .fetchSingle()
            assertEquals("member", request.sourceModule)
            assertEquals(member, request.sourceEntityId)
            assertEquals(books.mappingSet, request.glAccountMappingSetId)
            // The number only: no name and no payment reference in a permanent record.
            assertEquals("Entrance fee $number", request.narrative)
            val log = admitLog(member)
            assertTrue(books.mappingSet.toString() in log && entry.id.toString() in log, log)
            assertTrue("reusedPaymentReferenceCount" !in admitAudit(society))

            val posted = fee(society, member)
            assertEquals("POSTED", posted.text("state"))
            assertEquals("500", posted.text("amount"))
            assertEquals(entry.id.toString(), posted.required("journal").text("id"))
            assertEquals(emptyList(), problems(posted))
        }

        @Test
        fun `a repeated admission by its approver writes nothing and answers the same`() {
            val society = society(fee = "500")
            books(society)
            val member = approvedWithProof(society)
            val approver = inBranch(society)
            val attempt = Attempt(version(member))
            val first = act(approver, member, "admit", attempt = attempt).expect(200)

            val sameKey = act(approver, member, "admit", attempt = attempt).expect(200)
            val before = counts(society)
            val newKey =
                act(approver, member, "admit", attempt = Attempt(attempt.rowVersion)).expect(200)

            assertEquals(first, sameKey)
            assertEquals(first, newKey)
            assertEquals(before, counts(society))
            val other = holder(society, "other-approver")
            assertEquals(
                "member.not_approved",
                act(other, member, "admit", attempt = Attempt(attempt.rowVersion))
                    .expect(409)
                    .text("code"),
            )
        }

        @Test
        fun `a duplicate admission moves the member, the number and the ledger once`() {
            val society = society(fee = "500")
            books(society)
            val member = approvedWithProof(society)
            val command = command(society, member)

            fixtureFor(society, member).assertDuplicateAppliesOnce(effects()) {
                asOfficer(society) { serializable().execute { receipt(command) } }
            }
        }

        @Test
        fun `a failure after the posting leaves no number, journal or message`() {
            val society = society(fee = "500")
            books(society)
            val member = approvedWithProof(society)
            val command = command(society, member)

            val failure =
                asOfficer(society) {
                    fixtureFor(society, member)
                        .assertRollsBackAtomically(IllegalStateException::class) {
                            admissions.admit(command)
                            error("injected")
                        }
                }

            assertEquals("injected", failure.message)
            assertEquals("APPROVED", status(member))
            // And nothing was spent: the same admission then takes the first of each.
            act(inBranch(society), member, "admit").expect(200)
            assertEquals(2L, nextNumber(society))
        }

        @Test
        fun `a fee of zero reaches no accounting table and needs no branch`() {
            val society = society()
            val member = approved(society)

            act(society.approver, member, "admit").expect(200)

            assertEquals(0, rows(society, JOURNAL_ENTRY.ORGANISATION_ID))
            assertEquals(0, rows(society, POSTING_REQUEST.ORGANISATION_ID))
            assertTrue("mappingSetId" !in admitLog(member))
            val read = fee(society, member)
            assertEquals("NONE", read.text("state"))
            assertEquals("0", read.text("amount"))
        }

        @Test
        fun `what stops the fee leaves the member approved and the number unused`() {
            val society = society(fee = "500")
            val member = approvedWithProof(society)
            val approver = inBranch(society)

            // No posting rule yet.
            val noRule = act(approver, member, "admit").expect(409).text("code")
            assertTrue(noRule.startsWith("accounting."), noRule)
            assertNothingSpent(society, member)

            val books = books(society, chooseMappingSet = false)
            val noSet = act(approver, member, "admit").expect(422).text("code")
            assertTrue(noSet.startsWith("accounting."), noSet)
            assertNothingSpent(society, member)
            chooseMappingSet(society, books.mappingSet)

            val proof = proofReference(member, null)
            assertEquals(
                "member.payment_reference_missing",
                act(approver, member, "admit").expect(409).text("code"),
            )
            assertNothingSpent(society, member)
            assertEquals(false, fee(society, member).recorded())
            proofReference(member, proof)

            currency(society, "KES")
            assertEquals(
                "member.admission_fee_currency",
                act(approver, member, "admit").expect(409).text("code"),
            )
            assertNothingSpent(society, member)
            currency(society, "TZS")

            period(society, "CLOSED")
            val closed = act(approver, member, "admit").expect(409).text("code")
            assertTrue(closed.startsWith("accounting."), closed)
            assertNothingSpent(society, member)
            period(society, "OPEN")

            act(approver, member, "admit").expect(200)
            assertEquals(2L, nextNumber(society))
        }

        @Test
        fun `a reused payment reference warns, is recorded and names nobody`() {
            val society = society(fee = "500")
            books(society)
            val first = approvedWithProof(society)
            val second =
                approvedWithProof(society, "19900131CD", "+255712000222", "  mpesa-1 ")

            val read = fee(society, second)

            assertEquals(
                listOf("PAYMENT_REFERENCE_ALREADY_USED"),
                read.required("warnings").toList().map { it.asString() },
            )
            assertEquals(1, read.required("other_members_with_reference").asInt())
            assertTrue(first.toString() !in read.toString())
            act(inBranch(society), second, "admit").expect(200)
            val audit = admitAudit(society)
            assertTrue(""""reusedPaymentReferenceCount": 1""" in audit, audit)
            assertTrue("mpesa" !in audit.lowercase() && first.toString() !in audit, audit)
        }

        @Test
        fun `fee admissions at once take consecutive numbers and journals`() {
            val society = society(fee = "500")
            books(society)
            val first = approvedWithProof(society)
            val second =
                approvedWithProof(society, "19900131CD", "+255712000222", "MPESA-2")
            val approver = inBranch(society)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            val statuses =
                try {
                    val futures =
                        listOf(first, second).map { member ->
                            val attempt = Attempt(version(member))
                            pool.submit(
                                Callable {
                                    start.await()
                                    act(approver, member, "admit", attempt = attempt)
                                        .andReturn()
                                        .response.status
                                },
                            )
                        }
                    start.countDown()
                    futures.map { it.get(WAIT, TimeUnit.SECONDS) }
                } finally {
                    pool.shutdownNow()
                }

            assertEquals(listOf(200, 200), statuses)
            assertEquals(3L, nextNumber(society))
            val entries =
                dsl
                    .select(JOURNAL_ENTRY.ENTRY_NUMBER)
                    .from(JOURNAL_ENTRY)
                    .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(society.tenant.id))
                    .orderBy(JOURNAL_ENTRY.ENTRY_NUMBER)
                    .fetch { checkNotNull(it.value1()) }
            assertEquals(listOf(entries.first(), entries.first() + 1), entries)
        }

        @Test
        fun `the fee stays the submitted one when the by-laws change afterwards`() {
            val society = society(fee = "500")
            books(society)
            val member = approvedWithProof(society)
            inForce(
                society.tenant.id,
                society.rules.currency,
                "700",
                listOf("INDIVIDUAL"),
                TODAY.plusDays(1),
            )
            dateOnly(society.tenant.id, TODAY.plusDays(1))

            assertEquals("500", fee(society, member).text("amount"))
            act(inBranch(society), member, "admit").expect(200)

            assertEquals(
                500,
                dsl
                    .select(JOURNAL_LINE.FUNCTIONAL_AMOUNT)
                    .from(JOURNAL_LINE)
                    .where(JOURNAL_LINE.ORGANISATION_ID.eq(society.tenant.id))
                    .and(JOURNAL_LINE.DIRECTION.eq("DEBIT"))
                    .fetchSingle()
                    .value1()
                    ?.toInt(),
            )
        }

        @Test
        fun `the fee of a draft is that in force, and only a viewer of its branch reads it`() {
            val society = society(fee = "500")
            val member = draft(society)

            val read = fee(society, member)

            assertEquals("DUE", read.text("state"))
            assertEquals(
                listOf("member.payment_reference_missing", "member.admission_branch_not_selected"),
                problems(read),
            )
            assertNull(read.get("journal")?.takeIf { !it.isNull })
            val elsewhere = seedUser("member-elsewhere")
            fixture.grantBranchPermissionsWithViews(
                society.tenant.id,
                branch(society.tenant.id),
                elsewhere,
                "member.view",
            )
            val remote = token(society.tenant.id, elsewhere, setOf("member.view"))
            get(remote, path(member)).expect(403)
            get(remote, path(uuidV7())).expect(403)
            get(society.officer, path(uuidV7())).expect(404)
        }

        @Test
        fun `a consent withdrawn while the admission waits for the member is seen`() {
            val society = society()
            val member = approved(society)
            val command =
                RecordConsentCommand(
                    actor = MemberActor(society.officer.principal.userId, society.tenant.id),
                    memberId = member,
                    purpose = ConsentPurpose.PROCESSING,
                    channel = null,
                    granted = false,
                    method = ConsentMethod.IN_PERSON,
                    wordingVersion = "v1.2",
                )

            val answer =
                admitWhileHeld(society, member) {
                    withRequestContext {
                        TenantDataScope.within(society.tenant.id) {
                            consentService.record(command)
                        }
                    }
                }

            assertEquals(422 to "member.consent_required", answer)
            assertEquals("APPROVED", status(member))
            assertEquals(1L, nextNumber(society))
        }

        @Test
        fun `a branch suspended while the admission waits for it is seen`() {
            val society = society()
            val member = approved(society)

            val answer =
                admitWhileHeld(society, member) {
                    dsl
                        .update(BRANCH)
                        .set(BRANCH.STATUS, "SUSPENDED")
                        .where(BRANCH.ID.eq(society.branch))
                        .execute()
                }

            assertEquals(422 to "member.home_branch_not_active", answer)
            assertEquals("APPROVED", status(member))
        }

        /**
         * Runs [change] in a transaction, starts the admission, commits once the admission waits
         * on a lock, and answers the admission's status and code.
         */
        private fun admitWhileHeld(
            society: Society,
            member: UUID,
            change: () -> Unit,
        ): Pair<Int, String> {
            val attempt = Attempt(version(member))
            val pool = Executors.newSingleThreadExecutor()
            return try {
                lateinit var admission: Future<Pair<Int, String>>
                transactions.executeWithoutResult {
                    change()
                    admission =
                        pool.submit(
                            Callable {
                                val answer =
                                    act(society.approver, member, "admit", attempt = attempt)
                                        .andReturn()
                                        .response
                                val code =
                                    answer.contentAsString
                                        .substringAfter(""""code":"""")
                                        .substringBefore('"')
                                answer.status to code
                            },
                        )
                    awaitBlockedOrDone(admission)
                }
                admission.get(WAIT, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
            }
        }

        private fun awaitBlockedOrDone(admission: Future<*>) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT)
            while (!admission.isDone && System.nanoTime() < deadline) {
                val waiting =
                    database.ownerDsl
                        .fetchValue(
                            "SELECT count(*) FROM pg_catalog.pg_stat_activity " +
                                "WHERE datname = pg_catalog.current_database() " +
                                "AND wait_event_type = 'Lock'",
                        ).toString()
                        .toInt()
                if (waiting > 0) return
                Thread.onSpinWait()
            }
        }

        /** The society's approver, working in the member's home branch. */
        private fun inBranch(society: Society): AppPrincipalAuthenticationToken =
            AppPrincipalAuthenticationToken(
                society.approver.principal.copy(branchId = society.branch),
            )

        private fun holder(
            society: Society,
            label: String,
        ): AppPrincipalAuthenticationToken {
            val user = seedUser(label)
            fixture.grantTenantPermissionsWithViews(society.tenant.id, user, "member.approve")
            val other = token(society.tenant.id, user, setOf("member.approve", "member.view"))
            return AppPrincipalAuthenticationToken(
                other.principal.copy(branchId = society.branch),
            )
        }

        private fun command(
            society: Society,
            member: UUID,
        ) = MemberActCommand(
            MemberActor(society.approver.principal.userId, society.tenant.id),
            member,
            version(member),
        )

        /** Runs [block] as a request of the approver in the home branch would. */
        private fun <T> asOfficer(
            society: Society,
            block: () -> T,
        ): T =
            RequestContexts.with(
                RequestContext(
                    tenant = TenantContext(society.tenant.id),
                    branch = BranchContext(society.branch),
                    actor = ActorContext(society.approver.principal.userId, null, null, null),
                ),
            ) { withRequestContext { TenantDataScope.within(society.tenant.id) { block() } } }

        private fun serializable() =
            TransactionTemplate(transactionManager).also {
                it.isolationLevel = TransactionDefinition.ISOLATION_SERIALIZABLE
            }

        /** The admission's posting receipt, in the shape the atomicity fixture compares. */
        private fun receipt(command: MemberActCommand): PostingReceipt {
            val fee = checkNotNull(admissions.admit(command).receipt)
            return PostingReceipt(
                postingRequestId = fee.postingRequestId,
                journalEntryId = fee.journalEntryId,
                journalReference = fee.journalReference,
                businessDate = TODAY,
                postedAt = Instant.EPOCH,
                lineCount = 2,
                replayed = fee.replayed,
                journals = emptyList(),
            )
        }

        private fun fixtureFor(
            society: Society,
            member: UUID,
        ): FinancialTransactionAtomicityFixture {
            val organisation = society.tenant.id
            return FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    AtomicityProbe("admitted member") {
                        it
                            .fetchCount(
                                MEMBER,
                                MEMBER.ID.eq(member).and(MEMBER.MEMBER_NUMBER.isNotNull),
                            ).toLong()
                    },
                    AtomicityProbe("member number counter") {
                        it
                            .select(REFERENCE_SEQUENCE.NEXT_VALUE)
                            .from(REFERENCE_SEQUENCE)
                            .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(organisation))
                            .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq("SACCO_MEMBER"))
                            .fetchSingle()
                            .value1()!!
                    },
                    AtomicityProbe("admit transition") {
                        it
                            .fetchCount(
                                MEMBER_TRANSITION_LOG,
                                MEMBER_TRANSITION_LOG.ENTITY_ID
                                    .eq(member)
                                    .and(MEMBER_TRANSITION_LOG.TRANSITION_NAME.eq("ADMIT")),
                            ).toLong()
                    },
                    AtomicityProbe("admit audit") {
                        it
                            .fetchCount(
                                AUDIT_EVENT,
                                AUDIT_EVENT.ORGANISATION_ID
                                    .eq(organisation)
                                    .and(AUDIT_EVENT.ACTION.eq("member.admit")),
                            ).toLong()
                    },
                    AtomicityProbe("admitted message") {
                        it
                            .fetch(
                                "SELECT 1 FROM notification_dispatch " +
                                    "WHERE recipient_id = ? AND event_code = 'member.admitted'",
                                member,
                            ).size
                            .toLong()
                    },
                    FoundationAtomicityProbes.postingRequestRows(organisation),
                    FoundationAtomicityProbes.journalEntryRows(organisation),
                    FoundationAtomicityProbes.journalLineRows(organisation),
                    FoundationAtomicityProbes.journalSequenceValue(organisation),
                ),
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )
        }

        /** What one admission with a fee adds; a message per channel the member can be sent. */
        private fun effects(): Map<String, Long> =
            mapOf(
                "admitted member" to 1L,
                "member number counter" to 1L,
                "admit transition" to 1L,
                "admit audit" to 1L,
                "admitted message" to 2L,
                FoundationAtomicityProbes.postingRequestRows(uuidV7()).name to 1L,
                FoundationAtomicityProbes.journalEntryRows(uuidV7()).name to 1L,
                FoundationAtomicityProbes.journalLineRows(uuidV7()).name to 2L,
                FoundationAtomicityProbes.journalSequenceValue(uuidV7()).name to 1L,
            )

        private fun counts(society: Society): List<Any> =
            listOf(
                nextNumber(society),
                rows(society, JOURNAL_ENTRY.ORGANISATION_ID),
                rows(society, POSTING_REQUEST.ORGANISATION_ID),
                audits(society.tenant.id, "member.admit"),
            )

        private fun rows(
            society: Society,
            organisation: TableField<*, UUID?>,
        ): Int =
            dsl.fetchCount(checkNotNull(organisation.table), organisation.eq(society.tenant.id))

        private fun assertNothingSpent(
            society: Society,
            member: UUID,
        ) {
            assertEquals("APPROVED", status(member))
            assertNull(member(member).memberNumber)
            assertEquals(1L, nextNumber(society))
            assertEquals(0, rows(society, JOURNAL_ENTRY.ORGANISATION_ID))
            assertEquals(0, rows(society, POSTING_REQUEST.ORGANISATION_ID))
        }

        private fun path(member: UUID) = "${ApiPaths.MEMBERS}/$member/admission-fee"

        private fun fee(
            society: Society,
            member: UUID,
        ): JsonNode = read(society.officer, "$member/admission-fee")

        private fun problems(fee: JsonNode): List<String> =
            fee.required("problems").toList().map { it.asString() }

        private fun JsonNode.recorded(): Boolean =
            required("payment_reference_recorded").asBoolean()

        private fun admitLog(member: UUID): String =
            checkNotNull(
                dsl
                    .select(MEMBER_TRANSITION_LOG.METADATA_JSONB)
                    .from(MEMBER_TRANSITION_LOG)
                    .where(MEMBER_TRANSITION_LOG.ENTITY_ID.eq(member))
                    .and(MEMBER_TRANSITION_LOG.TRANSITION_NAME.eq("ADMIT"))
                    .fetchSingle()
                    .value1(),
            ).data()

        private fun admitAudit(society: Society): String =
            assertNotNull(
                dsl
                    .select(AUDIT_EVENT.METADATA_JSONB)
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("member.admit"))
                    .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
                    .fetchSingle()
                    .value1(),
            ).data()
    }
