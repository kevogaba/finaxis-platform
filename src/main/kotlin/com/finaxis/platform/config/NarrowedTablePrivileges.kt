package com.finaxis.platform.config

/**
 * The tables in schema `public` on which the migrations leave the application role less than full
 * DML (`V42`, `V43` for its two append-only tables, `V47` for the close request), and what it
 * keeps on each: the one list
 * [DatabaseApplicationRoleCheck] refuses a wider privilege against at startup (#391) and
 * `ApplicationRolePrivilegesTests` pins against the migrated database, so the two cannot drift.
 *
 * A migration that narrows another table adds it here in the same change; the privileges test
 * fails until the database and this map agree.
 */
@Suppress("LargeClass") // One flat list with an entry for each narrowed table.
object NarrowedTablePrivileges {
    /** What the application role keeps on one narrowed table. */
    data class Narrowed(
        /** Table-level privileges it holds: a subset of `SELECT, INSERT, UPDATE, DELETE`. */
        val tablePrivileges: Set<String>,
        /** Columns it may `UPDATE` by a column-level grant, when [tablePrivileges] has none. */
        val updatableColumns: Set<String> = emptySet(),
    )

    private val appendOnly = Narrowed(setOf("SELECT", "INSERT"))

    /** Every narrowed table, by name, and what the application role keeps on it. */
    val TABLES: Map<String, Narrowed> =
        mapOf(
            "journal_entry" to appendOnly,
            "journal_line" to appendOnly,
            "posting_request" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "posted_at",
                            "posting_rule_version_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "control_account_reconciliation_run" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "resolution_reason",
                            "resolved_by",
                            "resolved_at",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "gl_account_transition_log" to appendOnly,
            "fiscal_period_transition_log" to appendOnly,
            "posting_rule_version_transition_log" to appendOnly,
            "manual_journal_transition_log" to appendOnly,
            // V43 (#387): operator evidence and replaced draft versions, never rewritten.
            "gl_account_daily_balance_rebuild" to appendOnly,
            "manual_journal_revision" to appendOnly,
            // V47 (#379): a close request's decision columns only; its requester, period and
            // reason are never rewritten.
            "fiscal_period_close_request" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V53 (#444), V125: a reference rate's and a tolerance's decision columns only; who
            // proposed what, for which day and at what value is never rewritten.
            "exchange_rate" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "revoked_by",
                            "revoked_at",
                            "revocation_reason",
                            "superseded_by_rate_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "exchange_rate_tolerance" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "retired_by",
                            "retired_at",
                            "retirement_reason",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V56 (#449): a threshold's decision columns only; who proposed it and the amount are
            // never rewritten.
            "balance_watch_threshold" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V71 (#520): a batch's lifecycle columns only, so who prepared it, for which tenant
            // and on what date are never rewritten; a draft's lines are replaced, so the role may
            // delete them but never update one; the log is insert-only.
            "opening_balance_batch" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "opening_date",
                            "description",
                            "status",
                            "status_reason",
                            "submitted_by",
                            "submitted_at",
                            "decided_by",
                            "decided_at",
                            "posting_request_id",
                            "reversed_by",
                            "reversed_at",
                            "reversal_posting_request_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "opening_balance_line" to Narrowed(setOf("SELECT", "INSERT", "DELETE")),
            "opening_balance_batch_transition_log" to appendOnly,
            // V74 (#524): an appropriation's lifecycle and amendable columns only, so its tenant,
            // currency and maker are never rewritten; a draft's lines are replaced, so the role may
            // delete them but never update one; the log is insert-only.
            "surplus_appropriation" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "year_end_date",
                            "fiscal_year_id",
                            "agm_date",
                            "posting_date",
                            "surplus_source",
                            "net_surplus",
                            "minimum_percent",
                            "pack_version_id",
                            "narrative",
                            "status",
                            "status_reason",
                            "submitted_by",
                            "submitted_at",
                            "decided_by",
                            "decided_at",
                            "posting_request_id",
                            "reversed_by",
                            "reversed_at",
                            "reversal_posting_request_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "surplus_appropriation_line" to Narrowed(setOf("SELECT", "INSERT", "DELETE")),
            "surplus_appropriation_transition_log" to appendOnly,
            // V69 (#518): a mapping set's lifecycle columns only, so who created it and what it is
            // for is never rewritten; its log is insert-only; a set's mapping rows are replaced
            // while it is a draft, so the role may delete them but never update one.
            "gl_account_mapping_set" to
                Narrowed(
                    setOf("SELECT", "INSERT"),
                    setOf(
                        "name",
                        "description",
                        "status",
                        "status_reason",
                        "submitted_by",
                        "submitted_at",
                        "decided_by",
                        "decided_at",
                        "retired_by",
                        "retired_at",
                        "updated_at",
                        "updated_by",
                        "row_version",
                    ),
                ),
            "gl_account_mapping_set_transition_log" to appendOnly,
            "gl_account_mapping" to Narrowed(setOf("SELECT", "INSERT", "DELETE")),
            // V54 (#445): the evidence of a revaluation run, never rewritten.
            "fx_revaluation_run" to appendOnly,
            "fx_revaluation_line" to appendOnly,
            // V59 (#503): a pack is seeded by migration only, so the application role reads it
            // and moves its status alone; a version's identity, dates and proposer are never
            // rewritten, and a parameter or a log row is insert-only.
            "regulatory_pack" to
                Narrowed(
                    setOf("SELECT"),
                    setOf("status", "updated_at", "updated_by", "row_version"),
                ),
            // V68 (ADR 0060 Q18, follow-up 11): the lifecycle columns are no longer the application
            // role's to write. Approval, supersession and every other lifecycle act go through the
            // SECURITY DEFINER functions in regulatory_lifecycle; the role keeps the stamps its
            // FOR UPDATE row locks need.
            "regulatory_pack_version" to
                appendOnly.copy(
                    updatableColumns = setOf("updated_at", "updated_by", "row_version"),
                ),
            "regulatory_parameter" to appendOnly,
            "regulatory_pack_version_transition_log" to appendOnly,
            // V60 (#504): the configuration change log is append-only evidence, kept for good.
            "configuration_change" to appendOnly,
            // V61 (#505, Q9): a key's lifecycle and wrapping columns only. Its tenant, version
            // and algorithm are never rewritten, and no row is deleted: a destroyed version is
            // evidence.
            "tenant_data_key" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "wrapped_key",
                            "kek_reference",
                            "retired_at",
                            "destroyed_at",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V62 (#507): a holiday's status, name and bookkeeping only; its date, market and
            // citation are never rewritten, and a cancelled holiday is kept, never deleted.
            "market_public_holiday" to
                appendOnly.copy(
                    updatableColumns =
                        setOf("status", "name", "updated_at", "updated_by", "row_version"),
                ),
            // V62 (#507): a closure's decision and cancellation columns only; who proposed which
            // date for which scope, and why, is never rewritten, and no row is deleted.
            "business_calendar_closure" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "cancelled_by",
                            "cancelled_at",
                            "cancellation_reason",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V77 (#534): a by-law version's decision and supersession columns only; who proposed
            // which start is never rewritten, and its values are inserted once.
            "bylaw_policy_version" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "effective_to",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "bylaw_parameter" to appendOnly,
            // V80 (#536): a template's event, channel, language and tenant are never rewritten,
            // and a dispatch's recipient and dedupe key never move.
            "notification_template" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "subject",
                            "body",
                            "active",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "notification_dispatch" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "template_id",
                            "language",
                            "status",
                            "attempts",
                            "provider_reference",
                            "failure_code",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V113 (#568): a file profile is only retired, and what an approval of a settlement
            // account decided on is never rewritten; a key rotation seals its number again.
            "file_profile" to
                appendOnly.copy(
                    updatableColumns = setOf("status", "updated_at", "updated_by", "row_version"),
                ),
            "settlement_account" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "name",
                            "account_number_enc",
                            "statement_profile_id",
                            "payout_profile_id",
                            "statement_expected",
                            "float_minimum",
                            "float_maximum",
                            "reconciled_from",
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "closed_by",
                            "closed_at",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V114 (#570): a till's branch, kind and currency, who held it on which day and what a
            // transfer asked for are never rewritten; a movement never is at all.
            "till" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "name",
                            "cash_limit",
                            "cash_balance",
                            "status",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "till_session" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "expected_closing",
                            "counted_closing",
                            "denomination_counts",
                            "variance",
                            "variance_status",
                            "variance_decided_by",
                            "variance_decided_at",
                            "variance_self_approved",
                            "variance_reason",
                            "variance_journal_id",
                            "reopened_by",
                            "reopened_at",
                            "reopen_reason",
                            "closed_at",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "till_movement" to appendOnly,
            "cash_transfer" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "external_reference",
                            "sent_journal_id",
                            "received_by",
                            "received_at",
                            "received_journal_id",
                            "cancelled_by",
                            "cancelled_at",
                            "cancel_reason",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V115 (#571): a statement changes only its outcome; a line changes its match and what
            // key rotation and erasure rewrite.
            "statement_import" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "closing_balance",
                            "line_count",
                            "new_line_count",
                            "findings",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "statement_line" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "match_status",
                            "receipt_id",
                            "payout_instruction_id",
                            "cash_transfer_id",
                            "payout_batch_id",
                            "matched_at",
                            "details_enc",
                            "payer_index",
                        ),
                ),
            // V116 (#572): who is owed, how much and by whom never change, only what is decided.
            "member_payout_account" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "account_masked",
                            "beneficiary_enc",
                            "decided_at",
                            "decided_by",
                            "decision_reason",
                            "ended_at",
                            "preferred",
                            "row_version",
                            "self_approved",
                            "status",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            "payout_batch" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "decided_at",
                            "decided_by",
                            "decision_reason",
                            "exported_at",
                            "row_version",
                            "self_approved",
                            "status",
                            "stored_object_id",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            "payout_instruction" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "beneficiary_enc",
                            "channel",
                            "decided_at",
                            "decided_by",
                            "decision_reason",
                            "external_reference",
                            "failure_code",
                            "issue_journal_id",
                            "member_payout_account_id",
                            "payout_batch_id",
                            "row_version",
                            "settlement_account_id",
                            "status",
                            "till_session_id",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            // V117 (#573): the money, where it came and its reference never change.
            "receipt" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "employer_id",
                            "member_id",
                            "payer_reference_enc",
                            "reversed_at",
                            "row_version",
                            "settlement_account_id",
                            "split_by",
                            "status",
                            "updated_at",
                            "updated_by",
                            "value_date",
                        ),
                ),
            // V122 (#580): the cheque never changes; what the bank answered does.
            "cheque" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "bounce_fee",
                            "bounce_fee_paid",
                            "bounce_reason",
                            "drawer_enc",
                            "row_version",
                            "settled_journal_id",
                            "settled_on",
                            "status",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            // V124 (#582): why something stays open when a day ends never changes; what was decided
            // about ending an unsettled day does.
            "day_end_carry_forward" to appendOnly,
            "business_date_override" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "decided_at",
                            "decided_by",
                            "decision_reason",
                            "row_version",
                            "self_approved",
                            "status",
                            "updated_at",
                            "updated_by",
                            "used_at",
                        ),
                ),
            // V123 (#581): what an employer's file says never changes; what was decided does.
            "checkoff_remittance" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "credited_at",
                            "decided_at",
                            "decided_by",
                            "decision_reason",
                            "file_amount",
                            "findings",
                            "line_count",
                            "proposed_at",
                            "proposed_by",
                            "receipt_id",
                            "row_version",
                            "self_approved",
                            "status",
                            "unpaid_amount",
                            "unpaid_count",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            "checkoff_remittance_line" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "payroll_number_enc",
                            "receipt_id",
                            "unpaid_amount",
                            "variance_kind",
                        ),
                ),
            "receipt_allocation" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "reversal_journal_id",
                            "reversed_at",
                            "row_version",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            "receipt_reversal" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "decided_at",
                            "decided_by",
                            "decision_reason",
                            "outcome",
                            "request_reason",
                            "row_version",
                            "self_approved",
                            "status",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            // V118 (#575): a line of a schedule never changes; of a cycle only its progress does.
            "checkoff_cycle" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "closed_at",
                            "excluded_count",
                            "expected_amount",
                            "line_count",
                            "row_version",
                            "schedule_as_of",
                            "schedule_digest",
                            "schedule_failure_code",
                            "schedule_object_id",
                            "schedule_profile_id",
                            "schedule_requested_by",
                            "schedule_run",
                            "scheduled_at",
                            "status",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            "checkoff_schedule_line" to appendOnly,
            // V119 (#577): how much money it is and whose it was said to be never change.
            "suspense_item" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "closed_on",
                            "escalated_on",
                            "release_journal_id",
                            "row_version",
                            "status",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            "suspense_resolution" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "decided_at",
                            "decided_by",
                            "decision_reason",
                            "request_reason",
                            "row_version",
                            "self_approved",
                            "status",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            // V121 (#579): what an exception is about never changes, only how it was settled.
            "reconciliation_exception" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "escalated_on",
                            "independence_waived",
                            "resolution",
                            "resolution_journal_id",
                            "resolution_note",
                            "resolved_at",
                            "resolved_by",
                            "row_version",
                            "status",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            // V120 (#578): what a teller asked for never changes, only what became of it.
            "teller_approval" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "decided_at",
                            "decided_by",
                            "decision_reason",
                            "receipt_id",
                            "row_version",
                            "self_approved",
                            "status",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            // V101 (#553): a share product never changes (its row lock needs the bookkeeping
            // columns), and of a version only the decision and the supersession do.
            "share_product" to
                appendOnly.copy(
                    updatableColumns = setOf("updated_at", "updated_by", "row_version"),
                ),
            "share_product_version" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "effective_to",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V126 (#587): a deposit product never changes, so it can never move to the other
            // family, and of a version only the decision and the supersession do.
            "deposit_product" to
                appendOnly.copy(
                    updatableColumns = setOf("updated_at", "updated_by", "row_version"),
                ),
            "deposit_product_version" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "effective_to",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V127 (#588): a movement and a plan are never rewritten; an account keeps its member,
            // product, family, branch and number.
            "deposit_movement" to appendOnly,
            "deposit_contribution_plan" to appendOnly,
            "deposit_account" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "name",
                            "beneficiary_name_enc",
                            "beneficiary_born_on_enc",
                            "target_amount",
                            "target_on",
                            "interest_route",
                            "status",
                            "dormant_since",
                            "closed_on",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "deposit_balance" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "ledger_balance",
                            "accrued_interest",
                            "accrued_to",
                            "last_member_activity_on",
                            "last_movement_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "deposit_account_request" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "request_reason",
                            "hold_reference",
                            "deposit_hold_id",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V128 (#590): a hold keeps its account and kind; erasure overwrites an order's text.
            "deposit_hold" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "amount",
                            "obligation_reference",
                            "status",
                            "ended_by",
                            "ended_at",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V102 (#554): a movement is never rewritten, but erasure overwrites its typed reason.
            "share_movement" to appendOnly.copy(updatableColumns = setOf("reason")),
            "share_account" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "buildup_starts_on",
                            "closed_on",
                            "dividend_payout_route",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "share_balance" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "paid_amount",
                            "last_movement_on",
                            "last_movement_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "share_capital_total" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "paid_amount",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "share_reversal" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "request_reason",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V103 (#556): the parties and the amount of a transfer are never rewritten; its reason
            // only by erasure.
            "share_transfer" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "to_account_id",
                            "request_reason",
                            "committee_minute_reference",
                            "committee_met_on",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V106 (#559): a declaration's appropriation and maker are never rewritten, nor what an
            // allocation was worked out on; the rates of a draft are replaced whole.
            "dividend_declaration" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "total_declared",
                            "basis",
                            "eligibility",
                            "requested_run",
                            "computation_run",
                            "withholding_tax_percent",
                            "pack_version_id",
                            "bylaw_version_id",
                            "regulator_approval_reference",
                            "capital_evidence_document_id",
                            "status",
                            "submitted_by",
                            "submitted_at",
                            "approved_by",
                            "approved_at",
                            "self_approved",
                            "reversed_by",
                            "reversed_at",
                            "reversal_reason",
                            "return_reason",
                            "deducts_share_arrears",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "dividend_product_rate" to
                Narrowed(
                    setOf("SELECT", "INSERT", "DELETE"),
                    setOf("rate_percent", "updated_at", "updated_by", "row_version"),
                ),
            "dividend_allocation" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "withholding_tax",
                            "dues_deducted",
                            "arrears_to_shares",
                            "net",
                            "payout_route",
                            "status",
                            "journal_entry_id",
                            "tax_journal_entry_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V105 (#558): the debt, the notice and the amount of an offset are never rewritten;
            // its reason only by erasure.
            "share_offset" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "request_reason",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V134 (#597): what an instruction says is never rewritten, only where it stands.
            "standing_instruction" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "next_run_on",
                            "status",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "standing_instruction_run" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "attempts",
                            "attempted_on",
                            "failure_code",
                            "movement_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "deposit_charge_run" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "last_account_id",
                            "accounts",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V133 (#596): nobody rewrites a term's principal, rate or other rules.
            "deposit_term" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "called_on",
                            "matures_on",
                            "instruction",
                            "transfer_to_account_id",
                            "signed_by",
                            "ended_on",
                            "forfeited_interest",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V139 (#605): a product never changes, and nobody rewrites the terms of a version.
            "loan_product" to
                appendOnly.copy(
                    updatableColumns = setOf("updated_at", "updated_by", "row_version"),
                ),
            "loan_product_version" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "effective_to",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "loan_charge" to appendOnly,
            // V138 (#606): nobody rewrites what a policy, an insider entry or a core capital figure
            // says; erasure alone overwrites how two members are related.
            "approval_policy" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "effective_to",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "approval_policy_stage" to appendOnly,
            // V140 (#608): whose application it is, its number and who wrote it down never change.
            "loan_application" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "loan_product_version_id",
                            "approval_policy_id",
                            "requested_amount",
                            "approved_amount",
                            "instalments",
                            "purpose",
                            "economic_sector",
                            "insider_declared",
                            "credit_consent",
                            "finances_enc",
                            "flags",
                            "appraisal",
                            "appraisal_facts_enc",
                            "round",
                            "status",
                            "submitted_by",
                            "appraised_by",
                            "submitted_on",
                            "decide_by",
                            "decided_on",
                            "refusal_code",
                            "status_reason",
                            "offer",
                            "offer_digest",
                            "offer_expires_on",
                            "acceptance_method",
                            "accepted_at",
                            "acceptance_recorded_by",
                            "signed_by_member_ids",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "loan_application_stage" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "opened_at",
                            "closed_at",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // Only erasure changes a decision, and only its reason.
            "loan_decision" to appendOnly.copy(updatableColumns = setOf("reason")),
            "loan_document" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "loan_application_transition_log" to appendOnly,
            // V141 (#609): what a loan was granted as never changes, nor what happened to it.
            "loan_account" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "schedule_version",
                            "instalments",
                            "status",
                            "matures_on",
                            "closed_on",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V142 (#610): of a payout only that it came back is ever written.
            "loan_disbursement" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "returned_on",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "loan_schedule_line" to appendOnly,
            // V146 (#615): when a decision gave a loan another schedule, and which it replaced.
            "loan_restructure" to appendOnly,
            "loan_movement" to appendOnly,
            "loan_balance" to Narrowed(setOf("SELECT", "INSERT", "UPDATE")),
            "loan_insider" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "relationship",
                            "end_proposed_by",
                            "end_proposed_at",
                            "ends_on",
                            "ended_by",
                            "ended_at",
                            "end_self_approved",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "core_capital_figure" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V150 (#625): nobody rewrites who stands for which loan, for how much, or how it
            // falls; nor which account a guarantee holds.
            "guarantee" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "loan_account_id",
                            "status",
                            "member_acknowledgement_id",
                            "secured_principal",
                            "exposure",
                            "shortfall",
                            "activated_on",
                            "ended_on",
                            "proposed_by",
                            "proposed_at",
                            "approved_by",
                            "approved_at",
                            "self_approved",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "guarantee_lien" to
                appendOnly.copy(
                    updatableColumns =
                        setOf("amount", "updated_at", "updated_by", "row_version"),
                ),
            "guarantee_movement" to appendOnly,
            // V145 (#614): nobody rewrites which loan a waiver is of, or how much. The reason only
            // so that erasure can overwrite it.
            "loan_adjustment" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "request_reason",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "loan_movement_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V136 (#600): nobody rewrites whom a refund is for or its amount, nor what an offset
            // pays, how much was asked and when the member was told.
            "deposit_refund" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "attempt",
                            "row_version",
                            "status",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            "deposit_offset" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "decided_at",
                            "decided_by",
                            "decision_reason",
                            "fees_amount",
                            "interest_amount",
                            "principal_amount",
                            "request_reason",
                            "row_version",
                            "self_approved",
                            "status",
                            "updated_at",
                            "updated_by",
                        ),
                ),
            // V135 (#599): whose savings, since when and under what rule is never rewritten.
            "unclaimed_asset_case" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "member_told_on",
                            "kin_told_on",
                            "notice_ends_on",
                            "meeting_document_id",
                            "proposed_by",
                            "proposed_at",
                            "return_reason",
                            "decided_by",
                            "decided_at",
                            "self_approved",
                            "amount",
                            "movement_id",
                            "restored_movement_id",
                            "external_reference",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V132 (#595): the account, the amount and the notice of a withdrawal stay as made.
            "savings_withdrawal" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "channel",
                            "signed_by",
                            "movement_id",
                            "payout_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V131 (#593): nobody rewrites a declared rate, its product or its year, or what an
            // account earns by it.
            "rebate_declaration" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "total_gross",
                            "meeting_document_id",
                            "withholding_tax_percent",
                            "pack_version_id",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "self_approved",
                            "reversed_by",
                            "reversed_at",
                            "reversed_on",
                            "reversal_reason",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "rebate_allocation" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "posting_journal_id",
                            "posted_on",
                            "withholding_tax",
                            "net",
                            "tax_journal_id",
                            "taxed_on",
                            "payment_attempt",
                            "payment_journal_id",
                            "paid_on",
                            "paid_route",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "rebate_payment_return" to appendOnly,
            // V144 (#612): the same for a day of loans.
            "loan_accrual_run" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "last_loan_id",
                            "loans",
                            "total_accrued",
                            "carried_out",
                            "journal_entry_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V130 (#592): whose day a run is, and what it began with, is never rewritten.
            "interest_accrual_run" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "last_account_id",
                            "accounts",
                            "total_accrued",
                            "carried_out",
                            "not_taken_back",
                            "journal_entry_id",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V129 (#591): the same as a share opening's lines below.
            "deposit_opening_line" to
                Narrowed(
                    setOf("SELECT", "INSERT", "DELETE"),
                    setOf("updated_at", "updated_by", "row_version"),
                ),
            // V148 (#618): the same for the loans of the old books.
            "loan_opening_line" to
                Narrowed(
                    setOf("SELECT", "INSERT", "DELETE"),
                    setOf("updated_at", "updated_by", "row_version"),
                ),
            // V104 (#557): a draft's opening lines are replaced whole, never rewritten in place.
            "share_opening_line" to
                Narrowed(
                    setOf("SELECT", "INSERT", "DELETE"),
                    setOf("updated_at", "updated_by", "row_version"),
                ),
            // V63 (#508): a limit's subject, class, currency, amount and start are never rewritten;
            // a change is a successor. Its decision, its supersession and its window's end are the
            // only columns the application role moves.
            "authority_limit" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "effective_to",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V65 (#512): a binding's tenant, pack and requester are never rewritten; a change is a
            // successor or a withdraw-and-replace, and no row is deleted.
            "organisation_regulatory_binding" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "effective_from",
                            "effective_to",
                            "approved_by",
                            "decided_at",
                            "decision_reason",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V72 (#521, ADR 0061 D7): reporting lines are reference data a migration writes, so
            // the application only reads them. A classification is replaced by line, never moved.
            "reporting_line" to Narrowed(setOf("SELECT")),
            "gl_account_classification" to
                Narrowed(
                    setOf("SELECT", "INSERT", "DELETE"),
                    setOf("reporting_line_id", "updated_at", "updated_by", "row_version"),
                ),
            // V73 (#523): templates are migration-only reference data; an adoption's request is
            // fixed and only its decision is written; the log is insert-only.
            "chart_template" to Narrowed(setOf("SELECT")),
            "chart_template_account" to Narrowed(setOf("SELECT")),
            "chart_template_adoption" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "status_reason",
                            "decided_by",
                            "decided_at",
                            "account_count",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "chart_template_adoption_transition_log" to appendOnly,
            // V76 (#532): the member register is never deleted from, and its log is append-only.
            "member" to Narrowed(setOf("SELECT", "INSERT", "UPDATE")),
            "member_person" to Narrowed(setOf("SELECT", "INSERT", "UPDATE")),
            "member_address" to Narrowed(setOf("SELECT", "INSERT", "UPDATE")),
            "member_transition_log" to appendOnly,
            // V83 (#539): a related party is ended, never deleted.
            "member_related_party" to Narrowed(setOf("SELECT", "INSERT", "UPDATE")),
            // V85 (#541): a removed signatory is ended, never deleted.
            "member_signatory" to Narrowed(setOf("SELECT", "INSERT", "UPDATE")),
            // V86 (#542): a consent is appended; a request's answer is written once, and neither
            // is deleted.
            "member_consent" to appendOnly,
            "data_subject_request" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "outcome_code",
                            "refusal_reason",
                            "completed_by",
                            "completed_at",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V87 (#543): which member, type and stored object a document row names is never
            // rewritten, and no row is deleted.
            "member_document" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "expires_on",
                            "payment_reference",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V88 (#545): who proposed a change, for whom and over which sections is never
            // rewritten; the payload is only re-sealed or erased, and no row is deleted.
            "member_revision" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "payload_enc",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V93 (#547): whose request it is, what was asked and who asked are never rewritten;
            // the reason is only erased, and no row is deleted.
            "member_status_request" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "reason",
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V93 (#547): whose exit it is, its kind, dates and requester are never rewritten,
            // and no row is deleted.
            "member_exit" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "death_record_document_id",
                            "resolution_recorded_by",
                            "signed_form_document_id",
                            "resolution_reference",
                            "status",
                            "clearance",
                            "withdrawal_requested_by",
                            "withdrawal_requested_at",
                            "withdrawal_reason",
                            "decided_by",
                            "decided_at",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V89 (#546): whose review it is and when it was due are never rewritten, and no row
            // is deleted.
            // V94 (#548): whose request it is, what it is for and when it ends are never
            // rewritten, and no row is deleted.
            "member_acknowledgement" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "method",
                            "code_hmac",
                            "code_expires_at",
                            "codes_sent",
                            "failed_attempts",
                            "signed_form_document_id",
                            "recorded_by",
                            "recorded_at",
                            "confirmed_by",
                            "confirmed_at",
                            "decided_at",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V96 (#549): whose batch it is, its file and who uploaded it are never rewritten.
            "member_import_batch" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "row_count",
                            "member_count",
                            "error_count",
                            "warning_count",
                            "flagged_count",
                            "highest_legacy_number",
                            "report",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "applied_at",
                            "failure_code",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "kyc_review" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "completed_on",
                            "outcome",
                            "submitted_by",
                            "submitted_at",
                            "decided_by",
                            "decided_at",
                            "return_reason",
                            "last_reminder",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V90: a history reason is written once; erasure nulls it, and no row is deleted.
            "member_transition_reason" to
                appendOnly.copy(updatableColumns = setOf("reason", "updated_at", "updated_by")),
            // V95: what was asked and why it was refused; erasure overwrites the two reasons.
            "member_exit_dropped_cancellation" to
                appendOnly.copy(
                    updatableColumns =
                        setOf("request_reason", "rejection_reason", "updated_at", "updated_by"),
                ),
            // V78 (#535): a document's sealed key and state only; what it is and where it lives is
            // never rewritten, and no row is deleted: a purged one is evidence.
            "stored_object" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "object_key_enc",
                            "status",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V81 (#537): an index key is only re-sealed; an identifier's value and member are
            // never rewritten beyond re-key and erasure, and neither is deleted.
            "tenant_blind_index_key" to
                appendOnly.copy(
                    updatableColumns =
                        setOf("index_key_enc", "updated_at", "updated_by", "row_version"),
                ),
            "member_identifier" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "value_enc",
                            "blind_index",
                            "is_live",
                            "superseded_at",
                            "verification_status",
                            "expires_on",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V84 (#540): an employer's code and tenant are never rewritten, nor an employment's
            // member, employer, period or index; neither is deleted.
            "employer" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "name",
                            "check_off_code",
                            "status",
                            "proposed_name",
                            "proposed_check_off_code",
                            "proposed_status",
                            "proposed_by",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "proposal_withdrawn",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            "member_employment" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "payroll_number_enc",
                            // V86 (#542): erasure nulls the number and its index together.
                            "payroll_blind_index",
                            "ended_at",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V92 (ADR 0066): who asked for which switch to go off, and why, is never rewritten.
            "maker_checker_switch_request" to
                appendOnly.copy(
                    updatableColumns =
                        setOf(
                            "status",
                            "decided_by",
                            "decided_at",
                            "decision_reason",
                            "updated_at",
                            "updated_by",
                            "row_version",
                        ),
                ),
            // V82 (#538): identity verification evidence is never rewritten or removed.
            "identity_verification" to appendOnly,
            "gl_account" to Narrowed(setOf("SELECT", "INSERT", "UPDATE")),
            "audit_event" to Narrowed(setOf("SELECT", "INSERT", "DELETE")),
            "flyway_schema_history" to Narrowed(setOf("SELECT")),
        )

    /**
     * Name prefixes of the tables the starters (JobRunr, the Namastack outbox, Spring Modulith's
     * `event_publication`) create through the pool, which belong in `platform_runtime`, never in
     * `public` (`V42`).
     */
    val STARTER_TABLE_PREFIXES: List<String> = listOf("jobrunr_", "outbox_", "event_publication")
}
