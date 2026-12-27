package com.finaxis.platform.accounting

import com.finaxis.platform.accounting.application.approvals.AccountingApprovalQueryService
import com.finaxis.platform.accounting.application.approvals.AccountingApprovalType
import com.finaxis.platform.accounting.application.approvals.PendingAccountingApproval
import com.finaxis.platform.accounting.application.approvals.PendingAccountingApprovalStore
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.support.FakeAccountingPermissionGuard
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Which types of approval a caller is shown, and what is refused. */
class AccountingApprovalQueryServiceTests {
    private val organisationId = uuidV7()
    private val actorId = uuidV7()
    private val guard = FakeAccountingPermissionGuard()
    private val store = RecordingStore()
    private val service = AccountingApprovalQueryService(store, guard, PaginationProperties())

    @Test
    fun `every type is approved under its own permission`() {
        assertEquals(
            mapOf(
                AccountingApprovalType.GL_ACCOUNT to "gl_account.approve",
                AccountingApprovalType.MANUAL_JOURNAL to "journal.approve",
                AccountingApprovalType.FISCAL_PERIOD_CLOSE to "fiscal_period.close",
                AccountingApprovalType.POSTING_RULE_VERSION to "posting_rule.approve",
                AccountingApprovalType.EXCHANGE_RATE to "exchange_rate.approve",
                AccountingApprovalType.EXCHANGE_RATE_TOLERANCE to
                    "exchange_rate_tolerance.approve",
                AccountingApprovalType.ACCOUNT_MAPPING_SET to "account_mapping.approve",
                AccountingApprovalType.OPENING_BALANCE to "opening_balance.approve",
                AccountingApprovalType.CHART_TEMPLATE_ADOPTION to "chart_template.approve",
                AccountingApprovalType.SURPLUS_APPROPRIATION to "appropriation.approve",
                AccountingApprovalType.BALANCE_WATCH_THRESHOLD to
                    "balance_watch_threshold.approve",
            ),
            AccountingApprovalType.entries.associateWith { it.permission },
        )
    }

    @Test
    fun `only the types the caller may approve are read`() {
        holdOnly(AccountingPermissions.JOURNAL_APPROVE, AccountingPermissions.EXCHANGE_RATE_APPROVE)
        store.waiting = mapOf(AccountingApprovalType.MANUAL_JOURNAL to 5L)

        val counts = service.pendingCounts(organisationId, actorId)
        val page = service.list(organisationId, actorId, null, 2, 10)

        val held =
            setOf(AccountingApprovalType.MANUAL_JOURNAL, AccountingApprovalType.EXCHANGE_RATE)
        assertEquals(
            mapOf(
                AccountingApprovalType.MANUAL_JOURNAL to 5L,
                AccountingApprovalType.EXCHANGE_RATE to 0L,
            ),
            counts,
            "a type the caller holds is there at zero, and one it lacks is not",
        )
        assertEquals(setOf(held), store.typesRead.toSet())
        assertEquals(listOf(20L to 10), store.windows)
        assertEquals(2 to 10, page.page to page.pageSize)
        assertEquals(5L, page.totalItems)
        assertEquals(store.items, page.items)
    }

    @Test
    fun `one type is read alone, under its permission alone`() {
        service.list(organisationId, actorId, AccountingApprovalType.EXCHANGE_RATE, 0, null)

        assertEquals(listOf(AccountingPermissions.EXCHANGE_RATE_APPROVE), guard.checkedCodes)
        assertEquals(setOf(setOf(AccountingApprovalType.EXCHANGE_RATE)), store.typesRead.toSet())
    }

    @Test
    fun `a type the caller may not approve is refused by name and nothing is read`() {
        guard.refuse(AccountingPermissions.EXCHANGE_RATE_APPROVE)

        val refusal =
            assertFailsWith<MissingPermissionException> {
                service.list(organisationId, actorId, AccountingApprovalType.EXCHANGE_RATE, 0, 10)
            }

        assertEquals("exchange_rate.approve", refusal.permissionCode)
        assertEquals(emptyList(), store.typesRead)
    }

    @Test
    fun `a caller who may approve nothing is refused both reads and nothing is read`() {
        holdOnly()

        listOf(
            assertFailsWith<MissingPermissionException> {
                service.list(organisationId, actorId, null, 0, 10)
            },
            assertFailsWith<MissingPermissionException> {
                service.pendingCounts(organisationId, actorId)
            },
        ).forEach { assertEquals("gl_account.approve", it.permissionCode) }
        assertEquals(emptyList(), store.typesRead)
    }

    private fun holdOnly(vararg codes: String) {
        AccountingApprovalType.entries
            .map { it.permission }
            .filterNot { it in codes }
            .forEach(guard::refuse)
    }

    private class RecordingStore : PendingAccountingApprovalStore {
        val typesRead = mutableListOf<Set<AccountingApprovalType>>()
        val windows = mutableListOf<Pair<Long, Int>>()
        val items =
            listOf(
                PendingAccountingApproval(
                    type = AccountingApprovalType.MANUAL_JOURNAL,
                    recordId = uuidV7(),
                    parentRecordId = null,
                    label = "Rent",
                    submittedBy = null,
                    submittedAt = Instant.EPOCH,
                    branchId = null,
                ),
            )
        var waiting = emptyMap<AccountingApprovalType, Long>()

        override fun page(
            organisationId: UUID,
            actorId: UUID,
            types: Set<AccountingApprovalType>,
            offset: Long,
            limit: Int,
        ): List<PendingAccountingApproval> {
            typesRead += types
            windows += offset to limit
            return items
        }

        override fun counts(
            organisationId: UUID,
            actorId: UUID,
            types: Set<AccountingApprovalType>,
        ): Map<AccountingApprovalType, Long> {
            typesRead += types
            return waiting
        }
    }
}
