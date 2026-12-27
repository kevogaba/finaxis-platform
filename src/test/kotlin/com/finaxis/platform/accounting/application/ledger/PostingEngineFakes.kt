// The in-memory ports `PostingEngineTestFixture` assembles its engine from. They were nested in
// `PostingEngineTests` until it was split (#405); they are top-level so every class that came out
// of it drives the same fakes.
package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.AccountingBranchVisibility
import com.finaxis.platform.accounting.AccountingBusinessDate
import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.GlAccountFilter
import com.finaxis.platform.accounting.application.GlAccountPage
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.ledger.PostingEngineTestFixture.Companion.ACTOR_ID
import com.finaxis.platform.accounting.application.ledger.PostingEngineTestFixture.Companion.BRANCH_ID
import com.finaxis.platform.accounting.application.ledger.PostingEngineTestFixture.Companion.ORGANISATION_ID
import com.finaxis.platform.accounting.application.ledger.PostingEngineTestFixture.Companion.SOURCE_ID
import com.finaxis.platform.accounting.application.ledger.PostingEngineTestFixture.Companion.TODAY
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingRequestStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.support.PostingLockJournal
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.id.uuidV7
import java.time.Instant
import java.util.UUID

internal class FakeContextLookup(
    private val context: AccountingContext,
) : AccountingContextLookup {
    override fun current() = context

    override fun require() = context

    override fun hasPartialIdentity() = false
}

internal class FakeTenantLookup : AccountingTenantLookup {
    override fun branchIdsByCode(
        organisationId: UUID,
        codes: Set<String>,
    ): Map<String, UUID> = emptyMap()

    var organisationPostable = true
    var branchPostable = true
    var branchKnown = true
    var functionalCurrency: String? = "KES"

    /**
     * What the read *under the lock* returns, so a test can move the currency between the
     * engine's unlocked pre-claim read and its locking re-read - the interleaving the freeze
     * must refuse.
     *
     * Against the real adapter this divergence is unreachable at `SERIALIZABLE`, because the
     * locking read aborts the transaction instead of returning the newer value. It is still
     * worth driving here: the comparison is the engine's statement of the invariant, and an
     * in-memory port is the only place the two reads can be made to disagree at all.
     */
    var functionalCurrencyUnderLock: String? = null

    override fun isOrganisationPostable(organisationId: UUID) = organisationPostable

    // The engine must decide from the locking read (#357); the plain one answering here would
    // be the snapshot-bound read ADR 0026's fifth gate replaced.
    override fun isBranchPostable(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean = error("the posting path must read branch postability under a lock")

    /** Every branch the posting path took the locking read of, in the order it took them. */
    val postabilityReads = mutableListOf<UUID>()

    override fun isBranchPostableForPosting(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean {
        postabilityReads += branchId
        return branchPostable
    }

    override fun branchBelongsTo(
        organisationId: UUID,
        branchId: UUID,
    ) = branchKnown

    override fun functionalCurrencyOf(organisationId: UUID): String? = functionalCurrency

    override fun functionalCurrencyForPosting(organisationId: UUID): String? =
        functionalCurrencyUnderLock ?: functionalCurrency
}

internal class FakeBusinessDateLookup : AccountingBusinessDateLookup {
    /** Whether the day is still open. */
    var open = true

    override fun currentBusinessDate(organisationId: UUID) =
        AccountingBusinessDate(organisationId, TODAY, postingAllowed = open)

    override fun currentBusinessDateForPosting(organisationId: UUID) =
        currentBusinessDate(organisationId)
}

internal class PermissiveGuard : AccountingPermissionGuard {
    /** A break-glass code this guard refuses, as a holder without that code would be (#520). */
    var refusedBreakGlassCode: String? = null

    override fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) = Unit

    override fun requireBreakGlassPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) {
        if (permissionCode == refusedBreakGlassCode) {
            throw MissingPermissionException(permissionCode)
        }
    }

    override fun requireBranchPermission(
        actorId: UUID,
        organisationId: UUID,
        branchId: UUID,
        permissionCode: String,
    ) = Unit

    override fun branchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) = AccountingBranchVisibility.TenantWide
}

internal class NoAuditRepository : AuditEventRepository {
    override fun save(event: AuditEvent) = Unit
}

