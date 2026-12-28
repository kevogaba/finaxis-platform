package com.finaxis.platform.accounting.application.posting

/**
 * Stable public error codes accounting supplies to the shared
 * [com.finaxis.platform.common.application.ApplicationException] family, so accounting failures
 * surface through the existing RFC 9457 problem contract without a parallel exception hierarchy.
 * That family is sealed, so accounting reuses it rather than extending it.
 */
object PostingErrorCodes {
    /** No active organisation, branch and actor context is installed. */
    const val NO_ACTIVE_CONTEXT = "accounting.no_active_context"

    /**
     * A system-actor sentinel attempted an act a person must perform (#364): closing a period,
     * approving or deactivating an account, or being the checker of any maker-checker pair.
     */
    const val SYSTEM_ACTOR_REFUSED = "accounting.system_actor_refused"

    /** Amending or submitting a `DRAFT` general-ledger account is its author's act alone (#364). */
    const val GL_ACCOUNT_NOT_THE_MAKER = "accounting.gl_account_not_the_maker"

    /** An account that still has a live child account cannot be deactivated (#368). */
    const val GL_ACCOUNT_HAS_CHILDREN = "accounting.gl_account_has_children"

    /** An account that a manual-journal draft still names cannot be deactivated (#368). */
    const val GL_ACCOUNT_HAS_OPEN_DRAFTS = "accounting.gl_account_has_open_drafts"

    /**
     * An account that still carries a balance in any `(branch, currency)` series cannot be
     * deactivated (#368): per series, so offsetting branches do not let it through.
     */
    const val GL_ACCOUNT_HAS_OPEN_POSITION = "accounting.gl_account_has_open_position"

    /**
     * An `FX_ROUNDING` designation on an account that cannot carry a rounding residue (`V48`, ADR
     * 0050 decision 6): the account must be `INCOME` or `EXPENSE`, `POSTABLE`, not a control
     * account, allow manual posting and be in the tenant's functional currency.
     */
    const val GL_ACCOUNT_DESIGNATION_INVALID = "accounting.gl_account_designation_invalid"

    /**
     * Another live account of the tenant already holds that designation
     * (`uq_gl_account_designation`, `V48`): one account per designation per tenant, a `CANCELLED`
     * draft not counting.
     */
    const val GL_ACCOUNT_DESIGNATION_TAKEN = "accounting.gl_account_designation_taken"

    /**
     * The tenant's `FX_ROUNDING` account cannot be deactivated (ADR 0050 decision 6): a
     * cross-currency manual journal posts its rounding residue there.
     */
    const val FX_ROUNDING_ACCOUNT_IN_USE = "accounting.fx_rounding_account_in_use"

    /**
     * The tenant's `FX_REVALUATION` account cannot be deactivated (ADR 0055 decision 4): a
     * period-end revaluation books its net gain or loss there.
     */
    const val FX_REVALUATION_ACCOUNT_IN_USE = "accounting.fx_revaluation_account_in_use"

    /**
     * A line on the tenant's `FX_REVALUATION` account in a journal that is not a revaluation, its
     * reversal or a year-end close, or a posting rule that names the account (ADR 0055 decision
     * 4): only a revaluation books to it, and `manual_posting_allowed = false` stops no rule.
     */
    const val FX_REVALUATION_ACCOUNT_RESTRICTED =
        "accounting.fx_revaluation_account_restricted"

    /**
     * The tenant's `FX_REALISED` account cannot be deactivated (ADR 0058 decision 7): a
     * settlement's derived realised line books its gain or loss there.
     */
    const val FX_REALISED_ACCOUNT_IN_USE = "accounting.fx_realised_account_in_use"

    /**
     * A line on the tenant's `FX_REALISED` account in a journal that is not the reversal of a
     * settlement, or a posting rule that names the account (ADR 0058 decision 7): only the
     * engine's derived line posts there, and `manual_posting_allowed = false` stops no rule.
     */
    const val FX_REALISED_ACCOUNT_RESTRICTED = "accounting.fx_realised_account_restricted"

    /**
     * A line is flagged as a settlement and the tenant has no live `FX_REALISED` account to book
     * the realised gain or loss to (ADR 0058 decision 7). Refused at submission and at posting.
     */
    const val FX_REALISED_ACCOUNT_MISSING = "accounting.fx_realised_account_missing"

    /**
     * The tenant's `RETAINED_EARNINGS` account cannot be deactivated (ADR 0059 decision 3): the
     * year-end close books the year's earnings there.
     */
    const val RETAINED_EARNINGS_ACCOUNT_IN_USE = "accounting.retained_earnings_account_in_use"

    /**
     * The tenant's `INTER_BRANCH` account cannot be deactivated (ADR 0061 A1): a posting that spans
     * branches books its balancing line there.
     */
    const val INTER_BRANCH_ACCOUNT_IN_USE = "accounting.inter_branch_account_in_use"

    /**
     * A line on the tenant's `INTER_BRANCH` account in a journal that is not a reversal (ADR 0061
     * A1): only the engine's balancing line, which a posting that spans branches writes, and the
     * reversal that mirrors it may name the account.
     */
    const val INTER_BRANCH_ACCOUNT_RESTRICTED = "accounting.inter_branch_account_restricted"

    /**
     * A posting across branches has no leg in the request's own branch (or the request has none to
     * name), so it would have no primary journal (#519, ADR 0061 R2).
     */
    const val INTER_BRANCH_ORIGIN_REQUIRED = "accounting.inter_branch_origin_required"

    /** Only a standard posting or a reversal may span branches (#519, ADR 0061 B2). */
    const val INTER_BRANCH_ENTRY_TYPE_NOT_SUPPORTED =
        "accounting.inter_branch_entry_type_not_supported"

    /**
     * A posting across branches needs the tenant's `INTER_BRANCH` account to book each branch's
     * difference to, and the tenant has none (#519, ADR 0061 A1).
     */
    const val INTER_BRANCH_ACCOUNT_MISSING = "accounting.inter_branch_account_missing"

    /**
     * The tenant's `INTER_BRANCH` account does not net to zero at the period's end, so a posting
     * across branches has left a branch's share unbalanced by another (#519, R5). Refused by the
     * close guard; the detail names no amount.
     */
    const val INTER_BRANCH_NOT_ZERO = "accounting.inter_branch_not_zero"

    /**
     * The final period of a fiscal year cannot be closed because the tenant has no `ACTIVE`
     * retained-earnings account to book the year's earnings to (ADR 0059 decision 5).
     */
    const val RETAINED_EARNINGS_ACCOUNT_MISSING = "accounting.retained_earnings_account_missing"

    /**
     * The final period of a fiscal year cannot be closed while another period of the year is not
     * `CLOSED` or `LOCKED` (ADR 0059 decision 5).
     */
    const val FISCAL_YEAR_HAS_OPEN_PERIOD = "accounting.fiscal_year_has_open_period"

    /**
     * A new fiscal year does not fit the `financial_year_start` of the tenant's regulatory pack
     * (ADR 0061 D9, A3).
     */
    const val FISCAL_YEAR_NOT_STATUTORY = "accounting.fiscal_year_not_statutory"

    /**
     * A period of a fiscal year whose final period is `CLOSED` or `LOCKED` cannot be reopened;
     * reopen the final period first (ADR 0059 decision 7).
     */
    const val FISCAL_YEAR_CLOSED = "accounting.fiscal_year_closed"

    /**
     * The final period of a year cannot be reopened while a later fiscal year has a `CLOSED` or
     * `LOCKED` period; reopen the years in reverse order (ADR 0059 decision 7).
     */
    const val FISCAL_YEAR_FOLLOWED_BY_CLOSED_YEAR = "accounting.fiscal_year_followed_by_closed_year"

    /**
     * A year-end `CLOSING` journal is never reversed (ADR 0059 decision 4); a reopen and a
     * re-close post only what is left.
     */
    const val CLOSING_JOURNAL_NOT_REVERSIBLE = "accounting.closing_journal_not_reversible"

