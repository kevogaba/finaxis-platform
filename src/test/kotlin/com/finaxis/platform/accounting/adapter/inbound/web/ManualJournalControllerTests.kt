package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.ExpectedRefusal
import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.RecordActors
import com.finaxis.platform.accounting.application.manual.CreateManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ListManualJournalRevisionsQuery
import com.finaxis.platform.accounting.application.manual.ListManualJournalsQuery
import com.finaxis.platform.accounting.application.manual.ManualJournalApproval
import com.finaxis.platform.accounting.application.manual.ManualJournalDetail
import com.finaxis.platform.accounting.application.manual.ManualJournalDraftPatchService
import com.finaxis.platform.accounting.application.manual.ManualJournalFilter
import com.finaxis.platform.accounting.application.manual.ManualJournalPage
import com.finaxis.platform.accounting.application.manual.ManualJournalPreview
import com.finaxis.platform.accounting.application.manual.ManualJournalPreviewLine
import com.finaxis.platform.accounting.application.manual.ManualJournalPreviewService
import com.finaxis.platform.accounting.application.manual.ManualJournalQueryService
import com.finaxis.platform.accounting.application.manual.ManualJournalRevision
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.manual.PatchManualJournalCommand
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.ReceiptJournal
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.ManualJournal
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.ActorRef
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
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