internal class FakeGlAccountStore(
    private val journal: PostingLockJournal,
) : GlAccountStore {
    override fun hasLiveAccounts(organisationId: UUID): Boolean = false

    override fun findByCodes(
        organisationId: UUID,
        codes: Set<String>,
    ): Map<String, GlAccount> =
        codes
            .mapNotNull {
                findByCode(organisationId, AccountCode.of(it))
            }.associateBy { it.code.value }

    override fun findByIds(
        organisationId: UUID,
        ids: Set<UUID>,
    ): Map<UUID, GlAccount> = ids.mapNotNull { findById(organisationId, it) }.associateBy { it.id }

    private val accounts = mutableMapOf<UUID, GlAccount>()
    private val activeRuleAccounts = mutableSetOf<UUID>()

    /** Every account id locked via [lockForPosting], in call order, cleared by no test. */
    val postingLockOrder = mutableListOf<UUID>()

    fun put(
        id: UUID,
        status: GlAccountStatus,
        usage: AccountUsage = AccountUsage.POSTABLE,
        currencyCode: String = "KES",
        designation: GlAccountDesignation? = null,
    ) {
        accounts[id] =
            GlAccount(
                id = id,
                organisationId = ORGANISATION_ID,
                code = AccountCode("A-${id.toString().takeLast(4)}"),
                name = "Account",
                accountClass = AccountClass.ASSET,
                usage = usage,
                status = status,
                currencyCode = currencyCode,
                designation = designation,
            )
    }

    fun remove(id: UUID) = accounts.remove(id)

    override fun findById(
        organisationId: UUID,
        accountId: UUID,
    ) = accounts[accountId]?.takeIf { it.organisationId == organisationId }

    override fun findByCode(
        organisationId: UUID,
        code: AccountCode,
    ) = accounts.values.firstOrNull { it.code == code }

    override fun findControlAccountFor(
        organisationId: UUID,
        kind: ControlSubledgerKind,
        currencyCode: String,
    ) = accounts.values.firstOrNull {
        it.organisationId == organisationId &&
            it.controlSubledgerKind == kind &&
            it.currencyCode == currencyCode
    }

    override fun findDesignated(
        organisationId: UUID,
        designation: GlAccountDesignation,
    ) = accounts.values.firstOrNull {
        it.organisationId == organisationId && it.designation == designation
    }

    override fun ancestorsOf(
        organisationId: UUID,
        accountId: UUID,
    ) = emptyList<GlAccount>()

    override fun subtreeHeightOf(
        organisationId: UUID,
        accountId: UUID,
    ) = 1

    override fun lockForStateChange(
        organisationId: UUID,
        accountId: UUID,
    ) = findById(organisationId, accountId)

    override fun lockForPosting(
        organisationId: UUID,
        accountId: UUID,
    ): GlAccount? {
        postingLockOrder += accountId
        journal.record(PostingLockJournal.ACCOUNT)
        return findById(organisationId, accountId)
    }

    override fun hasActivePostingRuleLegs(
        organisationId: UUID,
        accountId: UUID,
    ) = accountId in activeRuleAccounts

    override fun isMappedByApprovedSet(
        organisationId: UUID,
        accountId: UUID,
    ) = false

    override fun hasChildren(
        organisationId: UUID,
        accountId: UUID,
    ) = false

    override fun hasLiveChildren(
        organisationId: UUID,
        accountId: UUID,
    ) = false

    override fun hasOpenManualJournalLines(
        organisationId: UUID,
        accountId: UUID,
    ) = false

    override fun hasJournalLines(
        organisationId: UUID,
        accountId: UUID,
    ) = false

    override fun hasRevaluationLines(
        organisationId: UUID,
        accountId: UUID,
    ) = false

    override fun list(
        organisationId: UUID,
        afterCode: AccountCode?,
        pageSize: Int,
        filter: GlAccountFilter,
    ) = GlAccountPage(accounts.values.toList(), null)
}

/**
 * In-memory journal store and read store. Claims are "uncommitted" until [commitClaims] is
 * called, mirroring that a second caller only sees a committed row; a claim within the same
 * test before that is treated as this transaction's own insert.
 */