    /**
     * An opening journal (`V71`, #520, ADR 0061 D5) is reversed only as the whole batch it belongs
     * to, through `opening_balance.reverse`; `journal.reverse` refuses one journal of it.
     */
    const val OPENING_JOURNAL_NOT_REVERSIBLE = "accounting.opening_journal_not_reversible"

    /**
     * The journal belongs to a product module that reverses its own (#554): reversing the journal
     * alone would leave the module's balances as they were.
     */
    const val MODULE_JOURNAL_NOT_REVERSIBLE = "accounting.module_journal_not_reversible"

    /**
     * An opening batch has a control-account line and no product module answers for that control
     * class yet (`V71`, #520, ADR 0061 B5). The refusal names no account.
     */
    const val OPENING_SUBLEDGER_DETAIL_UNAVAILABLE =
        "accounting.opening_subledger_detail_unavailable"

    /**
     * A control-account line of an opening batch does not agree with the owning module's detail
     * for the batch, by account, branch, currency, amount or item count (`V71`, #520). The detail
     * names the account code, never an amount.
     */
    const val OPENING_SUBLEDGER_DETAIL_MISMATCH = "accounting.opening_subledger_detail_mismatch"

    /** An opening batch holds no line (`V71`, #520). */
    const val OPENING_BATCH_EMPTY = "accounting.opening_batch_empty"

    /** An opening batch holds more lines than the bound (`V71`, #520, ADR 0061 D4). */
    const val OPENING_BATCH_TOO_LARGE = "accounting.opening_batch_too_large"

    /** The opening batch was not found in the tenant (`V71`, #520). */
    const val OPENING_BATCH_NOT_FOUND = "accounting.opening_batch_not_found"

    /** Only the batch's maker may change it, submit it or withdraw it (`V71`, #520). */
    const val OPENING_BATCH_NOT_THE_MAKER = "accounting.opening_batch_not_the_maker"

    /** The batch is not a draft, so its lines and date may not change (`V71`, #520). */
    const val OPENING_BATCH_NOT_EDITABLE = "accounting.opening_batch_not_editable"

    /** The batch changed since the caller read it: the row version does not match (`V71`). */
    const val OPENING_BATCH_STALE = "accounting.opening_batch_stale"

    /** The tenant already holds an open batch: one per tenant at a time (`V71`, #520). */
    const val OPENING_BATCH_EXISTS = "accounting.opening_batch_exists"

    /** The opening date is not before the tenant's business date (`V71`, ADR 0061 A8). */
    const val OPENING_DATE_NOT_BEFORE_BUSINESS_DATE =
        "accounting.opening_date_not_before_business_date"

    /** A journal other than an opening exists: the tenant has begun trading (`V71`, ADR 0061). */
    const val OPENING_AFTER_FIRST_JOURNAL = "accounting.opening_after_first_journal"

    /** A CSV file has a problem on at least one row; no row is kept (`V71`, #520). */
    const val OPENING_IMPORT_INVALID = "accounting.opening_import_invalid"

    /** A JSON line set has a problem on at least one line; nothing is kept (`V71`, #520). */
    const val OPENING_LINES_INVALID = "accounting.opening_lines_invalid"

    /** The functional currency changed since the batch was prepared (`V71`, #520). */
    const val OPENING_CURRENCY_CHANGED = "accounting.opening_currency_changed"

    /** The batch's debits and credits differ in functional currency (`V71`, #520). */
    const val OPENING_BATCH_UNBALANCED = "accounting.opening_batch_unbalanced"

    /** The person who prepared a batch may not approve it (`V71`, #520, ADR 0061 B4). */
    const val OPENING_BATCH_SELF_APPROVAL = "accounting.opening_batch_self_approval"

    /** Rejecting an opening batch needs a reason (`V71`, #520). */
    const val OPENING_REJECT_REASON_REQUIRED = "accounting.opening_reject_reason_required"

    /** Reversing an opening needs a reason (`V71`, #520, ADR 0061 D5). */
    const val OPENING_REVERSAL_REASON_REQUIRED = "accounting.opening_reversal_reason_required"

    /** The person who approved a batch may not reverse it (`V71`, #520). */
    const val OPENING_BATCH_SELF_REVERSAL = "accounting.opening_batch_self_reversal"

    /** The batch is not in a state the act applies to (`V71`, #520, ADR 0061 W3). */
    const val OPENING_BATCH_TRANSITION_NOT_ALLOWED =
        "accounting.opening_batch_transition_not_allowed"

    /** The batch's description is over the bound of 500 characters (`V71`, #520). */
    const val OPENING_DESCRIPTION_TOO_LONG = "accounting.opening_description_too_long"

    /**
     * The year-end close of one branch scope would exceed the journal-size bound (ADR 0059 owner
     * question 5): nothing posts.
     */
    const val YEAR_END_CLOSE_SCOPE_TOO_LARGE = "accounting.year_end_close_scope_too_large"

    /**
     * A flagged settlement line that does not reduce the position it names (ADR 0058 decision 2):
     * its account is not a foreign monetary account, it moves the own-currency balance away from
     * zero, or it exceeds the balance. Names no amount; an over-settlement is two lines.
     */
    const val SETTLEMENT_NOT_REDUCING = "accounting.settlement_not_reducing"

    /**
     * More than one flagged line on one account in a journal (ADR 0058 decision 2): after one
     * proportional reduction the carrying rate shifts by the rounding, so the caller sums them.
     */
    const val SETTLEMENT_LINES_NOT_COMBINED = "accounting.settlement_lines_not_combined"

    /**
     * A flagged settlement whose carrying value rounds to zero, or whose position carries a
     * functional value of the wrong sign (ADR 0058 decision 3): it cannot be a restated line,
     * because a line never carries a zero functional amount. The caller posts it as an ordinary
     * line and the next revaluation run clears the residue. Names no amount.
     */
    const val SETTLEMENT_CARRYING_VALUE_ZERO = "accounting.settlement_carrying_value_zero"

    /**
     * An account that is not an `ASSET` or a `LIABILITY` flagged monetary (`V54`, ADR 0055
     * decision 2): equity stays at its historical rate and income and expense accounts are
     * functional-only, which `chk_gl_account_monetary_class` would refuse as a `23514`.
     */
    const val GL_ACCOUNT_MONETARY_CLASS_INVALID = "accounting.gl_account_monetary_class_invalid"

    /**
     * An account's monetary flag changed after its first revaluation line exists (ADR 0055
     * decision 2): changing it would rewrite what a closed period was revalued on.
     */
    const val GL_ACCOUNT_MONETARY_FLAG_FIXED = "accounting.gl_account_monetary_flag_fixed"

    /** Debit and credit totals do not match. */
    const val UNBALANCED_POSTING = "accounting.unbalanced_posting"

    /** The fiscal period covering the posting date is not open for posting. */
    const val PERIOD_CLOSED = "accounting.fiscal_period_closed"

    /** No fiscal period covers the posting date. Periods are provisioned, never auto-created. */
    const val PERIOD_NOT_FOUND = "accounting.fiscal_period_not_found"

    /** The organisation has no initialized business date, or posting is currently blocked. */
    const val BUSINESS_DATE_UNAVAILABLE = "accounting.business_date_unavailable"

    /** A referenced general-ledger account is unknown, inactive or not postable. */
    const val ACCOUNT_NOT_POSTABLE = "accounting.account_not_postable"

    /**
     * The same durable source reference was already posted.
     *
     * Not raised for a faithful retry: a request whose source reference and fingerprint both match
     * a posted request gets that request's receipt back (`INV-7`). Raised only for the case the
     * engine cannot make sense of - a committed request for the reference that is not `POSTED`.
     */
    const val DUPLICATE_SOURCE_REFERENCE = "accounting.duplicate_source_reference"

    /** The same source reference was reused for a materially different request. */
    const val POSTING_REQUEST_CONFLICT = "accounting.posting_request_conflict"

    /** A correction names a posting request that does not exist in the tenant. */
    const val CORRECTION_TARGET_NOT_FOUND = "accounting.correction_target_not_found"

