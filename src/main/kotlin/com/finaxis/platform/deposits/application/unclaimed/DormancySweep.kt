package com.finaxis.platform.deposits.application.unclaimed

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.TERM_TYPES
import com.finaxis.platform.deposits.domain.UnclaimedAssetClass
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** What one batch did, and where the next one starts; null when there is none. */
data class SweptBatch(
    val accounts: Int,
    val next: UUID?,
)

/**
 * Turns savings accounts dormant and opens the cases of unclaimed money (#599, ADR 0068 N10), a
 * batch to a transaction, in the system's name. An account that was done is not found again, so a
 * repeat changes nothing.
 */
@Component
class DormancySweep(
    private val unused: UnusedAccounts,
    private val accounts: DepositAccountStore,
    private val cases: UnclaimedCaseStore,
    private val messaging: MemberMessaging,
    private val auditService: AuditService,
) {
    /** Turns the next accounts of [scan] dormant. */
    @Transactional
    fun markDormant(
        scan: UnusedScan,
        after: UUID?,
    ): SweptBatch {
        val batch = unused.nextUnused(scan, after, BATCH_SIZE)
        batch.forEach { dormant(it.account, scan.today) }
        return swept(batch)
    }

    /** Opens a case under [rule] for the next accounts of [scan]; no charge is taken from then. */
    @Transactional
    fun openCases(
        scan: UnusedScan,
        rule: UnclaimedRule,
        renewing: Boolean,
        after: UUID?,
    ): SweptBatch {
        val batch = unused.nextUnclaimed(scan, renewing, after, BATCH_SIZE)
        batch.forEach { (account, since) ->
            val type =
                when {
                    renewing -> UnclaimedAssetClass.RENEWING_TERM
                    account.productType in TERM_TYPES -> UnclaimedAssetClass.MATURED_TERM
                    else -> UnclaimedAssetClass.SAVINGS
                }
            if (!renewing && account.status == DepositAccountStatus.OPEN) {
                dormant(account, scan.today)
            }
            val case = cases.open(account, type, since, rule, SystemActor.ID)
            auditService.record(
                DepositAuditCommands.unclaimed(
                    DepositAuditActions.UNCLAIMED_OPEN,
                    SystemActor.ID,
                    case,
                ),
            )
            tell(account, UNCLAIMED_EVENT, "unclaimed:${case.id}")
        }
        return swept(batch)
    }

    private fun dormant(
        account: DepositAccount,
        today: LocalDate,
    ) {
        accounts.changeStatus(account, DepositAccountStatus.DORMANT, SystemActor.ID, today)
        auditService.record(
            DepositAuditCommands.account(
                DepositAuditActions.ACCOUNT_DORMANT,
                SystemActor.ID,
                account,
            ),
        )
        tell(account, DORMANT_EVENT, "dormant:${account.id}:$today")
    }

    private fun tell(
        account: DepositAccount,
        event: String,
        dedupeKey: String,
    ) = messaging.request(
        MemberMessage(
            organisationId = account.organisationId,
            eventCode = event,
            recipientKind = RecipientKind.MEMBER,
            recipientId = account.memberId,
            dedupeKey = dedupeKey,
        ),
    )

    private fun swept(batch: List<UnusedAccount>) =
        SweptBatch(
            batch.size,
            batch
                .lastOrNull()
                ?.account
                ?.id
                ?.takeIf { batch.size == BATCH_SIZE },
        )

    private companion object {
        const val BATCH_SIZE = 500
        const val DORMANT_EVENT = "member.savings.dormant"
        const val UNCLAIMED_EVENT = "member.savings.unclaimed"
    }
}