@WebMvcTest(controllers = [ManualJournalController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AccountingWebTestConfiguration::class,
    ManualJournalController::class,
)
@Suppress("TooManyFunctions", "LargeClass")
class ManualJournalControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var journals: ManualJournalService

        @MockitoBean
        private lateinit var queries: ManualJournalQueryService

        @MockitoBean
        private lateinit var previews: ManualJournalPreviewService

        @MockitoBean
        private lateinit var drafts: ManualJournalDraftPatchService

        @MockitoBean
        private lateinit var actors: RecordActorQueryService

        private val json = JsonMapper.builder().build()
        private val organisationId = uuidV7()
        private val actorId = uuidV7()
        private val context = AccountingContext(organisationId, null, actorId)

        @BeforeEach
        fun installContext() {
            doReturn(context).whenever(contexts).require()
        }

        @Test
        fun `the list is a keyset page of summaries without lines and passes its bounds`() {
            val first = journal(ManualJournalStatus.POSTED, entry = uuidV7())
            val next = uuidV7()
            doReturn(ManualJournalPage(listOf(first), next, 5))
                .whenever(queries)
                .list(any())
            val maker = ActorRef(uuidV7(), "Maker", member = true)
            doReturn(mapOf(first.id to RecordActors(maker, maker, null)))
                .whenever(actors)
                .ofManualJournals(organisationId, actorId, listOf(first.id))
            val before = uuidV7()
            val branch = uuidV7()

            mockMvc
                .get(ApiPaths.ACCOUNTING_MANUAL_JOURNALS) {
                    param("cursor", before.toString())
                    param("size", "5")
                    param("status", "POSTED")
                    param("branch_id", branch.toString())
                    param("q", "rent")
                    with(authentication(token("journal.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].id") { value(first.id.toString()) }
                    jsonPath("$.items[0].status") { value("POSTED") }
                    jsonPath("$.items[0].external_reference") { value("INV-1") }
                    jsonPath("$.items[0].created_by.id") { value(maker.id.toString()) }
                    jsonPath("$.items[0].submitted_by.display_name") { value("Maker") }
                    jsonPath("$.items[0].approved_by") { value(null) }
                    jsonPath("$.items[0].posting_date") { value("15-01-2027") }
                    jsonPath("$.items[0].journal_entry_id") {
                        value(first.journalEntryId.toString())
                    }
                    jsonPath("$.items[0].lines") { doesNotExist() }
                    jsonPath("$.next_cursor") { value(next.toString()) }
                    jsonPath("$.page_size") { value(5) }
                }

            val query = argumentCaptor<ListManualJournalsQuery>()
            verify(queries).list(query.capture())
            assertEquals(
                ListManualJournalsQuery(
                    organisationId,
                    actorId,
                    ManualJournalFilter(
                        status = ManualJournalStatus.POSTED,
                        branchId = branch,
                        search = "rent",
                    ),
                    before,
                    5,
                ),
                query.firstValue,
            )
        }

        @Test
        fun `a malformed cursor, status or size is a 400 invalid_parameter, never a 500`() {
            listOf(
                "size" to "x",
                "cursor" to "has space",
                "cursor" to "1-1-1-1-1",
                "status" to "SOMETHING",
            ).forEach { (name, value) ->
                mockMvc
                    .get(ApiPaths.ACCOUNTING_MANUAL_JOURNALS) {
                        param(name, value)
                        with(authentication(token("journal.view")))
                    }.andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("invalid_parameter") }
                    }
            }
            verify(queries, never()).list(any())
        }

        @Test
        fun `a journal is read with its lines as plain decimal strings through the gated read`() {
            val journal = journal(ManualJournalStatus.DRAFT)
            doReturn(detail(journal))
                .whenever(journals)
                .get(organisationId, journal.id, actorId)

            mockMvc
                .get("${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/${journal.id}") {
                    with(authentication(token("journal.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.status") { value("DRAFT") }
                    jsonPath("$.row_version") { value(3) }
                    jsonPath("$.lines.length()") { value(2) }
                    jsonPath("$.lines[0].line_number") { value(1) }
                    jsonPath("$.lines[0].side") { value("DEBIT") }
                    jsonPath("$.lines[0].amount") { value("1000.10") }
                    jsonPath("$.lines[0].account_code") { value("1000") }
                    jsonPath("$.lines[0].account_name") { value("Cash") }
                    jsonPath("$.lines[1].amount") { value("1000") }
                    jsonPath("$.lines[1].currency_code") { value("KES") }
                }
        }

        @Test
        fun `a preview names each account, marks the added line and lists what stops it`() {
            val id = uuidV7()
            val account = uuidV7()
            val leg =
                PostingLeg(
                    account,
                    PostingSide.CREDIT,
                    MonetaryAmount(BigDecimal("20.00"), "KES"),
                    functionalAmount = BigDecimal("20.00"),
                )
            doReturn(
                ManualJournalPreview(
                    functionalCurrencyCode = "KES",
                    lines = listOf(ManualJournalPreviewLine(3, leg, addedOnPosting = true)),
                    totalDebit = BigDecimal("1320.00"),
                    totalCredit = BigDecimal("1320.00"),
                    accountNames = mapOf(account to GlAccountName("4000", "Realised gain")),
                    problems = listOf(ExpectedRefusal("accounting.period_closed", "Closed.")),
                ),
            ).whenever(previews).preview(organisationId, id, actorId)

            mockMvc
                .get("${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id/preview") {
                    with(authentication(token("journal.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.functional_currency_code") { value("KES") }
                    jsonPath("$.total_debit_functional") { value("1320.00") }
                    jsonPath("$.lines[0].line_number") { value(3) }
                    jsonPath("$.lines[0].account_code") { value("4000") }
                    jsonPath("$.lines[0].account_name") { value("Realised gain") }
                    jsonPath("$.lines[0].functional_amount") { value("20.00") }
                    jsonPath("$.lines[0].added_on_posting") { value(true) }
                    jsonPath("$.problems[0].code") { value("accounting.period_closed") }
                }
        }

        @Test
        fun `revisions are an offset page of replaced versions in snake case`() {
            val id = uuidV7()
            val lines = lines()
            val revision =
                ManualJournalRevision(
                    organisationId,
                    id,
                    1,
                    0,
                    "Old",
                    null,
                    "Old narrative",
                    null,
                    null,
                    null,
                    LocalDate.of(2027, 1, 15),
                    lines,
                    actorId,
                    Instant.parse("2027-01-15T10:00:00Z"),
                    names(lines),
                )
            doReturn(HistoryPage(listOf(revision), 1, 10, 11L))
                .whenever(journals)
                .revisions(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id/revisions") {
                    param("page", "1")
                    param("size", "10")
                    with(authentication(token("journal.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].revision_number") { value(1) }
                    jsonPath("$.items[0].replaced_row_version") { value(0) }
                    jsonPath("$.items[0].title") { value("Old") }
                    jsonPath("$.items[0].posting_date") { value("15-01-2027") }
                    jsonPath("$.items[0].lines[0].amount") { value("1000.10") }
                    jsonPath("$.items[0].lines[0].account_code") { value("1000") }
                    jsonPath("$.items[0].amended_by") { value(actorId.toString()) }
                    jsonPath("$.page.total_items") { value(11) }
                }

            val query = argumentCaptor<ListManualJournalRevisionsQuery>()
            verify(journals).revisions(query.capture())
            assertEquals(
                ListManualJournalRevisionsQuery(organisationId, id, actorId, 1, 10),
                query.firstValue,
            )
        }

        @Test
        fun `a malformed id is a 400 invalid_parameter on every id route`() {
            listOf("nope", "nope/revisions", "nope/preview").forEach { suffix ->
                mockMvc
                    .get("${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$suffix") {
                        with(authentication(token("journal.view")))
                    }.andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("invalid_parameter") }
                    }
            }
            post(
                "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/nope/approve",
                "{}",
                "journal.approve",
            ).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("invalid_parameter") }
            }
        }

        @Test
        fun `create answers 201 with a Location, numbers lines by position and uses the context`() {
            val created = journal(ManualJournalStatus.DRAFT)
            doReturn(created).whenever(journals).create(any())
            doReturn(detail(created)).whenever(journals).get(organisationId, created.id, actorId)
            val debit = uuidV7()
            val credit = uuidV7()
            val branch = uuidV7()

            post(
                ApiPaths.ACCOUNTING_MANUAL_JOURNALS,
                """
                {"title":"Adjust","narrative":"Fix","external_reference":"INV-1",
                 "branch_id":"$branch","posting_date":"15-01-2027","lines":[
                  {"side":"DEBIT","account_id":"$debit","amount":"1000.10","currency_code":"KES"},
                  {"side":"CREDIT","account_id":"$credit","amount":"1000.10",
                   "currency_code":"KES","narrative":"Offset"}]}
                """.trimIndent(),
                "journal.create_manual",
            ).andExpect {
                status { isCreated() }
                header {
                    string("Location", "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/${created.id}")
                }
                jsonPath("$.status") { value("DRAFT") }
            }

            val command = argumentCaptor<CreateManualJournalCommand>()
            verify(journals).create(command.capture())
            with(command.firstValue) {
                assertEquals(context, this.context)
                assertEquals("Adjust", content.title)
                assertEquals("INV-1", content.externalReference)
                assertEquals(branch, content.branchId)
                assertEquals(LocalDate.of(2027, 1, 15), content.postingDate)
                assertNull(content.valueDate)
                assertEquals(listOf(1, 2), content.lines.map { it.lineNumber })
                assertEquals(BigDecimal("1000.10"), content.lines[0].amount)
                assertEquals(PostingSide.CREDIT, content.lines[1].side)
                assertEquals(credit, content.lines[1].accountId)
                assertEquals("Offset", content.lines[1].narrative)
            }
        }

        @Test
        fun `a malformed declared conversion is a 400 and never reaches the service`() {
            val account = uuidV7()

            fun lineWith(
                field: String,
                value: String,
            ) = """{"side":"DEBIT","account_id":"$account","amount":"1.00",""" +
                """"currency_code":"USD","$field":"$value"}"""
            val malformed =
                listOf(
                    "functional_per_unit_rate" to
                        listOf("0", "0.0", "-1", "1e3", "129,5", "12345678901", "1.12345678901"),
                    "functional_amount" to
                        listOf("0", "-5.00", "1e3", "1.0000001", "123456789012345678", "x"),
                )
            malformed.forEach { (field, values) ->
                values.forEach { value ->
                    val body =
                        """{"title":"T","narrative":"N","lines":[${lineWith(field, value)}]}"""
                    val response =
                        post(ApiPaths.ACCOUNTING_MANUAL_JOURNALS, body, "journal.create_manual")
                            .andReturn()
                            .response
                    assertEquals(400, response.status, "$field=$value: ${response.contentAsString}")
                    assertEquals(
                        "validation_failed",
                        json.readTree(response.contentAsString).get("code").asString(),
                    )
                }
            }
            verify(journals, never()).create(any())
        }

        @Test
        fun `malformed create bodies are 400s and never reach the service`() {
            val account = uuidV7()
            val line =
                """{"side":"DEBIT","account_id":"$account","amount":"1.00","currency_code":"KES"}"""
            val head = """"title":"T","narrative":"N""""
            mapOf(
                """{$head}""" to "validation_failed",
                """{"narrative":"N","lines":[$line,$line]}""" to "validation_failed",
                """{"title":"T","lines":[$line,$line]}""" to "validation_failed",
                """{"title":"${"t".repeat(201)}","narrative":"N","lines":[$line,$line]}"""
                    to "validation_failed",
                """{"title":"T","narrative":"${"n".repeat(501)}","lines":[$line,$line]}"""
                    to "validation_failed",
                """{$head,"lines":null}""" to "validation_failed",
                """{$head,"lines":[null]}""" to "invalid_json",
                """{$head,"lines":[{"side":"DEBIT"}]}""" to "validation_failed",
                """{$head,"lines":[{"side":"SIDEWAYS","account_id":"$account"}]}""" to
                    "invalid_json",
                """{$head,"lines":[${line.replace("1.00", "1.0000001")}]}""" to
                    "validation_failed",
                """{$head,"lines":[${line.replace("1.00", "1e3")}]}""" to "validation_failed",
                """{$head,"lines":[${line.replace("KES", "kes")}]}""" to "validation_failed",
                """{$head,"lines":[${line.dropLast(1)},"narrative":"${"x".repeat(501)}"}]}"""
                    to "validation_failed",
                """{$head,"posting_date":"2027-01-15","lines":[$line,$line]}""" to "invalid_json",
                """{$head,"posting_date":"31-02-2027","lines":[$line,$line]}""" to "invalid_json",
                """{$head,"lines":[$line,$line],"organisation_id":"${uuidV7()}"}""" to
                    "invalid_json",
                """{$head,"lines":[$line,$line],"created_by":"${uuidV7()}"}""" to "invalid_json",
                """{$head,"lines":[$line,$line],"status":"POSTED"}""" to "invalid_json",
                "not json" to "invalid_json",
            ).forEach { (body, code) ->
                val response =
                    post(ApiPaths.ACCOUNTING_MANUAL_JOURNALS, body, "journal.create_manual")
                        .andReturn()
                        .response
                assertEquals(400, response.status, "$body -> ${response.contentAsString}")
                assertEquals(code, json.readTree(response.contentAsString).get("code").asString())
            }
            val tooMany = (1..201).joinToString(",") { line }
            post(
                ApiPaths.ACCOUNTING_MANUAL_JOURNALS,
                """{$head,"lines":[$tooMany]}""",
                "journal.create_manual",
            ).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("validation_failed") }
            }
            verify(journals, never()).create(any())
        }

        @Test
        fun `patch tells an absent field from an explicit null and maps the lines`() {
            val journal = journal(ManualJournalStatus.DRAFT)
            doReturn(journal).whenever(drafts).patch(any())
            doReturn(detail(journal)).whenever(journals).get(organisationId, journal.id, actorId)
            val account = uuidV7()
            val branch = uuidV7()

            patch(journal.id, """{"row_version":4,"title":"New title"}""")
                .andExpect { status { isOk() } }
            patch(
                journal.id,
                """{"row_version":4,"external_reference":null,"branch_id":null,""" +
                    """"transaction_date":null,"value_date":null,"posting_date":null}""",
            ).andExpect { status { isOk() } }
            patch(
                journal.id,
                """{"row_version":4,"branch_id":"$branch","posting_date":"02-02-2027",""" +
                    """"external_reference":"DOC-9"}""",
            ).andExpect { status { isOk() } }
            patch(
                journal.id,
                """{"row_version":4,"lines":[{"side":"CREDIT","account_id":"$account",""" +
                    """"amount":"5","currency_code":"KES"}]}""",
            ).andExpect { status { isOk() } }

            val commands = argumentCaptor<PatchManualJournalCommand>()
            verify(drafts, times(4)).patch(commands.capture())
            val titled = commands.allValues[0]
            val cleared = commands.allValues[1]
            val set = commands.allValues[2]
            val relined = commands.allValues[3]
            assertEquals("New title", titled.title)
            assertEquals(Patch.Unchanged, titled.externalReference)
            assertEquals(Patch.Unchanged, titled.branchId)
            assertEquals(Patch.Unchanged, titled.postingDate)
            assertNull(titled.lines)
            assertEquals(4L, titled.expectedRowVersion)
            assertEquals(context, titled.context)
            assertEquals(Patch.Set(null), cleared.externalReference)
            assertEquals(Patch.Set(null), cleared.branchId)
            assertEquals(Patch.Set(null), cleared.transactionDate)
            assertEquals(Patch.Set(null), cleared.valueDate)
            assertEquals(Patch.Set(null), cleared.postingDate)
            assertNull(cleared.title)
            assertEquals(Patch.Set("DOC-9"), set.externalReference)
            assertEquals(Patch.Set(branch), set.branchId)
            assertEquals(Patch.Set(LocalDate.of(2027, 2, 2)), set.postingDate)
            assertEquals(1, relined.lines?.size)
            assertEquals(BigDecimal("5"), relined.lines!![0].amount)
        }

        @Test
        fun `an empty or malformed patch is a 400 and the service is not asked`() {
            val id = uuidV7()
            mapOf(
                "{}" to "validation_failed",
                """{"row_version":1}""" to "validation_failed",
                """{"title":"T"}""" to "validation_failed",
                """{"row_version":-1,"title":"T"}""" to "validation_failed",
                """{"row_version":null,"title":"T"}""" to "validation_failed",
                """{"row_version":1,"title":null}""" to "invalid_json",
                """{"row_version":1,"narrative":null}""" to "invalid_json",
                """{"row_version":1,"lines":null}""" to "invalid_json",
                """{"row_version":1,"lines":[null]}""" to "invalid_json",
                """{"row_version":1,"title":"${"t".repeat(201)}"}""" to "validation_failed",
                """{"row_version":1,"status":"POSTED"}""" to "invalid_json",
                """{"row_version":1,"posting_date":"nope"}""" to "invalid_json",
            ).forEach { (body, code) ->
                patch(id, body).andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(code) }
                }
            }
            verify(drafts, never()).patch(any())
        }

        @Test
        fun `each lifecycle act builds its command from the context and returns the draft`() {
            val journal = journal(ManualJournalStatus.PENDING_APPROVAL)
            doReturn(journal).whenever(journals).submit(any())
            doReturn(journal).whenever(journals).reject(any())
            doReturn(journal).whenever(journals).cancel(any())
            doReturn(journal).whenever(journals).cancelStranded(any())
            doReturn(detail(journal)).whenever(journals).get(organisationId, journal.id, actorId)

            listOf(
                "submit" to "journal.submit",
                "reject" to "journal.approve",
                "cancel" to "journal.create_manual",
                "cancel-stranded" to "accounting_draft.cancel",
            ).forEach { (act, authority) ->
                post(
                    "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/${journal.id}/$act",
                    """{"reason":"because"}""",
                    authority,
                ).andExpect {
                    status { isOk() }
                    jsonPath("$.id") { value(journal.id.toString()) }
                }
            }
            post(
                "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/${journal.id}/submit",
                "",
                "journal.submit",
            ).andExpect { status { isOk() } }

            val expected = ManualJournalTransitionCommand(context, journal.id, "because")
            val commands = argumentCaptor<ManualJournalTransitionCommand>()
            verify(journals, times(2)).submit(commands.capture())
            assertEquals(expected, commands.firstValue)
            assertNull(commands.secondValue.reason, "the reason is optional on the wire")
            verify(journals).reject(commands.capture())
            verify(journals).cancel(commands.capture())
            verify(journals).cancelStranded(commands.capture())
            assertEquals(expected, commands.allValues[2])
            assertEquals(expected, commands.allValues[3])
            assertEquals(expected, commands.allValues[4])
        }

        @Test
        fun `approve joins the boundary and names the posted journal`() {
            val posted = journal(ManualJournalStatus.POSTED, entry = uuidV7())
            val receipt =
                PostingReceipt(
                    postingRequestId = uuidV7(),
                    journalEntryId = posted.journalEntryId!!,
                    journalReference = "JRN-000042",
                    businessDate = LocalDate.of(2027, 1, 15),
                    postedAt = Instant.parse("2027-01-15T10:00:00Z"),
                    lineCount = 2,
                    replayed = false,
                    journals = listOf(ReceiptJournal(posted.journalEntryId, 42L, null)),
                )
            doReturn(ManualJournalApproval(posted, receipt))
                .whenever(journals)
                .approveInTransaction(any())
            doReturn(detail(posted)).whenever(journals).get(organisationId, posted.id, actorId)

            post(
                "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/${posted.id}/approve",
                """{"reason":"Reviewed"}""",
                "journal.approve",
            ).andExpect {
                status { isOk() }
                jsonPath("$.journal_entry_id") { value(receipt.journalEntryId.toString()) }
                jsonPath("$.entry_number") { value("JRN-000042") }
                jsonPath("$.business_date") { value("15-01-2027") }
                jsonPath("$.line_count") { value(2) }
                jsonPath("$.manual_journal.status") { value("POSTED") }
                jsonPath("$.manual_journal.lines.length()") { value(2) }
                jsonPath("$.request_fingerprint") { doesNotExist() }
                jsonPath("$.posting_request_id") { doesNotExist() }
            }

            val command = argumentCaptor<ManualJournalTransitionCommand>()
            verify(journals).approveInTransaction(command.capture())
            assertEquals(
                ManualJournalTransitionCommand(context, posted.id, "Reviewed"),
                command.firstValue,
            )
            verify(journals, never()).approve(any())
        }

        @Test
        fun `the PLATFORM organisation is refused with tenant_context_required on every route`() {
            doReturn(AccountingContext(PlatformOrganisation.ID, null, actorId))
                .whenever(contexts)
                .require()
            val line =
                """{"side":"DEBIT","account_id":"${uuidV7()}","amount":"1","currency_code":"KES"}"""
            val base = ApiPaths.ACCOUNTING_MANUAL_JOURNALS

            listOf(
                Triple(
                    base,
                    """{"title":"T","narrative":"N","lines":[$line,$line]}""",
                    "journal.create_manual",
                ),
                Triple("$base/${uuidV7()}/submit", "{}", "journal.submit"),
                Triple("$base/${uuidV7()}/approve", "{}", "journal.approve"),
                Triple("$base/${uuidV7()}/reject", "{}", "journal.approve"),
                Triple("$base/${uuidV7()}/cancel", "{}", "journal.create_manual"),
                Triple("$base/${uuidV7()}/cancel-stranded", "{}", "accounting_draft.cancel"),
            ).forEach { (path, body, authority) ->
                post(path, body, authority).andExpect {
                    status { isForbidden() }
                    jsonPath("$.code") { value("tenant_context_required") }
                }
            }
            patch(uuidV7(), """{"row_version":1,"title":"T"}""").andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("tenant_context_required") }
            }
            listOf(base, "$base/${uuidV7()}", "$base/${uuidV7()}/revisions").forEach { path ->
                mockMvc
                    .get(path) { with(authentication(token("journal.view"))) }
                    .andExpect {
                        status { isForbidden() }
                        jsonPath("$.code") { value("tenant_context_required") }
                    }
            }
            verify(journals, never()).create(any())
            verify(journals, never()).submit(any())
            verify(journals, never()).approveInTransaction(any())
            verify(journals, never()).cancelStranded(any())
            verify(drafts, never()).patch(any())
            verify(queries, never()).list(any())
        }

        @Test
        fun `a missing permission is a named 403 and a state conflict is a 409`() {
            doThrow(MissingPermissionException("journal.approve"))
                .whenever(journals)
                .approveInTransaction(any())
            post(
                "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/${uuidV7()}/approve",
                "{}",
                "journal.approve",
            ).andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: journal.approve.") }
            }

            doThrow(ConflictException("accounting.manual_journal_stale", "No."))
                .whenever(drafts)
                .patch(any())
            patch(uuidV7(), """{"row_version":1,"title":"T"}""").andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("accounting.manual_journal_stale") }
            }
        }

        @Test
        fun `a token without the route authority is refused on every route`() {
            val line =
                """{"side":"DEBIT","account_id":"${uuidV7()}","amount":"1","currency_code":"KES"}"""
            val base = ApiPaths.ACCOUNTING_MANUAL_JOURNALS
            val id = uuidV7()

            mapOf(
                base to
                    ("""{"title":"T","narrative":"N","lines":[$line,$line]}""" to "journal.view"),
                "$base/$id/submit" to ("{}" to "journal.create_manual"),
                "$base/$id/approve" to ("{}" to "journal.submit"),
                "$base/$id/reject" to ("{}" to "journal.submit"),
                "$base/$id/cancel" to ("{}" to "journal.submit"),
                "$base/$id/cancel-stranded" to ("{}" to "journal.create_manual"),
            ).forEach { (path, bodyAndAuthority) ->
                post(path, bodyAndAuthority.first, bodyAndAuthority.second)
                    .andExpect { status { isForbidden() } }
            }
            patch(id, """{"row_version":1,"title":"T"}""", "journal.submit")
                .andExpect { status { isForbidden() } }
            listOf(base, "$base/$id", "$base/$id/revisions").forEach { path ->
                mockMvc
                    .get(path) { with(authentication(token("journal.create_manual"))) }
                    .andExpect { status { isForbidden() } }
            }
            verify(journals, never()).create(any())
            verify(journals, never()).submit(any())
            verify(journals, never()).approveInTransaction(any())
            verify(journals, never()).reject(any())
            verify(journals, never()).cancel(any())
            verify(journals, never()).cancelStranded(any())
            verify(drafts, never()).patch(any())
            verify(queries, never()).list(any())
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
            authority: String = "journal.create_manual",
        ): ResultActionsDsl =
            mockMvc.patch("${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id") {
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

        private fun journal(
            status: ManualJournalStatus,
            entry: UUID? = null,
        ) = ManualJournal(
            id = uuidV7(),
            organisationId = organisationId,
            branchId = null,
            title = "Adjust",
            externalReference = "INV-1",
            narrative = "Fix",
            status = status,
            statusReason = null,
            transactionDate = null,
            valueDate = null,
            postingDate = LocalDate.of(2027, 1, 15),
            journalEntryId = entry,
            createdBy = uuidV7(),
            rowVersion = 3,
        )

        private fun lines() =
            listOf(
                line(1, PostingSide.DEBIT, "1000.10", null),
                line(2, PostingSide.CREDIT, "1000", "x"),
            )

        private fun line(
            number: Int,
            side: PostingSide,
            amount: String,
            narrative: String?,
        ) = ManualJournalLine(number, uuidV7(), side, BigDecimal(amount), "KES", narrative)

        private fun detail(journal: ManualJournal) =
            lines().let { ManualJournalDetail(journal, it, names(it), "KES") }

        private fun names(lines: List<ManualJournalLine>) =
            lines.associate { it.accountId to GlAccountName("1000", "Cash") }
    }