    /** A correction names a posting request whose journal has not been reversed. */
    const val CORRECTION_TARGET_NOT_REVERSED = "accounting.correction_target_not_reversed"

    /**
     * A correction names a posting request that another request already replaced.
     *
     * A request is replaced at most once (`uq_posting_request_corrects`). Not raised for a faithful
     * retry of the replacement that won, which replays as any retry does (#357).
     */
    const val CORRECTION_ALREADY_REPLACED = "accounting.correction_already_replaced"

    /** A product caller named a source module accounting reserves for its own postings. */
    const val SOURCE_MODULE_RESERVED = "accounting.source_module_reserved"

    /**
     * A text field of the request - source module, source type, source reference, event code or
     * narrative - or a leg's narrative is outside the bound its `V7` column enforces (PST-18,
     * #398). Refused by name, the request's fields before the claim, so an oversized value is a
     * 400 rather than a constraint violation surfacing as a 500 after it. The detail names the
     * field, never its value.
     */
    const val POSTING_REQUEST_FIELD_INVALID = "accounting.posting_request_field_invalid"

    /**
     * A balanced journal whose legs, each storable on its own, sum past the 17 integer digits the
     * header's `NUMERIC(23, 6)` totals hold (PST-22, #398). Refused before any journal row is
     * written, rather than failing on the header insert as a 500.
     */
    const val JOURNAL_TOTAL_TOO_LARGE = "accounting.journal_total_too_large"

    /** A reversal's posting date is earlier than the posting date of the journal it reverses. */
    const val REVERSAL_DATE_BEFORE_ORIGINAL = "accounting.reversal_date_before_original"

    /** No posting rule resolves the event for this tenant on the posting date. */
    const val POSTING_RULE_NOT_FOUND = "accounting.posting_rule_not_found"

    /** The caller's posting context does not match the active request context. */
    const val CONTEXT_MISMATCH = "accounting.context_mismatch"

    /** The organisation is not in a lifecycle state that permits financial activity. */
    const val ORGANISATION_NOT_POSTABLE = "accounting.organisation_not_postable"

    /** The branch does not exist in the organisation or does not permit financial activity. */
    const val BRANCH_NOT_POSTABLE = "accounting.branch_not_postable"

    /** The organisation has no functional currency to post in. */
    const val FUNCTIONAL_CURRENCY_UNAVAILABLE = "accounting.functional_currency_unavailable"

    /**
     * The tenant does not post in that currency here (ADR 0050 decision 2): a sub-ledger provider
     * answered a reconciliation in a currency other than the functional one. A leg in another
     * currency is no longer refused with it; [LEG_CURRENCY_NOT_ACCOUNT_CURRENCY] is that refusal.
     */
    const val CURRENCY_NOT_SUPPORTED = "accounting.currency_not_supported"

    /**
     * A leg or a manual-journal line is in a currency its account does not hold (ADR 0050 decision
     * 2): an account holds exactly one currency, and every line on it is in that currency.
     */
    const val LEG_CURRENCY_NOT_ACCOUNT_CURRENCY = "accounting.leg_currency_not_account_currency"

    /**
     * A leg or fact outside the functional currency declares no rate, or a leg no functional
     * amount (ADR 0050 decision 4): the engine never converts at a rate it was not given, and a
     * functional amount it invented would be a silent rate. Also a manual-journal line that
     * declares one of the pair without the other.
     */
    const val EXCHANGE_RATE_REQUIRED = "accounting.exchange_rate_required"

    /**
     * A declared rate is not positive, has more than ten integer or ten fractional digits after
     * trailing zeros are stripped (`NUMERIC(20, 10)`), or is not exactly `1` on a leg in the
     * functional currency (ADR 0050 decision 3). Refused, never rounded.
     */
    const val EXCHANGE_RATE_INVALID = "accounting.exchange_rate_invalid"

    /**
     * A foreign leg of a tenant that enforces rates declares one outside the band around the
     * approved reference (ADR 0054 decisions 3 and 4). The detail names the currency and the
     * posting date, never a rate or an amount. A 422.
     */
    const val EXCHANGE_RATE_OUTSIDE_TOLERANCE = "accounting.exchange_rate_outside_tolerance"

    /**
     * A tenant that enforces rates has no approved `DAILY` reference for a foreign leg's currency
     * dated within its maximum age of the posting date (ADR 0054 decision 4). A 422.
     */
    const val EXCHANGE_RATE_REFERENCE_MISSING = "accounting.exchange_rate_reference_missing"

    /**
     * A declared functional amount is not `amount × rate` rounded `HALF_EVEN` at the functional
     * currency's minor unit, or a functional-currency leg's is not its amount (ADR 0050 decision
     * 4). An inverted rate is refused here.
     */
    const val FUNCTIONAL_AMOUNT_MISMATCH = "accounting.functional_amount_mismatch"

    /**
     * A leg's converted amount rounds to zero at the functional currency's minor unit (ADR 0050
     * decision 4), which `CHECK (functional_amount > 0)` would otherwise refuse as a `23514`.
     */
    const val FUNCTIONAL_AMOUNT_ROUNDS_TO_ZERO = "accounting.functional_amount_rounds_to_zero"

    /**
     * A line on the tenant's `FX_ROUNDING` account that is not a rounding residue (ADR 0050
     * decision 6): a second such line, or one in a journal whose other lines, converted before
     * rounding, do not balance to within half a functional minor unit.
     */
    const val FX_ROUNDING_LINE_INVALID = "accounting.fx_rounding_line_invalid"

    /** The tenant has no `JOURNAL` reference sequence to number the journal from. */
    const val JOURNAL_SEQUENCE_MISSING = "accounting.journal_sequence_missing"

    /** The tenant's functional currency cannot change once a journal has been posted. */
    const val FUNCTIONAL_CURRENCY_FROZEN = "accounting.functional_currency_frozen"

    /**
     * The base-currency change could not take its exclusive lock within the configured bound.
     *
     * Retryable, and deliberately bounded: a queued exclusive request also makes every new posting
     * for the tenant queue behind it, so a change that cannot get in must give up rather than stall
     * the ledger.
     */
    const val FUNCTIONAL_CURRENCY_LOCK_TIMEOUT = "accounting.functional_currency_lock_timeout"

    /**
     * The tenant's functional currency changed between this posting reading it and locking it.
     *
     * Retryable, and only ever reachable for a tenant's *first* posting, since the currency is
     * frozen the moment one journal exists. The claim is fingerprinted against the currency read
     * before the lock, so a posting that finds a different one under the lock cannot go on to use
     * either value honestly: it rolls back - taking its claim with it - and the retry fingerprints
     * against the currency that won.
     *
     * **The window this guarded is closed, and not by this code.** The read under the lock is now
     * a locking read of the organisation row, so a base-currency change committed after the
     * posting's snapshot makes that read fail with a serialization error and the transaction
     * aborts; the retry fingerprints against the currency that won. That abort, not this code, is
     * what a caller racing a base-currency change sees.
     *
     * This code therefore does not fire on the posting path in normal operation, and no caller
     * should be written expecting it: at `SERIALIZABLE` the two reads come from one snapshot and
     * always agree, and anything that changed after that snapshot has already aborted the
     * transaction before the comparison is reached. It is published and kept because it states the
     * invariant at the point the invariant is decided, and because it would fire below
     * `SERIALIZABLE`, which the posting path's snapshot guard forbids.
     */
    const val FUNCTIONAL_CURRENCY_CHANGED = "accounting.functional_currency_changed"

    /**
     * A posting could not be serialised against concurrent work within its retry budget.
     *
     * Retryable, and deliberately bounded. The posting path runs at `SERIALIZABLE`, where `40001`
     * is a normal outcome rather than a defect, and
     * [com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary] re-runs the
     * whole transaction from the beginning each time one is raised. Two sources dominate and they
     * mean different things: a posting racing a fiscal-period close, which is rare and
     * self-correcting; and two postings into one tenant contending on the gapless
     * `reference_sequence` counter, which is the tenant's posting concurrency exceeding what
     * gapless numbering can absorb. A sustained rate of this code is a capacity signal for the
     * second, not a defect - a close is answered with [PERIOD_CLOSED] instead. Raised only by the
     * boundary, never by the engine.
     */
    const val POSTING_RETRIES_EXHAUSTED = "accounting.posting_retries_exhausted"

