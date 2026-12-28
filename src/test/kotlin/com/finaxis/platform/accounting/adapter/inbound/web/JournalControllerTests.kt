package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.JournalActors
import com.finaxis.platform.accounting.application.ledger.JournalEntryView
import com.finaxis.platform.accounting.application.ledger.JournalLineView
import com.finaxis.platform.accounting.application.ledger.JournalQueryService
import com.finaxis.platform.accounting.application.ledger.JournalSearchCursor
import com.finaxis.platform.accounting.application.ledger.JournalSearchPage
import com.finaxis.platform.accounting.application.ledger.JournalSearchQuery
import com.finaxis.platform.accounting.application.ledger.PostedJournal
import com.finaxis.platform.accounting.application.ledger.PostingLineageService
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReceiptJournal
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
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
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

@WebMvcTest(controllers = [JournalController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AccountingWebTestConfiguration::class,
    JournalController::class,
)
@MockitoBean(types = [PostingLineageService::class])
class JournalControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var queries: JournalQueryService

        @MockitoBean
        private lateinit var posting: PostingService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()
        private val context = AccountingContext(organisationId, null, actorId)

        @BeforeEach
        fun installContext() {
            doReturn(context).whenever(contexts).require()
        }

        @Test
        fun `the search passes strict dates, filters and the cursor it formats`() {
            val last = view()
            doReturn(
                JournalSearchPage(
                    listOf(last),
                    JournalSearchCursor(DATE, last.id),
                    2,
                    mapOf(last.id to ACTORS),
                ),
            ).whenever(queries)
                .search(any())
            val branch = uuidV7()
            val period = uuidV7()
            val after = JournalSearchCursor(DATE.minusDays(1), uuidV7())

            mockMvc
                .get(ApiPaths.ACCOUNTING_JOURNALS) {
                    param("from", "01-01-2027")
                    param("to", "31-01-2027")
                    param("branch_id", branch.toString())
                    param("fiscal_period_id", period.toString())
                    param("entry_type", "CLOSING")
                    param("cursor", "${after.postingDate}.${after.id}")
                    param("size", "2")
                    with(authentication(token("journal.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].id") { value(last.id.toString()) }
                    jsonPath("$.items[0].entry_number") { value("7") }
                    jsonPath("$.items[0].total_functional_amount") { value("1000.100000") }
                    jsonPath("$.items[0].posting_date") { value("15-01-2027") }
                    jsonPath("$.items[0].posted_by.display_name") { value("Poster") }
                    jsonPath("$.items[0].prepared_by.display_name") { value("Preparer") }
                    jsonPath("$.items[0].submitted_by") { value(null) }
                    jsonPath("$.items[0].lines") { doesNotExist() }
                    jsonPath("$.next_cursor") { value("$DATE.${last.id}") }
                    jsonPath("$.page_size") { value(2) }
                }

            val query = argumentCaptor<JournalSearchQuery>()
            verify(queries).search(query.capture())
            assertEquals(
                JournalSearchQuery(
                    organisationId,
                    actorId,
                    LocalDate.of(2027, 1, 1),
                    LocalDate.of(2027, 1, 31),
                    branch,
                    period,
                    JournalEntryType.CLOSING,
                    after,
                    2,
                ),
                query.firstValue,
            )
        }

        @Test
        fun `a missing, malformed or non-canonical parameter is a 400 and reaches no service`() {
            val ok = mapOf("from" to "01-01-2027", "to" to "31-01-2027")
            listOf(
                ok - "to",
                ok - "from",
                ok + ("from" to "31-02-2027"),
                ok + ("from" to "2027-01-01"),
                ok + ("to" to "1-2-2027"),
                ok + ("size" to "x"),
                ok + ("cursor" to "nonsense"),
                ok + ("cursor" to "2027-01-01.not-a-uuid"),
                ok + ("cursor" to "2027-01-01.1-1-1-1-1"),
                ok + ("branch_id" to "nope"),
                ok + ("entry_type" to "nope"),
            ).forEach { params ->
                mockMvc
                    .get(ApiPaths.ACCOUNTING_JOURNALS) {
                        params.forEach { (name, value) -> param(name, value) }
                        with(authentication(token("journal.view")))
                    }.andExpect { status { isBadRequest() } }
            }
            verify(queries, never()).search(any())
        }

        @Test
        fun `the search has no cursor on its last page`() {
            doReturn(JournalSearchPage(emptyList(), null, 25)).whenever(queries).search(any())

            mockMvc
                .get(ApiPaths.ACCOUNTING_JOURNALS) {
                    param("from", "01-01-2027")
                    param("to", "31-01-2027")
                    with(authentication(token("journal.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.next_cursor") { value(null) }
                }
        }

        @Test
        fun `a journal reads with plain-string money and none of the ledger's internals`() {
            val journal = posted()
            doReturn(journal).whenever(queries).get(organisationId, journal.header.id, actorId)
            doReturn(journal).whenever(queries).getByNumber(organisationId, 7L, actorId)

            listOf(journal.header.id.toString(), "by-number/7").forEach { path ->
                val body =
                    mockMvc
                        .get("${ApiPaths.ACCOUNTING_JOURNALS}/$path") {
                            with(authentication(token("journal.view")))
                        }.andExpect {
                            status { isOk() }
                            jsonPath("$.entry_number") { value("7") }
                            jsonPath("$.lines[0].amount") { value("1000.10") }
                            jsonPath("$.lines[0].account_code") { value("1000") }
                            jsonPath("$.lines[0].account_name") { value("Cash") }
                            jsonPath("$.lines[0].functional_amount") { value("1000.100000") }
                            jsonPath("$.lines[0].functional_per_unit_rate") { value("1") }
                            jsonPath("$.lines[1].side") { value("CREDIT") }
                            jsonPath("$.reversed_by_journal_entry_id") {
                                value(journal.reversedByJournalEntryId.toString())
                            }
                        }.andReturn()
                        .response.contentAsString
                assertEquals(false, body.contains("fingerprint"))
            }
        }

        @Test
        fun `an unknown journal and a refused read are the services' own 404 and 403`() {
            val id = uuidV7()
            doThrow(
                ResourceNotFoundException(
                    code = "accounting.journal_not_found",
                    safeDetail = "No such journal.",
                ),
            ).whenever(queries)
                .get(organisationId, id, actorId)
            doThrow(MissingPermissionException("journal.view"))
                .whenever(queries)
                .getByNumber(organisationId, 9L, actorId)

            mockMvc
                .get("${ApiPaths.ACCOUNTING_JOURNALS}/$id") {
                    with(authentication(token("journal.view")))
                }.andExpect { status { isNotFound() } }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_JOURNALS}/by-number/9") {
                    with(authentication(token("journal.view")))
                }.andExpect { status { isForbidden() } }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_JOURNALS}/by-number/abc") {
                    with(authentication(token("journal.view")))
                }.andExpect { status { isBadRequest() } }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_JOURNALS}/not-a-uuid") {
                    with(authentication(token("journal.view")))
                }.andExpect { status { isBadRequest() } }
        }

        @Test
        fun `a reversal is the caller's, with only a reason and an optional date from the body`() {
            val original = uuidV7()
            val reversal = posted(reverses = original)
            doReturn(receipt(reversal.header.id, replayed = false))
                .whenever(posting)
                .reverseInTransaction(any())
            doReturn(reversal).whenever(queries).get(organisationId, reversal.header.id, actorId)

            mockMvc
                .post("${ApiPaths.ACCOUNTING_JOURNALS}/$original/reversal") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"reason":"Mis-keyed","posting_date":"20-01-2027"}"""
                    with(authentication(token("journal.reverse")))
                }.andExpect {
                    status { isCreated() }
                    header {
                        string(
                            "Location",
                            "${ApiPaths.ACCOUNTING_JOURNALS}/${reversal.header.id}",
                        )
                    }
                    jsonPath("$.replayed") { value(false) }
                    jsonPath("$.reversed_journal_entry_id") { value(original.toString()) }
                    jsonPath("$.reversal.id") { value(reversal.header.id.toString()) }
                }

            val command = argumentCaptor<ReversePostingCommand>()
            verify(posting).reverseInTransaction(command.capture())
            assertEquals(context, command.firstValue.context)
            assertEquals(original, command.firstValue.originalJournalEntryId)
            assertEquals("Mis-keyed", command.firstValue.reason)
            assertEquals(LocalDate.of(2027, 1, 20), command.firstValue.dates.postingDate)
        }

        @Test
        fun `a reversal read without its link is a defect, never the named journal as primary`() {
            val named = uuidV7()
            val reversal = posted()
            doReturn(receipt(reversal.header.id, replayed = false))
                .whenever(posting)
                .reverseInTransaction(any())
            doReturn(reversal).whenever(queries).get(organisationId, reversal.header.id, actorId)

            // The primary is the link the reversal carries; a missing one is a defect that fails
            // the request, never a 201 that names the journal the caller asked to reverse.
            mockMvc
                .post("${ApiPaths.ACCOUNTING_JOURNALS}/$named/reversal") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"reason":"Mis-keyed"}"""
                    with(authentication(token("journal.reverse")))
                }.andExpect {
                    status { is5xxServerError() }
                }
        }

        @Test
        fun `a body without a reason reaches the service blank so the refusal is audited there`() {
            doThrow(
                ResourceNotFoundException(
                    code = "accounting.journal_not_found",
                    safeDetail = "No such journal.",
                ),
            ).whenever(posting)
                .reverseInTransaction(any())

            mockMvc
                .post("${ApiPaths.ACCOUNTING_JOURNALS}/${uuidV7()}/reversal") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    with(authentication(token("journal.reverse")))
                }.andExpect { status { isNotFound() } }

            val command = argumentCaptor<ReversePostingCommand>()
            verify(posting).reverseInTransaction(command.capture())
            assertEquals("", command.firstValue.reason)
            assertNull(command.firstValue.dates.postingDate)
        }

        @Test
        fun `a reversal body naming an identity, a tolerance or an unknown field is a 400`() {
            listOf("actor_id", "organisation_id", "requested_by", "tolerance", "decided_by")
                .forEach { field ->
                    mockMvc
                        .post("${ApiPaths.ACCOUNTING_JOURNALS}/${uuidV7()}/reversal") {
                            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                            contentType = MediaType.APPLICATION_JSON
                            content = """{"reason":"x","$field":"${uuidV7()}"}"""
                            with(authentication(token("journal.reverse")))
                        }.andExpect { status { isBadRequest() } }
                }
            verify(posting, never()).reverseInTransaction(any())
        }

        @Test
        fun `reading needs no authority at the door but a reversal needs journal reverse`() {
            mockMvc
                .post("${ApiPaths.ACCOUNTING_JOURNALS}/${uuidV7()}/reversal") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"reason":"x"}"""
                    with(authentication(token("journal.view")))
                }.andExpect { status { isForbidden() } }
            verify(posting, never()).reverseInTransaction(any())

            doReturn(JournalSearchPage(emptyList(), null, 25)).whenever(queries).search(any())
            mockMvc
                .get(ApiPaths.ACCOUNTING_JOURNALS) {
                    param("from", "01-01-2027")
                    param("to", "31-01-2027")
                    with(authentication(token("nothing.at.all")))
                }.andExpect { status { isOk() } }
        }

        private fun token(authority: String) =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = actorId,
                    keycloakSubject = "user-$actorId",
                    organisationId = organisationId,
                    membershipId = uuidV7(),
                    email = "reader@acct.test",
                    fullName = "Reader",
                    permissions = setOf(authority),
                ),
            )

        private fun receipt(
            journalId: java.util.UUID,
            replayed: Boolean,
        ) = PostingReceipt(
            uuidV7(),
            journalId,
            "JE-8",
            DATE,
            Instant.EPOCH,
            2,
            replayed,
            listOf(ReceiptJournal(journalId, 8L, null)),
        )

        private fun view(reverses: java.util.UUID? = null) =
            JournalEntryView(
                id = uuidV7(),
                organisationId = organisationId,
                branchId = null,
                postingRequestId = uuidV7(),
                fiscalPeriodId = uuidV7(),
                entryNumber = 7,
                entryType = JournalEntryType.MANUAL,
                reversesJournalEntryId = reverses,
                postingDate = DATE,
                businessDate = DATE,
                currencyCode = "KES",
                functionalCurrencyCode = "KES",
                totalDebitFunctional = BigDecimal("1000.100000"),
                lineCount = 2,
                narrative = "Adjust",
                postedAt = Instant.EPOCH,
                postedBy = actorId,
            )

        private fun posted(reverses: java.util.UUID? = null): PostedJournal {
            val lines = listOf(line(1, PostingSide.DEBIT), line(2, PostingSide.CREDIT))
            return PostedJournal(
                header = view(reverses),
                lines = lines,
                reversedByJournalEntryId = uuidV7(),
                accountNames = lines.associate { it.accountId to GlAccountName("1000", "Cash") },
                actors = ACTORS,
                posting = listOf(view(reverses)),
                reversedOnlyBy = "shares",
            )
        }

        private fun line(
            number: Int,
            side: PostingSide,
        ) = JournalLineView(
            lineNumber = number,
            accountId = uuidV7(),
            side = side,
            amount = BigDecimal("1000.10"),
            currencyCode = "KES",
            functionalAmount = BigDecimal("1000.100000"),
            exchangeRate = BigDecimal.ONE,
            narrative = null,
            subledgerReference = null,
            sourceModule = "accounting",
        )

        private companion object {
            val DATE: LocalDate = LocalDate.of(2027, 1, 15)
            val ACTORS =
                JournalActors(
                    postedBy = ActorRef(uuidV7(), "Poster", member = true),
                    preparedBy = ActorRef(uuidV7(), "Preparer", member = true),
                    submittedBy = null,
                )
        }
    }
