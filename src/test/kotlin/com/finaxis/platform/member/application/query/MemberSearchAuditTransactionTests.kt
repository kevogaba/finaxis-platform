package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.IdentityVerificationStore
import com.finaxis.platform.member.application.MemberIdentifierInput
import com.finaxis.platform.member.application.MemberIdentifierRules
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.application.MemberPage
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.domain.IdentifierType
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.aop.framework.ProxyFactory
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionManager
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import org.springframework.transaction.support.SimpleTransactionStatus
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The audit row of a search by identifier is written after the read's transaction has ended: a
 * search holding one pool connection while it waited for a second would deadlock the pool. Both
 * beans are proxied as Spring proxies them, so their `@Transactional` annotations apply.
 */
class MemberSearchAuditTransactionTests {
    private var begun = 0
    private var open = 0

    private val transactions =
        object : PlatformTransactionManager {
            override fun getTransaction(definition: TransactionDefinition?): TransactionStatus {
                begun++
                open++
                return SimpleTransactionStatus()
            }

            override fun commit(status: TransactionStatus) {
                open--
            }

            override fun rollback(status: TransactionStatus) {
                open--
            }
        }

    private inline fun <reified T : Any> transactional(target: T): T =
        ProxyFactory(target)
            .apply {
                isProxyTargetClass = true
                addAdvice(
                    TransactionInterceptor(
                        transactions as TransactionManager,
                        AnnotationTransactionAttributeSource(),
                    ),
                )
            }.proxy as T

    private val audit = mock<AuditService>()

    private fun search() {
        val guard =
            mock<MemberPermissionGuard> {
                on { branchVisibility(any(), any(), any()) } doReturn
                    MemberBranchVisibility.TenantWide
            }
        val members = mock<MemberStore> { on { search(any()) } doReturn MemberPage(emptyList(), 0) }
        val rules = mock<MemberIdentifierRules>()
        whenever(rules.searchIndex(any(), any(), any())).thenReturn(ByteArray(1))
        val service =
            transactional(
                MemberQueryService(
                    guard,
                    members,
                    mock<MemberIdentifierStore>(),
                    transactional(MemberSearchReader(members, rules)),
                    mock<IdentityVerificationStore>(),
                    audit,
                ),
            )
        val passport = MemberIdentifierInput(IdentifierType.PASSPORT, "AB123456", null)
        service.search(
            MemberActor(uuidV7(), uuidV7()),
            MemberSearchCriteria(null, null, passport),
            0,
            25,
        )
    }

    @Test
    fun `the audit row is written with no read transaction open`() {
        var openAtAudit = -1
        doAnswer {
            openAtAudit = open
            null
        }.whenever(audit).recordIndependently(any())

        search()

        assertEquals(1, begun, "the store read runs in a transaction")
        assertEquals(0, openAtAudit, "and it has ended before the audit row")
    }

    @Test
    fun `a search fails when its audit row cannot be written`() {
        doThrow(IllegalStateException("The audit log is unavailable."))
            .whenever(audit)
            .recordIndependently(any())

        assertFailsWith<IllegalStateException> { search() }
    }
}
