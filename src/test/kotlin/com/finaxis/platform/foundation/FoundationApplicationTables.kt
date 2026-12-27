package com.finaxis.platform.foundation

/**
 * Every application-owned table, in the order `ORDER BY table_name` returns them.
 *
 * `V1` created the first 23; `V6` added the five fiscal-calendar and chart-of-accounts tables; `V7`
 * added the three journal tables; `V8` added the four posting-rule tables; `V9` the reconciliation
 * evidence table; `V10` the three manual-journal tables; `V14` the daily-balance projection; `V22`
 * the permission view-requirement join table; `V33` the role transition log; `V43` the
 * daily-balance rebuild evidence and the manual-journal revisions; `V47` the fiscal-period close
 * request; `V54` the two FX-revaluation evidence tables; `V59` the four regulatory pack
 * tables; `V60` the configuration change log; `V61` the tenant data keys; `V62` the business
 * calendar's two tables; `V63` the authority limits; `V65` the tenant's regulatory
 * binding; `V69` the account-mapping set, its log and its mapping rows; `V71` the opening-balance
 * batch, its lines and its log; `V72` the reporting lines and the account classifications; `V73`
 * the chart templates, their accounts, the adoption and its log; `V74` the surplus
 * appropriation, its lines and its log; `V76` the member register's four tables; `V77` the by-law
 * versions and their parameters; `V78` the document store's metadata; `V80` the message templates
 * and their dispatches; `V81` the blind index keys and the member identifiers; `V82` the
 * identity verification evidence; `V83` the
 * members' related parties; `V84` the employer register and member employments; `V85` the member
 * signatories; `V101` the share products and their versions;
 * `V102` the share accounts, their movements, balances and reversals, and the capital total.
 * Starter-managed tables — `outbox_record`, `event_publication` and JobRunr's — are deliberately
 * absent: they live outside Flyway and carry no `guid`, so the conventions asserted against this
 * list do not apply to them.
 *
 * This list is hand-maintained on purpose. `FoundationSchemaGuidTests` compares it for **equality**
 * against what the database holds, so a migration that adds a table without adding it here fails
 * rather than silently escaping the identifier conventions.
 */
val APPLICATION_TABLES =
    listOf(
        "accounting_fiscal_period",
        "accounting_fiscal_year",
        "api_idempotency_record",
        "audit_event",
        "authority_limit",
        "balance_watch_threshold",
        "branch",
        "branch_transition_log",
        "business_calendar_closure",
        "business_date",
        "business_date_history",
        "bylaw_parameter",
        "bylaw_policy_version",
        "cash_transfer",
        "chart_template",
        "chart_template_account",
        "chart_template_adoption",
        "chart_template_adoption_transition_log",
        "checkoff_cycle",
        "checkoff_remittance",
        "checkoff_remittance_line",
        "checkoff_schedule_line",
        "cheque",
        "configuration_change",
        "control_account_reconciliation_run",
        "data_subject_request",
        "dividend_allocation",
        "dividend_declaration",
        "dividend_product_rate",
        "employer",
        "exchange_rate",
        "exchange_rate_tolerance",
        "file_profile",
        "fiscal_period_close_request",
        "fiscal_period_transition_log",
        "fx_revaluation_line",
        "fx_revaluation_run",
        "gl_account",
        "gl_account_classification",
        "gl_account_daily_balance",
        "gl_account_daily_balance_rebuild",
        "gl_account_mapping",
        "gl_account_mapping_set",
        "gl_account_mapping_set_transition_log",
        "gl_account_transition_log",
        "identity_dispatch_log",
        "identity_verification",
        "journal_entry",
        "journal_line",
        "keycloak_identity_link",
        "kyc_review",
        "maker_checker_switch_request",
        "manual_journal",
        "manual_journal_line",
        "manual_journal_revision",
        "manual_journal_transition_log",
        "market_public_holiday",
        "member",
        "member_acknowledgement",
        "member_address",
        "member_consent",
        "member_document",
        "member_employment",
        "member_exit",
        "member_exit_dropped_cancellation",
        "member_identifier",
        "member_import_batch",
        "member_payout_account",
        "member_person",
        "member_related_party",
        "member_revision",
        "member_signatory",
        "member_status_request",
        "member_transition_log",
        "member_transition_reason",
        "membership_permission",
        "notification_dispatch",
        "notification_template",
        "opening_balance_batch",
        "opening_balance_batch_transition_log",
        "opening_balance_line",
        "organisation",
        "organisation_initial_administrator_bootstrap",
        "organisation_regulatory_binding",
        "organisation_setting",
        "organisation_transition_log",
        "payout_batch",
        "payout_instruction",
        "permission",
        "permission_view_requirement",
        "posting_request",
        "posting_rule",
        "posting_rule_leg",
        "posting_rule_version",
        "posting_rule_version_transition_log",
        "receipt",
        "receipt_allocation",
        "receipt_reversal",
        "reconciliation_exception",
        "reference_sequence",
        "regulatory_pack",
        "regulatory_pack_version",
        "regulatory_pack_version_transition_log",
        "regulatory_parameter",
        "reporting_line",
        "role",
        "role_permission",
        "role_transition_log",
        "settlement_account",
        "share_account",
        "share_balance",
        "share_capital_total",
        "share_movement",
        "share_offset",
        "share_opening_line",
        "share_product",
        "share_product_version",
        "share_reversal",
        "share_transfer",
        "statement_import",
        "statement_line",
        "stored_object",
        "surplus_appropriation",
        "surplus_appropriation_line",
        "surplus_appropriation_transition_log",
        "suspense_item",
        "suspense_resolution",
        "teller_approval",
        "tenant_blind_index_key",
        "tenant_data_key",
        "till",
        "till_movement",
        "till_session",
        "user_account",
        "user_account_transition_log",
        "user_branch_assignment",
        "user_organisation_membership",
        "user_organisation_membership_transition_log",
        "user_role_assignment",
    )
