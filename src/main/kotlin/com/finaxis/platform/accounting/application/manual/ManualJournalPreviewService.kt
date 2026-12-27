package com.finaxis.platform.accounting.application.manual

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.ExpectedRefusal
import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.GlAccountNameLookup
import com.finaxis.platform.accounting.application.GlAccountPostingPolicy
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.PostingPeriodResolver
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.ledger.DeclaredRateChecks
import com.finaxis.platform.accounting.application.ledger.LegConversion
import com.finaxis.platform.accounting.application.ledger.PostingLegsPolicy
import com.finaxis.platform.accounting.application.ledger.SettleOptions
import com.finaxis.platform.accounting.application.ledger.SettledLegs
import com.finaxis.platform.accounting.application.ledger.SettlementCarrying
import com.finaxis.platform.accounting.application.ledger.SettlementCarryingReader
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.ManualJournal
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * What a manual journal would post, before anyone approves it.
 *
 * It settles the draft's lines with what the engine settles them with ([PostingLegsPolicy], the
 * declared-rate check and [SettlementCarrying]), so the maker and the checker see a settlement's
 * realised gain or loss, and an over-settlement or a rate outside the tolerance is told and not
 * met. It takes no lock and writes nothing: the balances, rates and accounts are read as they
 * stand, and the approval judges them again.
 */
@Service
@Suppress("LongParameterList")
class ManualJournalPreviewService(
    private val journals: ManualJournalStore,
    private val accounts: GlAccountStore,
    private val accountNames: GlAccountNameLookup,
    private val tenants: AccountingTenantLookup,
    private val permissions: AccountingPermissionGuard,
    private val periods: PostingPeriodResolver,
    private val rateChecks: DeclaredRateChecks,
    private val carrying: SettlementCarryingReader,
    private val snapshots: SnapshotIsolationGuard,
) {
    /**
     * The lines [journalId] would post as the books stand, or its own lines with what stops them.
     *
     * At most two problems are told at once: where the journal would post (its dates, period and
     * branch), and the first thing wrong with its lines, because the lines have one validator and
     * it stops at the first defect, as the posting does. Only a draft or a journal waiting for
     * approval has a preview; a posted one has its journal.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun preview(
        organisationId: UUID,
        journalId: UUID,
        actorId: UUID,
    ): ManualJournalPreview {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.JOURNAL_VIEW,
        )
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Previewing a manual journal",
        )
        val journal = previewable(organisationId, journalId)
        val currency =
            tenants.functionalCurrencyOf(organisationId)
                ?: throw ConflictException(
                    code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                    safeDetail = "The organisation has no functional currency.",
                )
        val entered =
            journals
                .findLines(organisationId, journalId)
                .map(ManualJournalLineConversion::toLeg)
        val problems = mutableListOf<ExpectedRefusal>()
        telling(problems) { requirePlace(journal) }
        val settled = telling(problems) { settle(journal, entered, currency) }
        val lines = settled?.legs ?: entered
        return ManualJournalPreview(
            functionalCurrencyCode = currency,
            lines =
                lines.mapIndexed { index, leg ->
                    ManualJournalPreviewLine(index + 1, leg, addedOnPosting = index >= entered.size)
                },
            totalDebit = settled?.totalDebit,
            totalCredit = settled?.totalCredit,
            accountNames = accountNames.find(organisationId, lines.map { it.accountId }.distinct()),
            problems = problems.distinct(),
        )
    }

    private fun previewable(
        organisationId: UUID,
        journalId: UUID,
    ): ManualJournal {
        val journal =
            journals.find(organisationId, journalId)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.MANUAL_JOURNAL_NOT_FOUND,
                    safeDetail = "The manual journal does not exist.",
                )
        if (journal.status !in PREVIEWABLE) {
            throw ConflictException(
                code = PostingErrorCodes.MANUAL_JOURNAL_TRANSITION_NOT_ALLOWED,
                safeDetail = "A ${journal.status} manual journal has nothing left to post.",
            )
        }
        return journal
    }

    /** Runs [act], or adds what it refused to [problems] and answers null. */
    private fun <T> telling(
        problems: MutableList<ExpectedRefusal>,
        act: () -> T,
    ): T? =
        try {
            act()
        } catch (refusal: ApplicationException) {
            problems += ExpectedRefusal.of(refusal)
            null
        }

    /** The journal's dates, the period they fall in and its branch, as a posting now needs them. */
    private fun requirePlace(journal: ManualJournal) {
        periods.requireAdmissible(
            journal.organisationId,
            PostingDateRequest(
                transactionDate = journal.transactionDate,
                valueDate = journal.valueDate,
                postingDate = journal.postingDate,
            ),
        )
        val branchId = journal.branchId
        if (branchId != null && !tenants.isBranchPostable(journal.organisationId, branchId)) {
            throw ConflictException(
                code = PostingErrorCodes.BRANCH_NOT_POSTABLE,
                safeDetail = "The branch is not in a state that permits financial activity.",
            )
        }
    }

    private fun settle(
        journal: ManualJournal,
        legs: List<PostingLeg>,
        currency: String,
    ): SettledLegs {
        val organisationId = journal.organisationId
        val accountOf = accountsOf(organisationId, legs)
        val converted =
            PostingLegsPolicy.settle(
                legs,
                currency,
                LegConversion.DECLARED,
                accountOf,
                SettleOptions(
                    rateCheck =
                        rateChecks.forLegs(
                            organisationId,
                            JournalEntryType.MANUAL,
                            legs,
                            currency,
                            journal.postingDate,
                        ),
                    entryType = JournalEntryType.MANUAL,
                ),
            )
        if (!SettlementCarrying.anyFlagged(legs)) {
            return converted
        }
        return SettlementCarrying.restate(
            converted,
            currency,
            organisationId,
            journal.branchId,
            postingDateOf(journal),
            accountOf,
            // The holder of the designation may still wait for approval, which the posting refuses.
            accounts
                .findDesignated(organisationId, GlAccountDesignation.FX_REALISED)
                ?.also(GlAccountPostingPolicy::requirePostable),
            carrying,
        )
    }

    /** Each account once; every one of them must have opted into manual journals. */
    private fun accountsOf(
        organisationId: UUID,
        legs: List<PostingLeg>,
    ): (UUID) -> GlAccount? {
        val byId =
            legs
                .map { it.accountId }
                .distinct()
                .mapNotNull { accounts.findById(organisationId, it) }
                .onEach(GlAccountPostingPolicy::requireManualPostingAllowed)
                .associateBy { it.id }
        return byId::get
    }

    /** The day a settlement's balance is read on: the draft's own, or today while it has none. */
    private fun postingDateOf(journal: ManualJournal): LocalDate =
        journal.postingDate
            ?: periods.resolveDates(journal.organisationId, PostingDateRequest()).postingDate

    private companion object {
        val PREVIEWABLE = setOf(ManualJournalStatus.DRAFT, ManualJournalStatus.PENDING_APPROVAL)
    }
}

/**
 * A manual journal as it would post. [lines] are its own lines, unsettled and with no totals, when
 * [problems] says that they could not be settled.
 */
data class ManualJournalPreview(
    val functionalCurrencyCode: String,
    val lines: List<ManualJournalPreviewLine>,
    val totalDebit: BigDecimal?,
    val totalCredit: BigDecimal?,
    val accountNames: Map<UUID, GlAccountName>,
    val problems: List<ExpectedRefusal>,
)

/** One line; [addedOnPosting] is true for the realised line that nobody entered. */
data class ManualJournalPreviewLine(
    val lineNumber: Int,
    val leg: PostingLeg,
    val addedOnPosting: Boolean,
)
