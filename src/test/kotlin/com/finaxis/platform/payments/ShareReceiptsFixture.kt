package com.finaxis.platform.payments

import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import java.util.UUID

/**
 * A society that sells shares and takes its members' money through receipts (#583): one tenant of
 * [ShareAccountFixture] that [ReceiptFixture] sets up as well, whose share terms take their money
 * from the receipts clearing account and leave dividends in the payouts clearing account.
 */
internal class ShareReceiptsFixture(
    private val receipts: ReceiptFixture,
    private val shares: ShareAccountFixture,
    private val keys: TenantDataKeyService,
) {
    /** The one tenant as each of the two fixtures sees it. */
    data class Setting(
        val society: Society,
        val receiver: Receiver,
    )

    /**
     * A society whose pack says [flags] and whose by-laws add [bylaws]. Unless [cleared], its share
     * terms still take their money from an account of their own.
     */
    fun setting(
        flags: PackFlags =
            PackFlags(maxOwnership = "100", buildupInitial = "50", buildupMonths = 24),
        bylaws: Map<String, Any> = emptyMap(),
        cleared: Boolean = true,
    ): Setting {
        lateinit var receiver: Receiver
        val society =
            shares.society(flags, bylaws = NO_FEE + bylaws) { tenant, branch ->
                receiver = receiver(tenant.id, branch, tenant.maker to tenant.checker)
                val changes =
                    mapOf(
                        AccountRole.CLEARING to receiver.clearing,
                        AccountRole.PAYOUTS_CLEARING to receiver.payer.clearing,
                    )
                if (cleared) {
                    tenant.copy(mappingSetId = shares.products.mappingSetWith(tenant, changes))
                } else {
                    tenant
                }
            }
        // Payout details are sealed under the key a tenant gets when it is approved.
        keys.createInitialKey(receiver.tenant.id, SystemActor.ID)
        return Setting(society, receiver)
    }

    private fun receiver(
        organisation: UUID,
        branch: UUID,
        people: Pair<UUID, UUID>,
    ): Receiver {
        val tills = receipts.payouts.tills
        val tenant = tills.payments.adopt(organisation, branch, people, code = "1011")
        val society = tills.society(tenant, booksOpen = true)
        return receipts.receiver(receipts.payouts.payer(society), bylaws = true)
    }

    /** Runs [block] as a request of [person] in the branch of [at]. */
    fun <T> asOfficer(
        at: Setting,
        person: UUID,
        block: () -> T,
    ): T = shares.asOfficer(at.society, person, at.society.branch, block)

    private companion object {
        /** No fee, so that shares alone decide whether the society may switch over. */
        val NO_FEE: Map<String, Any> =
            mapOf("entrance_fee" to mapOf("amount" to "0", "currency" to "KES"))
    }
}