    /** The journal entry does not exist in the tenant. */
    const val JOURNAL_NOT_FOUND = "accounting.journal_not_found"

    /** The journal entry already has a reversal; a journal is reversed at most once. */
    const val JOURNAL_ALREADY_REVERSED = "accounting.journal_already_reversed"

    /** A reversal cannot itself be reversed; post the correction afresh. */
    const val REVERSAL_NOT_REVERSIBLE = "accounting.reversal_not_reversible"

    /** The actor who posted a journal cannot be the one who reverses it. */
    const val JOURNAL_SELF_REVERSAL = "accounting.journal_self_reversal"

    /**
     * The act's functional amount is above the actor's authority limit for its class (ADR 0060
     * W5, #508). The refusal names no amount, limit or currency; the `DENIED` audit row names the
     * class.
     */
    const val AUTHORITY_LIMIT_EXCEEDED = "accounting.authority_limit_exceeded"

    /** A reason is longer than `AccountingControls.MAX_REASON_LENGTH`, the shared bound. */
    const val REASON_TOO_LONG = "accounting.reason_too_long"

    /** Reversing a journal requires a reason, and the reason cannot be blank. */
    const val REVERSAL_REASON_REQUIRED = "accounting.reversal_reason_required"

    /** The reversal reason is longer than the ledger's narrative columns can store. */
    const val REVERSAL_REASON_TOO_LONG = "accounting.reversal_reason_too_long"

    /** A journal is reversed from the branch it was posted to, not from another one. */
    const val REVERSAL_BRANCH_MISMATCH = "accounting.reversal_branch_mismatch"

    /**
     * A manual journal that names a branch is approved from a session selected on that branch, as a
     * reversal is: the journal posts under its branch, which the engine accepts only from there.
     */
    const val MANUAL_JOURNAL_BRANCH_MISMATCH = "accounting.manual_journal_branch_mismatch"

    /** Two rules match the intent at the same specificity; the configuration must be corrected. */
    const val POSTING_RULE_AMBIGUOUS = "accounting.posting_rule_ambiguous"

    /**
     * Approving the version would put its rule in force beside another rule of the same event that
     * matches the same intents at the same specificity (#365): which one governs would be a coin
     * toss, so the second approval is refused instead of every posting failing as
     * [POSTING_RULE_AMBIGUOUS] later.
     */
    const val POSTING_RULE_SELECTOR_OVERLAP = "accounting.posting_rule_selector_overlap"

    /**
     * A version was submitted without the sample facts its legs are previewed against (#365). The
     * preview is part of submission, so a version nobody has run through the posting validator can
     * never reach a checker.
     */
    const val POSTING_RULE_PREVIEW_REQUIRED = "accounting.posting_rule_preview_required"

    /**
     * A line on a control account carries no sub-ledger position reference (#365, `INV-14`).
     *
     * The reference is what puts the line in `idx_journal_line_subledger`, and so what lets a
     * reconciliation break be traced to the positions behind it. It travels on the fact a rule leg
     * draws its amount from, which is optional, so the rule cannot promise it and the posting
     * validator refuses the line instead.
     */
    const val CONTROL_ACCOUNT_REFERENCE_REQUIRED = "accounting.control_account_reference_required"

    /** A rule with the same code or selector already exists in the tenant. */
    const val POSTING_RULE_DUPLICATE = "accounting.posting_rule_duplicate"

    /** The posting-rule version does not exist in the tenant. */
    const val POSTING_RULE_VERSION_NOT_FOUND = "accounting.posting_rule_version_not_found"

    /** The rule already has a draft or pending version. */
    const val POSTING_RULE_VERSION_IN_PROGRESS = "accounting.posting_rule_version_in_progress"

    /** Only a DRAFT version can be amended; an approved version is frozen. */
    const val POSTING_RULE_VERSION_NOT_EDITABLE = "accounting.posting_rule_version_not_editable"

    /** The version changed while it was being amended or moved. */
    const val POSTING_RULE_VERSION_STALE = "accounting.posting_rule_version_stale"

    /** The requested state change is not a legal transition from the version's current state. */
    const val POSTING_RULE_TRANSITION_NOT_ALLOWED = "accounting.posting_rule_transition_not_allowed"

    /** Only a version's author may amend or submit it; `posting_rule_version.created_by`. */
    const val POSTING_RULE_NOT_THE_MAKER = "accounting.posting_rule_not_the_maker"

    /**
     * The actor who authored or submitted a version cannot approve it, and the actor who activated
     * it cannot retire it.
     */
    const val POSTING_RULE_SELF_APPROVAL = "accounting.posting_rule_self_approval"

    /** A version's legs must be numbered 1..n without gaps and name existing postable accounts. */
    const val POSTING_RULE_LEGS_INVALID = "accounting.posting_rule_legs_invalid"

    /** Retiring a version needs the last date it governs. */
    const val POSTING_RULE_EFFECTIVE_TO_REQUIRED = "accounting.posting_rule_effective_to_required"

    /**
     * A version's window would leave dates it governed with no version, end before it began, or
     * hand a date that has already happened to a different version (#365): a successor that does
     * not start after the business date, or a version that closes no head but would take over dates
     * another rule has governed.
     */
    const val POSTING_RULE_WINDOW_INVALID = "accounting.posting_rule_window_invalid"

    /** This posting-rule operation requires a reason, and the reason cannot be blank. */
    const val POSTING_RULE_REASON_REQUIRED = "accounting.posting_rule_reason_required"

    /** A control account is postable, names one sub-ledger kind, and refuses manual posting. */
    const val CONTROL_ACCOUNT_INVALID = "accounting.control_account_invalid"

    /** The organisation already has a control account for that sub-ledger class and currency. */
    const val CONTROL_ACCOUNT_DUPLICATE = "accounting.control_account_duplicate"

    /** A control account with posted journal lines cannot give up its sub-ledger class. */
    const val CONTROL_ACCOUNT_HAS_HISTORY = "accounting.control_account_has_history"

    /**
     * An income or expense account must be in the tenant's functional currency (ADR 0050 decision
     * 10): a year-end close clears it with one line, and a foreign account's transaction and
     * functional balances can differ in sign. Refused on create, and when a draft's currency is
     * changed; lifted with revaluation.
     */
    const val PROFIT_AND_LOSS_ACCOUNT_CURRENCY_NOT_FUNCTIONAL =
        "accounting.profit_and_loss_account_currency_not_functional"

    /**
     * The branch named by a reconciliation scope, or by a daily-balance rebuild's target, does not
     * belong to the organisation (another tenant's branch reads as unknown).
     */
    const val BRANCH_NOT_IN_ORGANISATION = "accounting.branch_not_in_organisation"

    /**
     * The transaction is weaker than the operation declared.
     *
     * Raised when the isolation level actually in force is below the one the operation asked for -
     * Spring drops the declaration silently when the method joins a transaction already open, so
     * the annotation alone is a request rather than a guarantee. Three operations ask, and not for
     * the same thing. The control-account proof and reading a manual journal need at least
     * `REPEATABLE READ`, so that two reads describe one instant: a pair of general-ledger and
     * sub-ledger aggregates, and a draft's header beside its lines. A posting needs `SERIALIZABLE`,
     * which is stronger than snapshot stability and is what the posting rules were decided under;
     * accepting `REPEATABLE READ` there would certify exactly the downgrade the decision forbids.
     *
     * On the posting path this is the *only* enforcement available. `PostingService.post` is
     * `MANDATORY`, so the transaction being judged belongs to the caller and no annotation of
     * accounting's can raise it - the guard refuses a misconfigured caller rather than quietly
     * fixing one. The refusal names both the level demanded and the level in force, because
     * "this transaction is repeatable read", read against an operation whose declaration says
     * otherwise, looks like a false positive.
     */
    const val SNAPSHOT_ISOLATION_UNAVAILABLE = "accounting.snapshot_isolation_unavailable"

