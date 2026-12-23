package com.finaxis.platform.iam.adapter.inbound.messaging

import com.finaxis.platform.iam.application.authorization.PermissionCacheInvalidator
import com.finaxis.platform.lifecycle.domain.MembershipEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

/**
 * Evicts a membership's cached effective permissions when it is invited again or activated (ADR
 * 0037, #172).
 *
 * The `iam.effective-permissions` cache is keyed by membership id and selected branch, and a
 * re-invited member keeps the membership id, so an entry cached in the first life would otherwise
 * be served again once the new approval makes the membership `ACTIVE`: the gate in the principal
 * loader only looks at the status, so the first life's roles and direct overrides (which the
 * re-invitation deletes) could be served for up to the cache's time-to-live, measured from the last
 * first-life write. The lifecycle module may not call this module, so it publishes a
 * [MembershipEvent] for each and this listener reacts to it.
 *
 * It is a plain [EventListener] that asks the invalidator to evict once the transaction completes,
 * and deliberately **not** a `@TransactionalEventListener`: Spring Modulith's persistent event
 * multicaster would store an `event_publication` row for each event inside the publishing
 * transaction, which ADR 0018 keeps free of after-commit registry listeners.
 */
@Component
class MembershipPermissionCacheEvictionListener(
    private val invalidator: PermissionCacheInvalidator,
) {
    /** Evicts the membership's entries once its transaction has completed. */
    @EventListener
    fun onMembershipChange(event: MembershipEvent) {
        invalidator.evictMembershipAfterCompletion(event.membershipId)
    }
}