internal class FakeJournalStore :
    JournalStore,
    JournalReadStore {
    // Constructor injection of collaborators; splitting the class is a separate design change.
    @Suppress("LongParameterList")
    class StoredRequest(
        val id: UUID,
        val sourceModule: String,
        val sourceEntityType: String,
        val sourceReference: String,
        val eventCode: String,
        val fingerprint: String,
        val correctsPostingRequestId: UUID?,
        val narrative: String?,
        val correlationId: String?,
        val requestId: String?,
        val currencyCode: String,
        var status: PostingRequestStatus,
        var postedAt: Instant?,
        var postingRuleVersionId: UUID? = null,
    )

    val requests = mutableListOf<StoredRequest>()
    val entries = mutableListOf<NewJournalEntry>()
    val entryIds = mutableListOf<UUID>()
    val lines = mutableListOf<NewJournalLine>()
    val reversedJournalIds = mutableSetOf<UUID>()
    var dropLastLine = false

    /**
     * Rewrites each line on its way into the store, so a test can make what the database holds
     * disagree with the header the engine built - the defect `INV-4` exists to catch.
     */
    var storeLineAs: (NewJournalLine) -> NewJournalLine = { it }
    private val committed = mutableSetOf<UUID>()

    fun commitClaims() = committed.addAll(requests.map { it.id })

    override fun claimPostingRequest(request: NewPostingRequest): PostingRequestClaim {
        val existing =
            requests.firstOrNull {
                it.id in committed &&
                    it.sourceModule == request.sourceModule &&
                    it.sourceReference == request.sourceReference
            }
        if (existing != null) {
            return PostingRequestClaim.Existing(
                ExistingPostingRequest(existing.id, existing.status, existing.fingerprint),
            )
        }
        val id = uuidV7()
        requests +=
            StoredRequest(
                id = id,
                sourceModule = request.sourceModule,
                sourceEntityType = request.sourceEntityType,
                sourceReference = request.sourceReference,
                eventCode = request.eventCode,
                fingerprint = request.fingerprint,
                correctsPostingRequestId = request.correctsPostingRequestId,
                narrative = request.narrative,
                correlationId = request.correlationId,
                requestId = request.requestId,
                currencyCode = request.currencyCode,
                status = PostingRequestStatus.PENDING,
                postedAt = null,
            )
        return PostingRequestClaim.Claimed(id)
    }

    override fun existsOutsideOpenings(organisationId: UUID): Boolean {
        val openings =
            entries.indices
                .filter { entries[it].entryType == JournalEntryType.OPENING }
                .map { entryIds[it] }
                .toSet()
        return entries.any {
            it.organisationId == organisationId &&
                it.entryType != JournalEntryType.OPENING &&
                !(
                    it.entryType == JournalEntryType.REVERSAL &&
                        it.reversesJournalEntryId in openings
                )
        }
    }

    override fun insertJournalEntry(entry: NewJournalEntry): UUID {
        entries += entry
        return uuidV7().also(entryIds::add)
    }

    override fun insertJournalLines(lines: List<NewJournalLine>) {
        val kept = if (dropLastLine) lines.dropLast(1) else lines
        this.lines += kept.map(storeLineAs)
    }

    override fun sumLines(
        organisationId: UUID,
        journalEntryId: UUID,
        header: JournalLineDimensions,
    ): JournalTotals {
        val mine = lines.filter { it.journalEntryId == journalEntryId }
        return JournalTotals(
            mine.filter { it.leg.side == PostingSide.DEBIT }.sumOf { it.functionalAmount },
            mine.filter { it.leg.side == PostingSide.CREDIT }.sumOf { it.functionalAmount },
            mine.size,
            DivergentLineCounts(
                branch = mine.count { it.branchId != header.branchId },
                fiscalPeriod = mine.count { it.fiscalPeriodId != header.fiscalPeriodId },
                postingDate = mine.count { it.postingDate != header.postingDate },
                // The adapter's rule (ADR 0050 decision 7): a header in the functional currency
                // admits lines in any currency, one in another currency only lines in its own.
                currency =
                    if (header.currencyCode == header.functionalCurrencyCode) {
                        0
                    } else {
                        mine.count { it.leg.amount.currency != header.currencyCode }
                    },
                functionalCurrency =
                    mine.count {
                        it.functionalCurrencyCode != header.functionalCurrencyCode
                    },
            ),
        )
    }

    override fun markPosted(
        organisationId: UUID,
        postingRequestId: UUID,
        postedAt: Instant,
        postingRuleVersionId: UUID?,
        actorId: UUID,
    ) {
        requests.single { it.id == postingRequestId }.apply {
            status = PostingRequestStatus.POSTED
            this.postedAt = postedAt
            this.postingRuleVersionId = postingRuleVersionId
        }
    }

    override fun findJournalEntryForRequest(
        organisationId: UUID,
        postingRequestId: UUID,
    ): JournalEntryView? =
        entries
            .indexOfFirst { it.postingRequestId == postingRequestId }
            .takeIf { it >= 0 }
            ?.let(::view)

    override fun findJournalEntriesForRequest(
        organisationId: UUID,
        postingRequestId: UUID,
    ): List<JournalEntryView> =
        entries.indices
            .filter { entries[it].postingRequestId == postingRequestId }
            .sortedBy { entries[it].entryNumber }
            .map(::view)

    override fun findJournalEntry(
        organisationId: UUID,
        journalEntryId: UUID,
    ): JournalEntryView? = entryIds.indexOf(journalEntryId).takeIf { it >= 0 }?.let(::view)

    override fun findReversalOf(
        organisationId: UUID,
        journalEntryId: UUID,
    ): JournalEntryView? = if (journalEntryId in reversedJournalIds) view(0) else null

    override fun findPostingRequest(
        organisationId: UUID,
        postingRequestId: UUID,
    ): PostingRequestView? = requests.find { it.id == postingRequestId }?.let(::toRequestView)

    override fun findPostingRequestBySource(
        organisationId: UUID,
        sourceModule: String,
        sourceReference: String,
    ): PostingRequestView? =
        requests
            .find { it.sourceModule == sourceModule && it.sourceReference == sourceReference }
            ?.let(::toRequestView)

    override fun mappingSetExists(
        organisationId: UUID,
        mappingSetId: UUID,
    ): Boolean = false

    override fun findReplacementOf(
        organisationId: UUID,
        postingRequestId: UUID,
    ): PostingRequestView? =
        requests.find { it.correctsPostingRequestId == postingRequestId }?.let(::toRequestView)

    override fun listPostingRequestsForEntity(
        organisationId: UUID,
        sourceModule: String,
        sourceEntityType: String,
        sourceEntityId: UUID,
        beforeId: UUID?,
        pageSize: Int,
    ): List<PostingRequestView> = emptyList()

    override fun findJournalLines(
        organisationId: UUID,
        journalEntryId: UUID,
    ): List<JournalLineView> = emptyList()

    override fun findJournalEntriesForRequests(
        organisationId: UUID,
        postingRequestIds: Collection<UUID>,
    ): Map<UUID, JournalEntryView> =
        postingRequestIds
            .mapNotNull { findJournalEntryForRequest(organisationId, it) }
            .associateBy { it.postingRequestId }

    override fun findJournalLinesForEntries(
        organisationId: UUID,
        journalEntryIds: Collection<UUID>,
    ): Map<UUID, List<JournalLineView>> = emptyMap()

    override fun findReplacementIds(
        organisationId: UUID,
        postingRequestIds: Collection<UUID>,
    ): Map<UUID, UUID> = emptyMap()

    override fun findReversalIds(
        organisationId: UUID,
        journalEntryIds: Collection<UUID>,
    ): Map<UUID, UUID> = emptyMap()

    private fun toRequestView(stored: StoredRequest) =
        PostingRequestView(
            id = stored.id,
            organisationId = ORGANISATION_ID,
            branchId = BRANCH_ID,
            sourceModule = stored.sourceModule,
            sourceEntityType = stored.sourceEntityType,
            sourceEntityId = SOURCE_ID,
            sourceReference = stored.sourceReference,
            eventCode = stored.eventCode,
            status = stored.status,
            postingRuleVersionId = stored.postingRuleVersionId,
            correctsPostingRequestId = stored.correctsPostingRequestId,
            postingDate = TODAY,
            businessDate = TODAY,
            narrative = stored.narrative,
            postedAt = stored.postedAt,
            requestedBy = ACTOR_ID,
            correlationId = stored.correlationId,
            requestId = stored.requestId,
        )

    private fun view(index: Int): JournalEntryView {
        val entry = entries[index]
        return JournalEntryView(
            id = entryIds[index],
            organisationId = entry.organisationId,
            branchId = entry.branchId,
            postingRequestId = entry.postingRequestId,
            fiscalPeriodId = entry.fiscalPeriodId,
            entryNumber = entry.entryNumber,
            entryType = entry.entryType,
            reversesJournalEntryId = entry.reversesJournalEntryId,
            postingDate = entry.dates.postingDate,
            businessDate = entry.dates.businessDate,
            currencyCode = entry.currencyCode,
            functionalCurrencyCode = entry.functionalCurrencyCode,
            totalDebitFunctional = entry.totalDebitFunctional,
            lineCount = entry.lineCount,
            narrative = entry.narrative,
            postedAt = entry.postedAt,
            postedBy = entry.actorId,
        )
    }
}

internal class FakeNumberAllocator : JournalNumberAllocator {
    var next: Long? = 1
    var allocations = 0

    override fun nextEntryNumber(organisationId: UUID): Long? {
        val current = next ?: return null
        allocations++
        next = current + 1
        return current
    }
}