    /** A reconciliation proves a date that has happened, not one that has not. */
    const val RECONCILIATION_DATE_IN_FUTURE = "accounting.reconciliation_date_in_future"

    /** A sub-ledger balance carries more precision than the evidence row can store. */
    const val SUBLEDGER_BALANCE_PRECISION = "accounting.subledger_balance_precision"

    /**
     * A sub-ledger provider's drill-down detail is outside the reference contract: too many
     * entries, a key that is not an identifier, or a value that is not a number, flag, date,
     * identifier or short token (#366).
     */
    const val SUBLEDGER_DETAIL_INVALID = "accounting.subledger_detail_invalid"

    /** The account is not a control account, so there is no sub-ledger to prove it against. */
    const val NOT_A_CONTROL_ACCOUNT = "accounting.not_a_control_account"

    /** No module implements the sub-ledger proof for this control class yet. */
    const val SUBLEDGER_PROVIDER_MISSING = "accounting.subledger_provider_missing"

    /** The reconciliation run does not exist in the tenant. */
    const val RECONCILIATION_RUN_NOT_FOUND = "accounting.reconciliation_run_not_found"

    /** Only a BREAK can be resolved. */
    const val RECONCILIATION_NOT_A_BREAK = "accounting.reconciliation_not_a_break"

    /** The actor who ran a reconciliation cannot resolve its break. */
    const val RECONCILIATION_SELF_RESOLUTION = "accounting.reconciliation_self_resolution"

    /** Resolving a reconciliation break requires a reason. */
    const val RECONCILIATION_REASON_REQUIRED = "accounting.reconciliation_reason_required"

    /** The manual journal does not exist in the tenant. */
    const val MANUAL_JOURNAL_NOT_FOUND = "accounting.manual_journal_not_found"

    /** Only a DRAFT manual journal can be amended. */
    const val MANUAL_JOURNAL_NOT_EDITABLE = "accounting.manual_journal_not_editable"

    /** The manual journal changed while it was being amended or moved. */
    const val MANUAL_JOURNAL_STALE = "accounting.manual_journal_stale"

    /** The requested state change is not a legal transition from the journal's current state. */
    const val MANUAL_JOURNAL_TRANSITION_NOT_ALLOWED =
        "accounting.manual_journal_transition_not_allowed"

    /** Amending, submitting or cancelling a manual journal is the maker's act alone. */
    const val MANUAL_JOURNAL_NOT_THE_MAKER = "accounting.manual_journal_not_the_maker"

    /** The actor who submitted a manual journal cannot approve it. */
    const val MANUAL_JOURNAL_SELF_APPROVAL = "accounting.manual_journal_self_approval"

    /** Lines must number at least two, be numbered 1..n, and name eligible accounts. */
    const val MANUAL_JOURNAL_LINES_INVALID = "accounting.manual_journal_lines_invalid"

    /** An external reference is blank or longer than the draft column can store. */
    const val MANUAL_JOURNAL_EXTERNAL_REFERENCE_INVALID =
        "accounting.manual_journal_external_reference_invalid"

    /** A manual journal needs a title and a reason, and a rejection needs a reason. */
    const val MANUAL_JOURNAL_REASON_REQUIRED = "accounting.manual_journal_reason_required"

    /** The fiscal period is already in the state the caller asked for. */
    const val PERIOD_ALREADY_IN_STATE = "accounting.fiscal_period_already_in_state"

    /** The fiscal period is locked and can no longer change state. */
    const val PERIOD_LOCKED = "accounting.fiscal_period_locked"

    /**
     * A fiscal-period state change matched no row.
     *
     * Not "another operation moved it first": the caller holds `FOR UPDATE` over the row, so no
     * concurrent change is possible. Defensive rather than provokable.
     */
    const val PERIOD_STATE_CHANGE_FAILED = "accounting.fiscal_period_state_change_failed"

    /** The actor reopening a period is the one who closed it. */
    const val PERIOD_SELF_APPROVAL = "accounting.fiscal_period_self_approval"

    /** Reopening a period requires a reason, and the reason cannot be blank. */
    const val PERIOD_REASON_REQUIRED = "accounting.fiscal_period_reason_required"

    /** The close could not take its exclusive lock within the configured bound. */
    const val PERIOD_LOCK_TIMEOUT = "accounting.fiscal_period_lock_timeout"

    /** The requested state change is not a legal transition from the period's current state. */
    const val PERIOD_TRANSITION_NOT_ALLOWED = "accounting.fiscal_period_transition_not_allowed"

    /**
     * The fiscal period covering the posting date is provisioned but has not been opened.
     *
     * Its own code since #363 (COA-14): the period is `FUTURE`, not closed, and the remedy is the
     * opposite one. A caller told "closed" would look for a reopen that does not apply.
     */
    const val PERIOD_NOT_YET_OPEN = "accounting.fiscal_period_not_yet_open"

    /** A period cannot be closed while the business date is still inside it (#363, COA-02). */
    const val PERIOD_NOT_ENDED = "accounting.fiscal_period_not_ended"

    /** The fiscal period before this one is not yet closed, so this one may not be (#363). */
    const val PERIOD_PREVIOUS_NOT_CLOSED = "accounting.fiscal_period_previous_not_closed"

    /** Manual journals dated into the period are still waiting for approval (#363). */
    const val PERIOD_PENDING_MANUAL_JOURNALS = "accounting.fiscal_period_pending_manual_journals"

    /** A product module has work left that posts into the period, such as interest (#592). */
    const val PERIOD_WORK_OUTSTANDING = "accounting.fiscal_period_work_outstanding"

    /**
     * A control account's latest reconciliation run is a `BREAK`, and the deployment requires none
     * to close (`finaxis.accounting.close-requires-no-reconciliation-break`, #363).
     */
    const val PERIOD_RECONCILIATION_BREAK = "accounting.fiscal_period_reconciliation_break"

    /**
     * The period's journals do not balance, so the books it would freeze are unsound (#363).
     * Not the report's `accounting.trial_balance_unbalanced`: this refuses a close.
     */
    const val PERIOD_TRIAL_BALANCE_UNBALANCED = "accounting.fiscal_period_trial_balance_unbalanced"

    /**
     * The tenant closes periods only through an approved close request (#379, ADR 0048), so a
     * direct close is refused; make a request instead.
     */
    const val PERIOD_CLOSE_REQUIRES_APPROVAL = "accounting.fiscal_period_close_requires_approval"

    /**
     * The period already has a pending close request (#379): a second request is refused, and so
     * is a direct close, until it is approved, rejected or withdrawn.
     */
    const val PERIOD_CLOSE_REQUEST_PENDING = "accounting.fiscal_period_close_request_pending"

    /** The tenant has no close request with this id (#379); another tenant's reads the same. */
    const val PERIOD_CLOSE_REQUEST_NOT_FOUND = "accounting.fiscal_period_close_request_not_found"

    /** The close request was already approved, rejected or withdrawn (#379). */
    const val PERIOD_CLOSE_REQUEST_NOT_PENDING =
        "accounting.fiscal_period_close_request_not_pending"

    /** The person who asked for a period's close cannot approve or reject the request (#379). */
    const val PERIOD_CLOSE_SELF_APPROVAL = "accounting.fiscal_period_close_self_approval"

    /** Only the person who asked for a period's close may withdraw the request (#379). */
    const val PERIOD_CLOSE_NOT_THE_REQUESTER = "accounting.fiscal_period_close_not_the_requester"

    /** A close request's reason, or a rejection's, is longer than 500 characters (#379). */
    const val PERIOD_CLOSE_REASON_TOO_LONG = "accounting.fiscal_period_close_reason_too_long"

    /** A calendar list was asked for a page outside the platform's page bounds. */
    const val FISCAL_CALENDAR_PAGE_INVALID = "accounting.fiscal_calendar_page_invalid"

    /** A daily-balance proof or rebuild was asked for a range that ends before it starts. */
    const val PROJECTION_RANGE_INVALID = "accounting.projection_range_invalid"

