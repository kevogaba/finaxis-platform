package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.application.product.FamilyScope
import java.util.UUID

/** Gives a dormant or unclaimed savings account back to a member who came for it (#599). */
interface DormantAccounts {
    /** Holds the member of the account [accountId], if there is one, before the account is held. */
    fun holdMember(
        scope: FamilyScope,
        accountId: UUID,
    )

    /** Refuses unless the locked [account] can be given back and its member may use it. */
    fun requireCanReturn(account: DepositAccount)

    /** Opens the locked [account] again, with what an ended case took from it, for [actorId]. */
    fun reactivate(
        account: DepositAccount,
        actorId: UUID,
    )
}
