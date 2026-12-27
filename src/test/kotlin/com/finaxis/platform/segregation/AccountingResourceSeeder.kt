package com.finaxis.platform.segregation

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestService
import com.finaxis.platform.accounting.application.RequestFiscalPeriodCloseCommand
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.manual.CreateManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ManualJournalDraftContent
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetDecisionCommand
import com.finaxis.platform.accounting.application.mapping.CreateAccountMappingSetCommand
import com.finaxis.platform.accounting.application.opening.OpeningLineInput
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.rates.ExchangeRateService
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceService
import com.finaxis.platform.accounting.application.rates.ProposeExchangeRateToleranceCommand
import com.finaxis.platform.accounting.application.rates.ProposeExchangeRatesCommand
import com.finaxis.platform.accounting.application.rates.ProposedExchangeRate
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleCommand
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.application.rules.PostingRuleVersionTransitionCommand
import com.finaxis.platform.accounting.application.rules.SubmitPostingRuleVersionCommand
import com.finaxis.platform.accounting.application.watch.BalanceWatchThresholdService
import com.finaxis.platform.accounting.application.watch.ProposeBalanceWatchThresholdCommand
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountResolution
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.ExchangeRateType
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.ReportingLineFixture
import com.finaxis.platform.accounting.support.ReportingLineFixture.LineRow
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.BALANCE_WATCH_THRESHOLD
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONTROL_ACCOUNT_RECONCILIATION_RUN
import com.finaxis.platform.jooq.tables.references.FX_REVALUATION_RUN
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
import com.finaxis.platform.jooq.tables.references.REPORTING_LINE
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants one row of each accounting resource kind of a seeded tenant (#514, decision K). The
 * tenant's administrator makes every application call, so each service is authorised by the real
 * checks; the accounting services are called as the application calls them, inside the request
 * context the accounting services reconcile against ([inAccountingContext]).
 *
 * Owner inserts, each commented where it is used, cover what a service cannot plant alone: the
 * fiscal year and period (as `ManualJournalFixture.openPeriodCovering` does), the ledger accounts
 * (as `JournalSchemaFixture.insertAccount` does), the control account (no sub-ledger provider bean
 * exists to reconcile against, so a run is evidence written as the owner), and the two evidence
 * rows (a reconciliation run and a zero-adjustment revaluation run, which the revaluation service
 * would post no journal for).
 */
class AccountingResourceSeeder(
    private val dsl: DSLContext,
    private val services: SeedingServices,
) {
    private val schema = JournalSchemaFixture(dsl)

    /** The accounting ids and text of one tenant, as [SegregationSeeder] merges them. */
    data class Seeded(
        val ids: Map<ResourceKind, UUID>,
        val values: Map<String, String>,
    )

    /**
     * Plants every accounting kind of [organisation], whose administrator is [admin] and whose
     * approver, holding only the approval codes, is [checker].
     */
    fun seed(
        organisation: UUID,
        admin: UUID,
        checker: UUID,
        branch: UUID,
        marker: String,
    ): Seeded {
        val businessDate = businessDateOf(organisation)
        val period = openPeriodCovering(organisation, businessDate)
        val cash = namedAccount(organisation, "1010", "ASSET", "$marker cash")
        val expense = namedAccount(organisation, "5010", "EXPENSE", "$marker expense")
        val control = controlAccount(organisation)
        val books = Books(organisation, admin, checker, branch, cash, expense).also(::classify)
        // Planted before the first journal: an opening is refused after any journal (ADR 0061 A8).
        val opening = openingBatch(books, marker)
        val appropriation = seedDraftAppropriation(dsl, appropriationSeed(books, period))
        val journal = postJournal(books, marker)
        val draft = draftManualJournal(books, marker)
        // A DRAFT account of the administrator: an amendment of it reaches the parent check.
        val draftAccount = draftGlAccount(books, marker)
        val rules = plantRules(books, marker, businessDate)
        val closeRequest = requestClose(books, period.periodId, marker)
        val rate = proposeRate(books, businessDate)
        val tolerance = proposeTolerance(books)
        val threshold = proposeThreshold(books)
        val mappingSet = draftMappingSet(books, marker)
        val chart = ChartTemplateSeed(dsl).plant(packOf(books), organisation, admin)
        val run = plantReconciliationRun(organisation, admin, control, businessDate)
        val revaluation = plantRevaluationRun(organisation, admin, period.periodId, period.endDate)
        val ids =
            mapOf(
                ResourceKind.FISCAL_YEAR to period.yearId,
                ResourceKind.FISCAL_PERIOD to period.periodId,
                ResourceKind.GL_ACCOUNT to cash,
                ResourceKind.DRAFT_GL_ACCOUNT to draftAccount,
                ResourceKind.CONTROL_ACCOUNT to control,
                ResourceKind.JOURNAL to journal.journalEntryId,
                ResourceKind.MANUAL_JOURNAL to draft,
                ResourceKind.POSTING_RULE to rules.rule,
                ResourceKind.POSTING_RULE_WITHOUT_VERSION to rules.probed,
                ResourceKind.EXPENSE_ACCOUNT to expense,
                ResourceKind.POSTING_RULE_VERSION to rules.version,
                ResourceKind.CLOSE_REQUEST to closeRequest,
                ResourceKind.EXCHANGE_RATE to rate,
                ResourceKind.EXCHANGE_RATE_TOLERANCE to tolerance,
                ResourceKind.BALANCE_WATCH_THRESHOLD to threshold,
                ResourceKind.RECONCILIATION_RUN to run,
                ResourceKind.FX_REVALUATION_RUN to revaluation,
                ResourceKind.ACCOUNT_MAPPING_SET to mappingSet,
                ResourceKind.OPENING_BATCH to opening,
                ResourceKind.SURPLUS_APPROPRIATION to appropriation,
            ) + plantApprovals(books, marker, businessDate).ids() + chart.ids()
        val values =
            mapOf(
                "entry_number" to entryNumberOf(journal),
                // The second account of the seeded journal and draft: a body probe can then name
                // two distinct tenant accounts (manual-journal lines and rule legs, Part 0 item 3).
                "expense_account_id" to expense.toString(),
                BUSINESS_DATE_KEY to businessDate.format(BUSINESS_DATE_FORMAT),
                // The seeded row versions the amend samples send (`ROW_VERSION_VALUES`).
                "manual_journal_row_version" to rowVersionOf(draft).toString(),
                "posting_rule_version_row_version" to rowVersionOf(rules.version).toString(),
                "account_mapping_set_row_version" to mappingSetRowVersionOf(mappingSet).toString(),
                "opening_batch_row_version" to openingBatchRowVersionOf(opening).toString(),
                "surplus_appropriation_row_version" to "0",
            ) + chart.values()
        classifyForStatements(dsl, books.organisation, packOf(books))
        return Seeded(ids = ids, values = values)
    }

    private fun controlAccount(organisation: UUID): UUID =
        schema.insertControlAccount(
            organisation,
            "2100",
            "LIABILITY",
            ControlSubledgerKind.SAVINGS_DEPOSITS,
        )

    /** The rules the probes read: one with no version in progress, and one with a version. */
    private data class Rules(
        val probed: UUID,
        val rule: UUID,
        val version: UUID,
    )

    private fun plantRules(
        books: Books,
        marker: String,
        businessDate: LocalDate,
    ): Rules {
        // The probed rule holds no version in progress: a create-version probe on a rule with a
        // DRAFT answers `posting_rule_version_in_progress` before its legs are read (item 2).
        val probed = createRule(books, marker, "SAVINGS-DEPOSIT-PROBE", "SAVINGS_DEPOSIT_PROBE")
        val rule = createRule(books, marker, "SAVINGS-DEPOSIT", "SAVINGS_DEPOSIT")
        return Rules(probed, rule, createRuleVersion(books, rule, businessDate))
    }

    /** The row version of the mapping set the seeder planted, as the amend sample sends it. */
    private fun mappingSetRowVersionOf(id: UUID): Long =
        checkNotNull(
            dsl
                .select(GL_ACCOUNT_MAPPING_SET.ROW_VERSION)
                .from(GL_ACCOUNT_MAPPING_SET)
                .where(GL_ACCOUNT_MAPPING_SET.ID.eq(id))
                .fetchOne(GL_ACCOUNT_MAPPING_SET.ROW_VERSION),
        )

    /** The ids the journal, draft and rule legs share: tenant, administrator and accounts. */
    private data class Books(
        val organisation: UUID,
        val admin: UUID,
        val checker: UUID,
        val branch: UUID,
        val cash: UUID,
        val expense: UUID,
    )

    /** The fiscal year and the OPEN period covering a date, and the period's last day. */
    private data class OpenPeriod(
        val yearId: UUID,
        val periodId: UUID,
        val endDate: LocalDate,
    )

    /** Opens the fiscal year and the OPEN period covering [date]. */
    private fun openPeriodCovering(
        organisation: UUID,
        date: LocalDate,
    ): OpenPeriod {
        // Owner insert, as ManualJournalFixture.openPeriodCovering: the application has no
        // fiscal-year call that starts from a bare business date.
        val now = OffsetDateTime.now()
        val yearId =
            dsl
                .insertInto(ACCOUNTING_FISCAL_YEAR)
                .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, organisation)
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY${date.year}")
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, "Financial year ${date.year}")
                .set(ACCOUNTING_FISCAL_YEAR.START_DATE, date.withDayOfYear(1))
                .set(ACCOUNTING_FISCAL_YEAR.END_DATE, date.withDayOfYear(date.lengthOfYear()))
                .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
                .returning(ACCOUNTING_FISCAL_YEAR.ID)
                .fetchOne()!!
                .id!!
        val periodId =
            dsl
                .insertInto(ACCOUNTING_FISCAL_PERIOD)
                .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, organisation)
                .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, yearId)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, date.monthValue)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "Period ${date.monthValue}")
                .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, date.withDayOfMonth(1))
                .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, date.withDayOfMonth(date.lengthOfMonth()))
                .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "OPEN")
                .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
                .returning(ACCOUNTING_FISCAL_PERIOD.ID)
                .fetchOne()!!
                .id!!
        return OpenPeriod(yearId, periodId, date.withDayOfMonth(date.lengthOfMonth()))
    }

    /** A postable, manual-posting account whose name carries [name] (the marker). */
    private fun namedAccount(
        organisation: UUID,
        code: String,
        accountClass: String,
        name: String,
    ): UUID {
        val id = schema.insertAccount(organisation, code, accountClass)
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.ACCOUNT_NAME, name)
            .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, true)
            .where(GL_ACCOUNT.ID.eq(id))
            .execute()
        return id
    }

    /** One balanced journal through the production engine, as a product module posts. */
    private fun postJournal(
        books: Books,
        marker: String,
    ): PostingReceipt {
        val legs =
            listOf(
                PostingLeg(books.expense, PostingSide.DEBIT, MonetaryAmount(AMOUNT, CURRENCY)),
                PostingLeg(books.cash, PostingSide.CREDIT, MonetaryAmount(AMOUNT, CURRENCY)),
            )
        val request =
            LedgerPostingRequest(
                context = AccountingContext(books.organisation, books.branch, books.admin),
                source =
                    AccountingSourceReference(
                        "savings",
                        "SAVINGS_DEPOSIT",
                        uuidV7(),
                        "$marker-journal",
                    ),
                eventCode = "SAVINGS_DEPOSIT",
                entryType = JournalEntryType.STANDARD,
                narrative = "$marker deposit",
                financialFacts = listOf(FinancialFact("AMOUNT", MonetaryAmount(AMOUNT, CURRENCY))),
            )
        return inAccountingContext(books.organisation, books.branch, books.admin) {
            // The engine's post joins a transaction the boundary owns (ADR 0047, ADR 0025).
            services.postings.execute("segregation seed journal") {
                services.engine.post(request) { ResolvedLegs(legs, null) }
            }
        }
    }

    /** The entry number of the journal [receipt] posted; a missing row fails, never "null". */
    private fun entryNumberOf(receipt: PostingReceipt): String =
        checkNotNull(
            dsl
                .select(JOURNAL_ENTRY.ENTRY_NUMBER)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ID.eq(receipt.journalEntryId))
                .fetchOne(JOURNAL_ENTRY.ENTRY_NUMBER),
        ) { "journal ${receipt.journalEntryId} has no entry number" }.toString()

    /** A DRAFT general-ledger account created through the chart service, as its administrator. */
    private fun draftGlAccount(
        books: Books,
        marker: String,
    ): UUID =
        inAccountingContext(books.organisation, books.branch, books.admin) {
            services.chart
                .create(
                    CreateGlAccountCommand(
                        organisationId = books.organisation,
                        actorId = books.admin,
                        code = AccountCode("1900"),
                        name = "$marker draft account",
                        accountClass = AccountClass.ASSET,
                        usage = AccountUsage.POSTABLE,
                    ),
                ).id
        }

    /**
     * A DRAFT opening batch of the administrator's, with one head-office line on the cash account:
     * a batch is judged only when submitted, so the draft need not balance (#520).
     */
    private fun openingBatch(
        books: Books,
        marker: String,
    ): UUID {
        val context = AccountingContext(books.organisation, books.branch, books.admin)
        return inAccountingContext(books.organisation, books.branch, books.admin) {
            val draft = services.openings.create(context, null, "$marker opening")
            services.openings
                .replaceLines(
                    context,
                    draft.id,
                    listOf(
                        OpeningLineInput(
                            lineNumber = 1,
                            accountId = books.cash,
                            branchId = null,
                            branchUnresolved = false,
                            side = PostingSide.DEBIT,
                            amount = LINE,
                            currencyCode = CURRENCY,
                            exchangeRate = null,
                            subledgerItemCount = null,
                        ),
                    ),
                    draft.rowVersion,
                ).id
        }
    }

    private fun openingBatchRowVersionOf(id: UUID): Long =
        checkNotNull(
            dsl
                .select(OPENING_BALANCE_BATCH.ROW_VERSION)
                .from(OPENING_BALANCE_BATCH)
                .where(OPENING_BALANCE_BATCH.ID.eq(id))
                .fetchOne(OPENING_BALANCE_BATCH.ROW_VERSION),
        )

    private fun appropriationSeed(
        books: Books,
        period: OpenPeriod,
    ) = AppropriationSeed(
        books.organisation,
        books.admin,
        books.cash,
        period.yearId,
        period.endDate,
    )

    /** A `DRAFT` manual journal whose title and narrative carry the marker. */
    private fun draftManualJournal(
        books: Books,
        marker: String,
    ): UUID {
        val content =
            ManualJournalDraftContent(
                title = "$marker adjustment",
                externalReference = null,
                narrative = "$marker correction",
                branchId = books.branch,
                transactionDate = null,
                valueDate = null,
                postingDate = null,
                lines =
                    listOf(
                        ManualJournalLine(
                            1,
                            books.expense,
                            PostingSide.DEBIT,
                            LINE,
                            CURRENCY,
                            "Expense",
                        ),
                        ManualJournalLine(2, books.cash, PostingSide.CREDIT, LINE, CURRENCY, null),
                    ),
            )
        return inAccountingContext(books.organisation, books.branch, books.admin) {
            services.manualJournals
                .create(
                    CreateManualJournalCommand(
                        AccountingContext(books.organisation, books.branch, books.admin),
                        content,
                    ),
                ).id
        }
    }

    private fun createRule(
        books: Books,
        marker: String,
        code: String,
        eventCode: String,
    ): UUID =
        inAccountingContext(books.organisation, books.branch, books.admin) {
            services.postingRules
                .createRule(
                    CreatePostingRuleCommand(
                        organisationId = books.organisation,
                        actorId = books.admin,
                        code = code,
                        name = "$marker rule",
                        selector = PostingRuleSelector(eventCode, null, null),
                    ),
                ).id
        }

    /** The row version of a manual journal or a posting rule version the seeder planted. */
    private fun rowVersionOf(id: UUID): Long =
        checkNotNull(
            dsl
                .select(MANUAL_JOURNAL.ROW_VERSION)
                .from(MANUAL_JOURNAL)
                .where(MANUAL_JOURNAL.ID.eq(id))
                .fetchOne(MANUAL_JOURNAL.ROW_VERSION)
                ?: dsl
                    .select(POSTING_RULE_VERSION.ROW_VERSION)
                    .from(POSTING_RULE_VERSION)
                    .where(POSTING_RULE_VERSION.ID.eq(id))
                    .fetchOne(POSTING_RULE_VERSION.ROW_VERSION),
        ) { "no row version for $id" }

    /** A `DRAFT` version of [rule]: a debit and a credit of the whole amount, both fixed. */
    private fun createRuleVersion(
        books: Books,
        rule: UUID,
        from: LocalDate,
    ): UUID {
        val legs =
            listOf(
                PostingRuleLeg(
                    1,
                    PostingSide.DEBIT,
                    LegAccount.Fixed(books.cash),
                    "PRINCIPAL",
                    BigDecimal("100"),
                    false,
                    null,
                ),
                PostingRuleLeg(
                    2,
                    PostingSide.CREDIT,
                    LegAccount.Fixed(books.expense),
                    "PRINCIPAL",
                    BigDecimal("100"),
                    false,
                    null,
                ),
            )
        return inAccountingContext(books.organisation, books.branch, books.admin) {
            services.postingRules
                .createVersion(
                    CreatePostingRuleVersionCommand(
                        organisationId = books.organisation,
                        actorId = books.admin,
                        ruleId = rule,
                        effectiveFrom = from,
                        legs = legs,
                    ),
                ).id
        }
    }

    /** A `PENDING` request to close the open period (never approved here). */
    private fun requestClose(
        books: Books,
        period: UUID,
        marker: String,
    ): UUID =
        inAccountingContext(books.organisation, books.branch, books.admin) {
            services.closeRequests
                .request(
                    RequestFiscalPeriodCloseCommand(
                        FiscalPeriodKey(books.organisation, period),
                        books.admin,
                        "$marker month end",
                    ),
                ).id
        }

    /** A `PENDING` daily USD rate on the business date. */
    private fun proposeRate(
        books: Books,
        date: LocalDate,
    ): UUID =
        inAccountingContext(books.organisation, books.branch, books.admin) {
            services.exchangeRates
                .propose(
                    ProposeExchangeRatesCommand(
                        books.organisation,
                        books.admin,
                        listOf(
                            ProposedExchangeRate("USD", ExchangeRateType.DAILY, date, RATE),
                        ),
                    ),
                ).single()
                .id
        }

    /** A `PENDING` tenant-default tolerance (no currency). */
    private fun proposeTolerance(books: Books): UUID =
        inAccountingContext(books.organisation, books.branch, books.admin) {
            services.tolerances
                .propose(
                    ProposeExchangeRateToleranceCommand(
                        books.organisation,
                        books.admin,
                        null,
                        TOLERANCE_BPS,
                        0,
                    ),
                ).id
        }

    /**
     * One return-line classification of the cash account, written as the owner, on a line of the
     * tenants' pack that both tenants share (#521). The line is planted once per database.
     */
    private fun classify(books: Books) {
        val packId = packOf(books)
        val lineId =
            dsl
                .select(REPORTING_LINE.ID)
                .from(REPORTING_LINE)
                .where(REPORTING_LINE.PACK_ID.eq(packId))
                .and(REPORTING_LINE.STATEMENT_CODE.eq(SEGREGATION_STATEMENT))
                .fetchOne(REPORTING_LINE.ID)
                ?: ReportingLineFixture(dsl).line(
                    LineRow(
                        packId = packId,
                        scheme = "RETURN_LINE",
                        statementCode = SEGREGATION_STATEMENT,
                    ),
                )
        ReportingLineFixture.classification(
            dsl,
            books.organisation,
            books.cash,
            lineId,
            "RETURN_LINE" to SEGREGATION_STATEMENT,
        )
    }

    private fun packOf(books: Books): UUID =
        checkNotNull(
            dsl
                .select(ORGANISATION_REGULATORY_BINDING.PACK_ID)
                .from(ORGANISATION_REGULATORY_BINDING)
                .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(books.organisation))
                .fetchOne(ORGANISATION_REGULATORY_BINDING.PACK_ID),
        )

    /**
     * A `PENDING` suspense threshold. Its proposer is then rewritten to the checker as the owner:
     * the list of pending approvals hides a caller's own proposals, and the control calls it as
     * the administrator, who made every other pending record.
     */
    private fun proposeThreshold(books: Books): UUID =
        inAccountingContext(books.organisation, books.branch, books.admin) {
            services.thresholds
                .propose(
                    ProposeBalanceWatchThresholdCommand(
                        books.organisation,
                        books.admin,
                        BalanceWatchKind.SUSPENSE,
                        THRESHOLD,
                    ),
                ).id
        }.also { id ->
            dsl
                .update(BALANCE_WATCH_THRESHOLD)
                .set(BALANCE_WATCH_THRESHOLD.PROPOSED_BY, books.checker)
                .where(BALANCE_WATCH_THRESHOLD.ID.eq(id))
                .execute()
        }

    /** The approved mapping set and the rule version the approval routes are probed through. */
    private data class Approvals(
        val mappingSet: UUID,
        val submittable: UUID,
    ) {
        /** The approval kinds the seeder reports, for the preview, dry-run and submit routes. */
        fun ids(): Map<ResourceKind, UUID> =
            mapOf(
                ResourceKind.APPROVED_ACCOUNT_MAPPING_SET to mappingSet,
                ResourceKind.SUBMITTABLE_POSTING_RULE_VERSION to submittable,
            )
    }

    /**
     * Plants the approved mapping set and a rule for `SEGREGATION_PROBE` whose version is approved,
     * for the preview, dry-run and submit routes (#519), and a rule for `SEGREGATION_SUBMIT` whose
     * version stays DRAFT for the submit route. Its own rule, so no other route's version moves.
     */
    private fun plantApprovals(
        books: Books,
        marker: String,
        businessDate: LocalDate,
    ): Approvals {
        val mappingSet = approvedMappingSet(books, marker)
        val probeRule = createRule(books, marker, "SEGREGATION-PROBE", "SEGREGATION_PROBE")
        val probeVersion = createRuleVersion(books, probeRule, businessDate)
        approveRuleVersion(books, probeVersion, mappingSet)
        val submitRule = createRule(books, marker, "SEGREGATION-SUBMIT", "SEGREGATION_SUBMIT")
        val submittable = createRuleVersion(books, submitRule, businessDate)
        return Approvals(mappingSet, submittable)
    }

    /**
     * An APPROVED mapping set: proposed by the administrator and approved by the checker, as the
     * maker-checker rule requires (the checker is never the submitter).
     */
    private fun approvedMappingSet(
        books: Books,
        marker: String,
    ): UUID {
        val id =
            inAccountingContext(books.organisation, books.branch, books.admin) {
                services.mappingSets
                    .create(
                        CreateAccountMappingSetCommand(
                            organisationId = books.organisation,
                            actorId = books.admin,
                            code = "SEGOK-${marker.filter { it.isLetterOrDigit() }.uppercase()}",
                            name = "$marker approved mapping set",
                            description = null,
                            mappings = approvedMappings(schema, books.organisation, books.cash),
                        ),
                    ).id
            }
        inAccountingContext(books.organisation, books.branch, books.admin) {
            services.mappingSets.submit(
                AccountMappingSetDecisionCommand(books.organisation, books.admin, id),
            )
        }
        inAccountingContext(books.organisation, books.branch, books.checker) {
            services.mappingSets.approve(
                AccountMappingSetDecisionCommand(books.organisation, books.checker, id),
            )
        }
        return id
    }

    /**
     * Submits [version] through [mappingSet] as the administrator, then approves it as the checker.
     */
    private fun approveRuleVersion(
        books: Books,
        version: UUID,
        mappingSet: UUID,
    ) {
        inAccountingContext(books.organisation, books.branch, books.admin) {
            services.postingRules.submit(
                SubmitPostingRuleVersionCommand(
                    organisationId = books.organisation,
                    actorId = books.admin,
                    versionId = version,
                    previewFacts =
                        listOf(
                            FinancialFact("PRINCIPAL", MonetaryAmount(AMOUNT, CURRENCY)),
                        ),
                    mappingSetId = mappingSet,
                ),
            )
        }
        inAccountingContext(books.organisation, books.branch, books.checker) {
            services.postingRules.approve(
                PostingRuleVersionTransitionCommand(books.organisation, books.checker, version),
            )
        }
    }

    /**
     * A `DRAFT` account-role mapping set mapping the `CASH` role to the cash account (#518). A
     * draft is the state an amendment reaches, and it is created through the application's own
     * service.
     */
    private fun draftMappingSet(
        books: Books,
        marker: String,
    ): UUID =
        inAccountingContext(books.organisation, books.branch, books.admin) {
            services.mappingSets
                .create(
                    CreateAccountMappingSetCommand(
                        organisationId = books.organisation,
                        actorId = books.admin,
                        code = "SEG-${marker.filter { it.isLetterOrDigit() }.uppercase()}",
                        name = "$marker mapping set",
                        description = null,
                        mappings = listOf(AccountMapping(AccountRole.CASH, books.cash)),
                    ),
                ).id
        }

    /**
     * A `MATCHED` reconciliation run on the control account, written as the owner: production has
     * no sub-ledger provider bean to reconcile against, so the service cannot plant one.
     */
    private fun plantReconciliationRun(
        organisation: UUID,
        admin: UUID,
        control: UUID,
        date: LocalDate,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(CONTROL_ACCOUNT_RECONCILIATION_RUN)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.ORGANISATION_ID, organisation)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.GL_ACCOUNT_ID, control)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.CONTROL_SUBLEDGER_KIND, "SAVINGS_DEPOSITS")
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.AS_OF_DATE, date)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.CURRENCY_CODE, CURRENCY)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.GL_BALANCE, BigDecimal.ZERO)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.SUBLEDGER_BALANCE, BigDecimal.ZERO)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.TOLERANCE, BigDecimal.ZERO)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.STATUS, "MATCHED")
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.PROVIDER, "segregation-seed")
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.CREATED_AT, now)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.CREATED_BY, admin)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.UPDATED_AT, now)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.UPDATED_BY, admin)
            .returning(CONTROL_ACCOUNT_RECONCILIATION_RUN.ID)
            .fetchOne()!!
            .id!!
    }

    /**
     * A revaluation run with no adjusted line, written as the owner: the run service posts a
     * journal only for a foreign monetary position, which the seed does not carry, so the run is
     * the evidence row alone (`journals_posted` 0, which `chk_fx_revaluation_run_journals` allows).
     *
     * The revaluation date is the period's last day, as the real service writes it. A run on a
     * period that has not ended yet would be a seed-only state the service never produces.
     */
    private fun plantRevaluationRun(
        organisation: UUID,
        admin: UUID,
        period: UUID,
        periodEnd: LocalDate,
    ): UUID =
        dsl
            .insertInto(FX_REVALUATION_RUN)
            .set(FX_REVALUATION_RUN.ORGANISATION_ID, organisation)
            .set(FX_REVALUATION_RUN.FISCAL_PERIOD_ID, period)
            .set(FX_REVALUATION_RUN.RUN_NUMBER, 1)
            .set(FX_REVALUATION_RUN.REVALUATION_DATE, periodEnd)
            .set(FX_REVALUATION_RUN.FUNCTIONAL_CURRENCY_CODE, CURRENCY)
            .set(FX_REVALUATION_RUN.LINES_CONSIDERED, 0)
            .set(FX_REVALUATION_RUN.LINES_ADJUSTED, 0)
            .set(FX_REVALUATION_RUN.JOURNALS_POSTED, 0)
            .set(FX_REVALUATION_RUN.CREATED_AT, OffsetDateTime.now())
            .set(FX_REVALUATION_RUN.CREATED_BY, admin)
            .returning(FX_REVALUATION_RUN.ID)
            .fetchOne()!!
            .id!!

    private fun businessDateOf(organisation: UUID): LocalDate =
        dsl
            .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
            .from(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
            .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
            ?: error("the tenant $organisation has no business date")

    /**
     * Runs [block] inside the request context the accounting services reconcile the caller's
     * claim against: the tenant, its head office and the administrator.
     */
    private fun <T> inAccountingContext(
        organisation: UUID,
        branch: UUID,
        actor: UUID,
        block: () -> T,
    ): T =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(organisation),
                branch = BranchContext(branch),
                actor = ActorContext(actor, null, null, null),
            ),
        ) { withRequestContext(block) }

    private companion object {
        const val CURRENCY = "KES"
        val AMOUNT: BigDecimal = BigDecimal("500.00")
        val LINE: BigDecimal = BigDecimal("100.00")
        val RATE: BigDecimal = BigDecimal("129.5")
        const val SEGREGATION_STATEMENT = "SEG_LINE"
        const val TOLERANCE_BPS = 100
        val THRESHOLD: BigDecimal = BigDecimal("1000000")
    }
}