    /** A daily-balance rebuild, a CRITICAL operator repair, requires a reason. */
    const val DAILY_BALANCE_REBUILD_REASON_REQUIRED =
        "accounting.daily_balance_rebuild_reason_required"

    /** A daily-balance rebuild's reason is longer than its evidence row stores (500, #387). */
    const val DAILY_BALANCE_REBUILD_REASON_TOO_LONG =
        "accounting.daily_balance_rebuild_reason_too_long"

    /**
     * A rebuild-evidence or manual-journal revision listing was asked for a page outside the
     * platform's page bounds (#387).
     */
    const val HISTORY_PAGE_INVALID = "accounting.history_page_invalid"

    /** A report named neither a fiscal period nor a date range, or named both of them. */
    const val REPORT_SCOPE_INVALID = "accounting.report_scope_invalid"

    /** A report was asked for a date range that ends before it starts. */
    const val REPORT_RANGE_INVALID = "accounting.report_range_invalid"

    /** A report was asked for a window wider than a fiscal year and a day. */
    const val REPORT_RANGE_TOO_WIDE = "accounting.report_range_too_wide"

    /**
     * A trial-balance export holds more rows than `finaxis.accounting.report-export-max-rows`
     * (400). Refused whole before any byte is written, never truncated.
     */
    const val REPORT_EXPORT_TOO_LARGE = "accounting.report_export_too_large"

    /** A ledger page was asked for outside the platform's page-size bounds. */
    const val REPORT_PAGE_SIZE_INVALID = "accounting.report_page_size_invalid"

    /**
     * A ledger page was asked for with a cursor this service did not issue for this walk: not one
     * it sealed, one altered since, one that has expired, or one issued for another actor, account,
     * branch or window.
     *
     * The cursor carries the running balance the previous page closed at, and a balance a client
     * could write itself is a balance the page would have to believe: it would be added to every
     * row of the page and come back looking right. So the cursor is sealed with an HMAC, and this
     * is the refusal for anything that does not verify (BAL-04).
     */
    const val REPORT_CURSOR_INVALID = "accounting.report_cursor_invalid"

    /**
     * The ledger recorded a line behind a ledger walk's cursor since the previous page was read.
     *
     * `(posting_date, id)` ascending sorts a line backdated onto a day an earlier page already
     * served **before** the cursor, so no later page could ever reach it: the walk would end short
     * by that line and its running balance would disagree with a fresh as-of closing, with nothing
     * to say so. The walk is refused instead and restarts from its first page (BAL-04). A line
     * recorded *after* the cursor is forward progress and never raises this.
     */
    const val REPORT_CURSOR_STALE = "accounting.report_cursor_stale"

    /**
     * A trial balance's debit and credit columns disagree.
     *
     * Never a formatting problem. `INV-4` makes the equality true of any sound ledger, so this code
     * means something upstream is wrong and the report is refused rather than presented with a
     * caveat - the assurance is the whole reason a reader opened it.
     */
    const val TRIAL_BALANCE_UNBALANCED = "accounting.trial_balance_unbalanced"

    /**
     * A report, or a daily-balance rebuild's target, names a general-ledger account the tenant does
     * not have (another tenant's account reads as unknown).
     */
    const val GL_ACCOUNT_NOT_FOUND = "accounting.gl_account_not_found"

    /**
     * A balance sheet's assets do not equal its liabilities, equity and unclosed earnings.
     *
     * The same kind of refusal as [TRIAL_BALANCE_UNBALANCED] and for the same reason: every journal
     * balances, so the equation is true of any sound ledger, and a statement that presented it
     * broken would be reporting a formatting problem where there is an integrity one.
     */
    const val BALANCE_SHEET_UNBALANCED = "accounting.balance_sheet_unbalanced"

    /** The cash flow does not reach the ledger's closing cash (409, #526). */
    const val CASH_FLOW_UNRECONCILED = "accounting.cash_flow_unreconciled"

    /** The changes in equity do not reach the balance sheet's equity (409, #526). */
    const val CHANGES_IN_EQUITY_UNRECONCILED = "accounting.changes_in_equity_unreconciled"

    /** An account the statement reads through is not classified (422, #526). */
    const val STATEMENT_ACCOUNTS_UNCLASSIFIED = "accounting.statement_accounts_unclassified"

    /** The pack does not support the language, or a line has no label in it (422, #526). */
    const val STATEMENT_LANGUAGE_UNAVAILABLE = "accounting.statement_language_unavailable"

    /** An administrator's cancellation of a stranded draft requires a reason (#390). */
    const val DRAFT_CANCEL_REASON_REQUIRED = "accounting.draft_cancel_reason_required"

    /**
     * A stranded draft's cancellation reason is longer than
     * `AccountingControls.MAX_REASON_LENGTH` (#390).
     */
    const val DRAFT_CANCEL_REASON_TOO_LONG = "accounting.draft_cancel_reason_too_long"

    // ---- Reference exchange rates and their tolerance (#444, ADR 0054) -------------------------

    /** A reference rate batch is empty, holds more than 100 rates, or repeats a key (#444). */
    const val EXCHANGE_RATE_BATCH_INVALID = "accounting.exchange_rate_batch_invalid"

    /**
     * A reference rate is for the tenant's functional currency, which has no rate to itself
     * (#444). A currency that is not an ISO 4217 settlement currency is
     * `accounting.currency_invalid`.
     */
    const val EXCHANGE_RATE_CURRENCY_FUNCTIONAL = "accounting.exchange_rate_currency_functional"

    /** The tenant has no reference rate with this id (#444); another tenant's reads the same. */
    const val EXCHANGE_RATE_NOT_FOUND = "accounting.exchange_rate_not_found"

    /** The reference rate was already approved, rejected, withdrawn or superseded (#444). */
    const val EXCHANGE_RATE_NOT_PENDING = "accounting.exchange_rate_not_pending"

    /** Only an approved reference rate can be revoked. */
    const val EXCHANGE_RATE_NOT_APPROVED = "accounting.exchange_rate_not_approved"

    /** The person who approved a reference rate cannot revoke it. */
    const val EXCHANGE_RATE_REVOKER_IS_APPROVER = "accounting.exchange_rate_revoker_is_approver"

    /** The currency, type and date already have a pending proposal (#444). */
    const val EXCHANGE_RATE_PENDING = "accounting.exchange_rate_pending"

    /** The person who proposed a reference rate cannot approve or reject it (#444). */
    const val EXCHANGE_RATE_SELF_APPROVAL = "accounting.exchange_rate_self_approval"

    /** Only the person who proposed a reference rate may withdraw it (#444). */
    const val EXCHANGE_RATE_NOT_THE_PROPOSER = "accounting.exchange_rate_not_the_proposer"

    /** Rejecting or revoking a reference rate requires a reason (#444). */
    const val EXCHANGE_RATE_REASON_REQUIRED = "accounting.exchange_rate_reason_required"

    /** A reference rate's rejection reason is longer than 500 characters (#444). */
    const val EXCHANGE_RATE_REASON_TOO_LONG = "accounting.exchange_rate_reason_too_long"

    /** A tolerance is outside 0-10000 basis points, or its maximum age outside 0-31 days (#444). */
    const val EXCHANGE_RATE_TOLERANCE_INVALID = "accounting.exchange_rate_tolerance_invalid"

    /** The tenant has no tolerance with this id (#444); another tenant's reads the same. */
    const val EXCHANGE_RATE_TOLERANCE_NOT_FOUND = "accounting.exchange_rate_tolerance_not_found"

    /** The tolerance was already approved, rejected, withdrawn or retired (#444). */
    const val EXCHANGE_RATE_TOLERANCE_NOT_PENDING =
        "accounting.exchange_rate_tolerance_not_pending"

    /** The scope (the tenant default or one currency) already has a pending proposal (#444). */
    const val EXCHANGE_RATE_TOLERANCE_PENDING = "accounting.exchange_rate_tolerance_pending"

    /** Only an approved tolerance can be retired (#444). */
    const val EXCHANGE_RATE_TOLERANCE_NOT_APPROVED =
        "accounting.exchange_rate_tolerance_not_approved"

