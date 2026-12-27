package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.approvals.AccountingApprovalQueryService
import com.finaxis.platform.accounting.application.approvals.AccountingApprovalType
import com.finaxis.platform.accounting.application.approvals.PendingAccountingApproval
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiExceptionHandler
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiProblemFactory
import com.finaxis.platform.common.web.api.WebJsonConfiguration
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.common.web.versioning.ApiVersioningConfiguration
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.json.JsonCompareMode
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.time.Instant

/** The two approval routes' JSON, and that the service alone decides who is refused. */
@WebMvcTest(controllers = [AccountingApprovalController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AccountingWebTestConfiguration::class,
    AccountingApprovalController::class,
)
class AccountingApprovalControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var approvals: AccountingApprovalQueryService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()

        @BeforeEach
        fun installContext() {
            doReturn(AccountingContext(organisationId, null, actorId))
                .whenever(contexts)
                .require()
        }

        @Test
        fun `a page names each record, its submitter and when it was submitted`() {
            val recordId = uuidV7()
            val periodId = uuidV7()
            val submitter = uuidV7()
            doReturn(
                HistoryPage(
                    items =
                        listOf(
                            PendingAccountingApproval(
                                type = AccountingApprovalType.FISCAL_PERIOD_CLOSE,
                                recordId = recordId,
                                parentRecordId = periodId,
                                label = "FY2026 December",
                                submittedBy = ActorRef(submitter, "Asha M.", member = true),
                                submittedAt = Instant.parse("2026-12-22T09:14:03Z"),
                                branchId = null,
                            ),
                        ),
                    page = 1,
                    pageSize = 5,
                    totalItems = 6,
                ),
            ).whenever(approvals)
                .list(organisationId, actorId, AccountingApprovalType.FISCAL_PERIOD_CLOSE, 1, 5)

            get("?type=FISCAL_PERIOD_CLOSE&page=1&size=5").andExpect {
                status { isOk() }
                jsonPath("$.page.total_items") { value(6) }
                content {
                    json(
                        """
                        {"items": [{
                          "type": "FISCAL_PERIOD_CLOSE",
                          "record_id": "$recordId",
                          "parent_record_id": "$periodId",
                          "label": "FY2026 December",
                          "submitted_by": {"id": "$submitter", "display_name": "Asha M."},
                          "submitted_at": "2026-12-22T09:14:03Z",
                          "branch_id": null
                        }]}
                        """,
                        JsonCompareMode.LENIENT,
                    )
                }
            }
        }

        @Test
        fun `the counts are the total and one number for each type`() {
            doReturn(
                mapOf(
                    AccountingApprovalType.MANUAL_JOURNAL to 5L,
                    AccountingApprovalType.EXCHANGE_RATE to 2L,
                    AccountingApprovalType.GL_ACCOUNT to 0L,
                ),
            ).whenever(approvals).pendingCounts(organisationId, actorId)

            get("/pending-count").andExpect {
                status { isOk() }
                content {
                    json(
                        """
                        {"total": 7,
                         "by_type": {"MANUAL_JOURNAL": 5, "EXCHANGE_RATE": 2, "GL_ACCOUNT": 0}}
                        """,
                        JsonCompareMode.STRICT,
                    )
                }
            }
        }

        @Test
        fun `an unknown type is refused before the service is asked`() {
            get("?type=INVOICE").andExpect { status { isBadRequest() } }

            verify(approvals, never()).list(any(), any(), anyOrNull(), any(), anyOrNull())
        }

        @Test
        fun `the service's refusal is the named 403`() {
            doThrow(MissingPermissionException("gl_account.approve"))
                .whenever(approvals)
                .pendingCounts(organisationId, actorId)

            get("/pending-count").andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: gl_account.approve.") }
            }
        }

        private fun get(path: String) =
            mockMvc.get("${ApiPaths.ACCOUNTING_APPROVALS}$path") {
                with(authentication(principal()))
            }

        /** The caller holds no accounting permission: the route itself must not refuse for that. */
        private fun principal() =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = actorId,
                    keycloakSubject = "user-$actorId",
                    organisationId = organisationId,
                    membershipId = uuidV7(),
                    email = "approver@acct.test",
                    fullName = "Approver",
                    permissions = emptySet(),
                ),
            )
    }