    /** The person who proposed a tolerance cannot approve or reject it (#444). */
    const val EXCHANGE_RATE_TOLERANCE_SELF_APPROVAL =
        "accounting.exchange_rate_tolerance_self_approval"

    /** Only the person who proposed a tolerance may withdraw it (#444). */
    const val EXCHANGE_RATE_TOLERANCE_NOT_THE_PROPOSER =
        "accounting.exchange_rate_tolerance_not_the_proposer"

    /**
     * The person who approved a tolerance cannot retire it, or approve the successor that
     * replaces it (#444, ADR 0054 decision 4: loosening the control is as controlled as
     * tightening it).
     */
    const val EXCHANGE_RATE_TOLERANCE_RETIRER_IS_APPROVER =
        "accounting.exchange_rate_tolerance_retirer_is_approver"

    /** Rejecting or retiring a tolerance requires a reason (#444). */
    const val EXCHANGE_RATE_TOLERANCE_REASON_REQUIRED =
        "accounting.exchange_rate_tolerance_reason_required"

    /** A tolerance's rejection or retirement reason is longer than 500 characters (#444). */
    const val EXCHANGE_RATE_TOLERANCE_REASON_TOO_LONG =
        "accounting.exchange_rate_tolerance_reason_too_long"

    /** A balance-watch threshold is negative or has more than six decimals (#449). */
    const val BALANCE_WATCH_THRESHOLD_INVALID = "accounting.balance_watch_threshold_invalid"

    /** The tenant has no balance-watch threshold with this id (#449). */
    const val BALANCE_WATCH_THRESHOLD_NOT_FOUND = "accounting.balance_watch_threshold_not_found"

    /** The threshold was already approved, rejected, withdrawn or superseded (#449). */
    const val BALANCE_WATCH_THRESHOLD_NOT_PENDING =
        "accounting.balance_watch_threshold_not_pending"

    /** The kind already has a pending proposal (#449). */
    const val BALANCE_WATCH_THRESHOLD_PENDING = "accounting.balance_watch_threshold_pending"

    /** The person who proposed a threshold cannot approve or reject it (#449). */
    const val BALANCE_WATCH_THRESHOLD_SELF_APPROVAL =
        "accounting.balance_watch_threshold_self_approval"

    /** Only the person who proposed a threshold may withdraw it (#449). */
    const val BALANCE_WATCH_THRESHOLD_NOT_THE_PROPOSER =
        "accounting.balance_watch_threshold_not_the_proposer"

    /** A threshold's rejection requires a reason (#449). */
    const val BALANCE_WATCH_THRESHOLD_REASON_REQUIRED =
        "accounting.balance_watch_threshold_reason_required"

    /** A threshold rejection reason is longer than 500 characters (#449). */
    const val BALANCE_WATCH_THRESHOLD_REASON_TOO_LONG =
        "accounting.balance_watch_threshold_reason_too_long"

    /**
     * Only a postable, non-control asset or liability account can be tagged for balance watch
     * (`V56`, #449): `chk_gl_account_balance_watch_shape` would refuse it as a `23514`.
     */
    const val GL_ACCOUNT_BALANCE_WATCH_INVALID = "accounting.gl_account_balance_watch_invalid"

    /**
     * A revaluation is for a period whose last day the business date has reached (ADR 0055
     * decision 6): the journals are dated at the period end and a posting date may not follow the
     * business date.
     */
    const val FX_REVALUATION_PERIOD_NOT_ENDED = "accounting.fx_revaluation_period_not_ended"

    /**
     * A foreign currency with a monetary position has no approved `CLOSING` rate dated exactly the
     * period end (ADR 0055 decisions 1 and 7). Names the currency and the date, never a rate.
     */
    const val FX_REVALUATION_CLOSING_RATE_MISSING =
        "accounting.fx_revaluation_closing_rate_missing"

    /**
     * A revaluation has an adjustment to book and the tenant has no `FX_REVALUATION` account to
     * book its net gain or loss to (ADR 0055 decision 4).
     */
    const val FX_REVALUATION_ACCOUNT_MISSING = "accounting.fx_revaluation_account_missing"

    /**
     * The period cannot close because a monetary foreign position is not carried at the closing
     * rate (ADR 0055 decision 7): a revaluation run is needed, or a repeat of one after a posting
     * that landed behind it.
     */
    const val FX_REVALUATION_NOT_CURRENT = "accounting.fx_revaluation_not_current"

    /** No revaluation run with that identity exists in the tenant (ADR 0055 decision 5). */
    const val FX_REVALUATION_RUN_NOT_FOUND = "accounting.fx_revaluation_run_not_found"

    /** The mapping set's fields or roles are malformed: a role twice, none, or over 18 (#518). */
    const val MAPPING_SET_INVALID = "accounting.mapping_set_invalid"

    /** A live mapping set already holds this code (#518, `uq_gl_account_mapping_set_code`). */
    const val MAPPING_SET_DUPLICATE = "accounting.mapping_set_duplicate"

    /** The mapping set is not in a state this act may change (#518, ADR 0061 W1). */
    const val MAPPING_SET_TRANSITION_NOT_ALLOWED = "accounting.mapping_set_transition_not_allowed"

    /** Only the author of a mapping set may amend or submit it (#518). */
    const val MAPPING_SET_NOT_THE_MAKER = "accounting.mapping_set_not_the_maker"

    /** The mapping set changed since the caller read it (#518, a compare-and-set on the row). */
    const val MAPPING_SET_STALE = "accounting.mapping_set_stale"

    /** The person who created or submitted a mapping set may not approve it (#518). */
    const val MAPPING_SET_SELF_APPROVAL = "accounting.mapping_set_self_approval"

    /** Returning, cancelling or retiring a mapping set needs a reason (#518). */
    const val MAPPING_SET_REASON_REQUIRED = "accounting.mapping_set_reason_required"

    /** The person who approved a mapping set may not retire it (#518, R8). */
    const val MAPPING_SET_RETIRER_IS_APPROVER = "accounting.mapping_set_retirer_is_approver"

    /** A mapping set would leave an approved posting rule's roles unpostable (#518, A6). */
    const val MAPPING_SET_SHAPE_CONFLICT = "accounting.mapping_set_shape_conflict"

    /** The rule has role legs and the request names no mapping set (#518, R4). */
    const val MAPPING_SET_REQUIRED = "accounting.mapping_set_required"

    /** The mapping set a posting names does not exist in the tenant (#518). */
    const val MAPPING_SET_NOT_FOUND = "accounting.mapping_set_not_found"

    /** The mapping set a posting names is not approved (#518, R7). */
    const val MAPPING_SET_NOT_APPROVED = "accounting.mapping_set_not_approved"

    /** An approved mapping set maps an account a deactivation would take away (#518). */
    const val GL_ACCOUNT_REFERENCED_BY_MAPPING_SET =
        "accounting.gl_account_referenced_by_mapping_set"

    /** A classification set that is too long or names a scheme and form twice (422, #521). */
    const val CLASSIFICATION_INVALID = "accounting.classification_invalid"

    /** A line that is not a line of the tenant's pack, in force, under that scheme (422, #521). */
    const val CLASSIFICATION_LINE_INVALID = "accounting.classification_line_invalid"

    /** A header account, or a scheme that does not apply to the account's class (422, #521). */
    const val CLASSIFICATION_NOT_APPLICABLE = "accounting.classification_not_applicable"

    /** An account that lacks a scheme its pack requires (422, #521). */
    const val GL_ACCOUNT_UNCLASSIFIED = "accounting.gl_account_unclassified"

    /** A tenant with no pack in force can classify nothing (409, #521). */
    const val CLASSIFICATION_PACK_MISSING = "accounting.classification_pack_missing"

    /** An account's classifications are no longer the ones the caller read. */
    const val CLASSIFICATIONS_CHANGED = "accounting.gl_account_classifications_changed"

    /** An account in a state whose classification cannot change (409). */
    const val GL_ACCOUNT_NOT_AMENDABLE = "accounting.gl_account_not_amendable"

    /** No chart template has that id (404, #523). */
    const val CHART_TEMPLATE_NOT_FOUND = "accounting.chart_template_not_found"

    /** The template is of another regulatory pack (422, #523). */
    const val CHART_TEMPLATE_NOT_IN_PACK = "accounting.chart_template_not_in_pack"

    /** The template is retired or not yet effective (409, #523). */
    const val CHART_TEMPLATE_NOT_ACTIVE = "accounting.chart_template_not_active"

    /** The pack or an account lacks the language asked for (422, #523). */
    const val CHART_TEMPLATE_LANGUAGE_UNAVAILABLE = "accounting.chart_template_language_unavailable"

    /** A template of no accounts or more than 500 (409, #523). */
    const val CHART_TEMPLATE_TOO_LARGE = "accounting.chart_template_too_large"

    /** The chart already has an account (409, #523). */
    const val CHART_NOT_EMPTY = "accounting.chart_not_empty"

    /** A template account names a line the pack lacks in force (409, #523). */
    const val CHART_TEMPLATE_LINE_MISSING = "accounting.chart_template_line_missing"

    /** The tenant has an open or approved adoption (409, #523). */
    const val CHART_TEMPLATE_ADOPTION_EXISTS = "accounting.chart_template_adoption_exists"

    /** The tenant has no adoption of that id (404, #523). */
    const val CHART_TEMPLATE_ADOPTION_NOT_FOUND = "accounting.chart_template_adoption_not_found"

    /** The adoption was already decided or withdrawn (409, #523). */
    const val CHART_TEMPLATE_ADOPTION_NOT_PENDING = "accounting.chart_template_adoption_not_pending"

    /** The requester cannot decide their own adoption (403, #523). */
    const val CHART_TEMPLATE_ADOPTION_SELF_APPROVAL =
        "accounting.chart_template_adoption_self_approval"

    /** Only the requester may withdraw an adoption (403, #523). */
    const val CHART_TEMPLATE_ADOPTION_NOT_THE_MAKER =
        "accounting.chart_template_adoption_not_the_maker"

    /** Rejecting an adoption needs a reason (422, #523). */
    const val CHART_TEMPLATE_ADOPTION_REASON_REQUIRED =
        "accounting.chart_template_adoption_reason_required"

    /**
     * A line that is not a year-end close, an appropriation, an opening or a reversal names the
     * retained-earnings account (#524, ADR 0061 A7). A 422.
     */
    const val RETAINED_EARNINGS_ACCOUNT_RESTRICTED =
        "accounting.retained_earnings_account_restricted"

    /**
     * A line that is not an appropriation, an opening or a reversal names the statutory reserve
     * (#524, ADR 0061 A7). A 422.
     */
    const val STATUTORY_RESERVE_ACCOUNT_RESTRICTED =
        "accounting.statutory_reserve_account_restricted"

    /** The statutory-reserve account cannot be deactivated (#524): appropriations book there. */
    const val STATUTORY_RESERVE_ACCOUNT_IN_USE = "accounting.statutory_reserve_account_in_use"

    /** The receipts clearing account cannot be deactivated (#568): receipts clear there. */
    const val RECEIPTS_CLEARING_ACCOUNT_IN_USE = "accounting.receipts_clearing_account_in_use"

    /** The payouts clearing account cannot be deactivated (#568): payouts clear there. */
    const val PAYOUTS_CLEARING_ACCOUNT_IN_USE = "accounting.payouts_clearing_account_in_use"

    /** The cash over and short account cannot be deactivated (#568): tills post there. */
    const val CASH_OVER_SHORT_ACCOUNT_IN_USE = "accounting.cash_over_short_account_in_use"

    /** A dividend that is neither cancelled nor reversed rests on the appropriation (409, #559). */
    const val APPROPRIATION_HAS_DIVIDEND = "accounting.appropriation_has_dividend"

    /** The appropriation transfers to the statutory reserve and no account is designated (409). */
    const val STATUTORY_RESERVE_ACCOUNT_MISSING = "accounting.statutory_reserve_account_missing"

    /**
     * An `APPROPRIATION` journal is reversed only through its appropriation (#524);
     * `journal.reverse` on the journal is refused. A 422.
     */
    const val APPROPRIATION_JOURNAL_NOT_REVERSIBLE =
        "accounting.appropriation_journal_not_reversible"

    /** The AGM is not after the year end, or the posting is before the AGM (422, #524). */
    const val APPROPRIATION_DATES_INVALID = "accounting.appropriation_dates_invalid"

    /** The lines are absent, too many, mis-shaped or name a wrong account (422, #524). */
    const val APPROPRIATION_LINES_INVALID = "accounting.appropriation_lines_invalid"

    /** A declared surplus is sent with `LEDGER`, or none with `DECLARED` (422, #524). */
    const val APPROPRIATION_SURPLUS_SOURCE_INVALID =
        "accounting.appropriation_surplus_source_invalid"

    /** The year's final period is not closed (409, #524). */
    const val APPROPRIATION_YEAR_NOT_CLOSED = "accounting.appropriation_year_not_closed"

    /** The year ends on or before the opening date and the ledger holds no close of it (409). */
    const val APPROPRIATION_SURPLUS_NOT_IN_LEDGER =
        "accounting.appropriation_surplus_not_in_ledger"

    /** A declared surplus is only for a year on or before the posted opening's date (422). */
    const val APPROPRIATION_DECLARED_YEAR_OVERLAPS =
        "accounting.appropriation_declared_year_overlaps"
    const val APPROPRIATION_DECLARED_SURPLUS_NOT_ALLOWED =
        "accounting.appropriation_declared_surplus_not_allowed"

    /** The surplus the ledger holds changed since the appropriation was submitted (409). */
    const val APPROPRIATION_SURPLUS_CHANGED = "accounting.appropriation_surplus_changed"

    /** The year already has a posted appropriation (409, #524). */
    const val APPROPRIATION_EXISTS = "accounting.appropriation_exists"

    /** The statutory line is below the minimum the pack sets (422, #524). Names no figure. */
    const val RESERVE_TRANSFER_BELOW_MINIMUM = "accounting.reserve_transfer_below_minimum"

    /** The lines take more than retained earnings holds (409, #524). */
    const val APPROPRIATION_EXCEEDS_RETAINED_EARNINGS =
        "accounting.appropriation_exceeds_retained_earnings"

    /** The appropriation was not found in the tenant (404, #524). */
    const val APPROPRIATION_NOT_FOUND = "accounting.appropriation_not_found"

    /** The appropriation changed since the caller read it (409, #524). */
    const val APPROPRIATION_STALE = "accounting.appropriation_stale"

    /** The appropriation's state does not allow the act (409, #524). */
    const val APPROPRIATION_TRANSITION_NOT_ALLOWED =
        "accounting.appropriation_transition_not_allowed"

    /** Only the maker may change, submit or withdraw an appropriation (403, #524). */
    const val APPROPRIATION_NOT_THE_MAKER = "accounting.appropriation_not_the_maker"

    /** Neither the maker nor the submitter may approve or reject (403, #524). */
    const val APPROPRIATION_SELF_APPROVAL = "accounting.appropriation_self_approval"

    /** The maker, submitter and approver may not reverse (403, #524). */
    const val APPROPRIATION_SELF_REVERSAL = "accounting.appropriation_self_reversal"

    /** Rejecting an appropriation needs a reason (422, #524). */
    const val APPROPRIATION_REJECT_REASON_REQUIRED =
        "accounting.appropriation_reject_reason_required"

    /** Reversing an appropriation needs a reason (422, #524). */
    const val APPROPRIATION_REVERSAL_REASON_REQUIRED =
        "accounting.appropriation_reversal_reason_required"

    /** The narrative is over the bound of 500 characters (422, #524). */
    const val APPROPRIATION_NARRATIVE_TOO_LONG = "accounting.appropriation_narrative_too_long"

    /** The year's final period cannot reopen while its appropriation is posted (409, #524). */
    const val FISCAL_YEAR_APPROPRIATED = "accounting.fiscal_year_appropriated"
}
