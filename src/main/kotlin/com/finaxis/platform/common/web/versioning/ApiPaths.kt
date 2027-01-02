package com.finaxis.platform.common.web.versioning

import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import java.util.UUID

/**
 * Canonical public API path constants.
 */
object ApiPaths {
    /**
     * The version segment of the baseline API, as it appears in the URL. It is also the `version`
     * every controller mapping declares, so Spring's native API versioning
     * (`ApiVersioningConfiguration`) and the path cannot drift apart.
     */
    const val VERSION = "v1"

    /** Baseline public API namespace. */
    const val API_V1 = "/api/$VERSION"

    /**
     * The mapping of every controller, relative to the version: Spring prefixes it with
     * `/api/{version}` (`ApiVersioningConfiguration`), and each controller declares
     * `version = VERSION`. A path is written here once; the absolute constants below, which
     * clients, `Location` headers and tests use, are derived from it.
     */
    object Routes {
        /** Authentication and active-context API namespace. */
        const val AUTH = "/auth"

        /** Reserved platform administration namespace. */
        const val PLATFORM = "/platform"

        /** Platform tenant administration endpoint namespace. */
        const val PLATFORM_TENANTS = "$PLATFORM/tenants"

        /** Platform-organisation audit log endpoint namespace (read-only). */
        const val PLATFORM_AUDIT_EVENTS = "$PLATFORM/audit-events"

        /** Platform tenant data-key endpoint namespace: the KEK re-wrap (#505). */
        const val PLATFORM_DATA_KEYS = "$PLATFORM/data-keys"

        /** The background jobs whose retries have ended (ADR 0063). */
        const val PLATFORM_FAILED_JOBS = "$PLATFORM/failed-jobs"

        /** Platform pending-approval count endpoint namespace (read-only badge counts). */
        const val PLATFORM_APPROVALS = "$PLATFORM/approvals"

        /** The default member message templates, the platform's to edit (ADR 0062). */
        const val PLATFORM_NOTIFICATION_TEMPLATES = "$PLATFORM/notification-templates"

        /** Platform market public holidays, single-step and global (#507, ADR 0060 Q7). */
        const val PLATFORM_MARKET_HOLIDAYS = "$PLATFORM/market-holidays"

        /** Platform regulatory packs and their versions (#513, ADR 0060 W1, W2). */
        const val PLATFORM_REGULATORY_PACKS = "$PLATFORM/regulatory-packs"

        /** A tenant's regulatory bindings, under the platform tenant (#513, ADR 0060 W3). */
        const val PLATFORM_TENANT_REGULATORY_BINDINGS =
            "$PLATFORM_TENANTS/{tenant_id}/regulatory-bindings"

        /** Active tenant endpoint namespace. */
        const val TENANT = "/tenant"

        /** The active tenant's regulatory profile: market, pack, version and parameters (#513). */
        const val TENANT_REGULATORY_PROFILE = "$TENANT/regulatory-profile"

        /** Branch management endpoint namespace. */
        const val BRANCHES = "/branches"

        /** Tenant membership management endpoint namespace. */
        const val MEMBERSHIPS = "$TENANT/memberships"

        /** Tenant branch-assignment management endpoint namespace. */
        const val BRANCH_ASSIGNMENTS = "$TENANT/branch-assignments"

        /** Tenant role management endpoint namespace. */
        const val ROLES = "$TENANT/roles"

        /** Tenant role-assignment management endpoint namespace. */
        const val ROLE_ASSIGNMENTS = "$TENANT/role-assignments"

        /** Tenant permission catalogue endpoint namespace. */
        const val PERMISSIONS = "$TENANT/permissions"

        /** Tenant user management endpoint namespace. */
        const val TENANT_USERS = "$TENANT/users"

        /** Platform-wide user lifecycle endpoint namespace. */
        const val PLATFORM_USERS = "$PLATFORM/users"

        /** Tenant setup-level settings endpoint namespace. */
        const val TENANT_SETTINGS = "$TENANT/settings"

        /** Tenant controlled business date endpoint namespace (singleton resource). */
        const val BUSINESS_DATE = "$TENANT/business-date"
        const val BUSINESS_DATE_OVERRIDES = "$BUSINESS_DATE/overrides"

        /** Tenant business calendar namespace: holidays and branch or tenant closures (#507). */
        const val BUSINESS_CALENDAR = "$TENANT/business-calendar"

        /** Tenant pending-approval count endpoint namespace (read-only badge counts). */
        const val TENANT_APPROVALS = "$TENANT/approvals"

        /** Tenant global search endpoint (one bounded page per directory type, read-only). */
        const val SEARCH = "$TENANT/search"

        /** Tenant audit event administration endpoint namespace. */
        const val AUDIT_EVENTS = "$TENANT/audit-events"

        /** Tenant configuration change log (read-only, #504, ADR 0060 D9). */
        const val CONFIGURATION_CHANGES = "$TENANT/configuration-changes"

        /** Tenant authority limits per role and user (#508, ADR 0060 D10 and Q11). */
        const val AUTHORITY_LIMITS = "$TENANT/authority-limits"
        const val BYLAWS = "$TENANT/bylaws"

        /** Which decisions of the tenant need a second person (ADR 0066). */
        const val MAKER_CHECKER_SWITCHES = "$TENANT/maker-checker-switches"

        /** Requests to turn a maker-checker switch off (ADR 0066). */
        const val MAKER_CHECKER_SWITCH_REQUESTS = "$TENANT/maker-checker-switch-requests"

        /** The tenant's employer register (#540). */
        const val EMPLOYERS = "$TENANT/employers"

        /** Member message templates (#536). */
        const val NOTIFICATION_TEMPLATES = "$TENANT/notification-templates"

        /** The tenant's share products (#553, ADR 0064). */
        const val SHARE_PRODUCTS = "$TENANT/share-products"

        /** The versioned terms of the tenant's share products (#553, ADR 0064 S11). */
        const val SHARE_PRODUCT_VERSIONS = "$TENANT/share-product-versions"

        /** Non-withdrawable member deposit products (#587). */
        const val BOSA_PRODUCTS = "$TENANT/bosa-products"

        /** Versions of the terms of member deposit products (#587). */
        const val BOSA_PRODUCT_VERSIONS = "$TENANT/bosa-product-versions"

        /** Savings and term deposit products (#587). */
        const val SAVINGS_PRODUCTS = "$TENANT/savings-products"

        /** Versions of the terms of savings products (#587). */
        const val SAVINGS_PRODUCT_VERSIONS = "$TENANT/savings-product-versions"

        /** Members' accounts of non-withdrawable deposits (#588). */
        const val BOSA_ACCOUNTS = "/deposits/bosa-accounts"

        /** Requests for acts on those accounts (#588). */
        const val BOSA_ACCOUNT_REQUESTS = "/deposits/bosa-account-requests"

        /** Members behind with their monthly contributions (#598). */
        const val BOSA_CONTRIBUTION_ARREARS = "/deposits/bosa-contribution-arrears"

        /** Members' savings accounts (#588). */
        const val SAVINGS_ACCOUNTS = "/deposits/savings-accounts"

        /** Requests for acts on savings accounts (#588). */
        const val SAVINGS_ACCOUNT_REQUESTS = "/deposits/savings-account-requests"

        /** What waits for a decision in deposits and savings (#585). */
        const val DEPOSIT_APPROVALS = "/deposits/approvals"

        /** Withdrawals of savings and the notices of them (#595). */
        const val SAVINGS_WITHDRAWALS = "/deposits/savings-withdrawals"

        /** Savings their members no longer claim (#599). */
        const val UNCLAIMED_SAVINGS = "/deposits/unclaimed-savings"

        /** What members who left were sent of their deposits (#600). */
        const val BOSA_REFUNDS = "/deposits/bosa-refunds"

        /** What members who left were sent of their savings (#600). */
        const val SAVINGS_REFUNDS = "/deposits/savings-refunds"

        /** Loans paid from members' deposits (#600). */
        const val BOSA_OFFSETS = "/deposits/bosa-offsets"

        /** Loans paid from members' savings (#600). */
        const val SAVINGS_OFFSETS = "/deposits/savings-offsets"

        /** All that a member holds in deposits and savings (#594). */
        const val MEMBER_DEPOSIT_STATEMENTS = "/deposits/member-statements"

        /** What members' non-withdrawable deposits held, behind an opening batch (#591). */
        const val BOSA_OPENINGS = "/deposits/bosa-openings"

        /** The yearly interest declared on non-withdrawable member deposits (#593). */
        const val BOSA_INTEREST_DECLARATIONS = "/deposits/bosa-interest-declarations"

        /** What members' savings accounts held, behind an opening batch (#591). */
        const val SAVINGS_OPENINGS = "/deposits/savings-openings"

        /** Who approves which loans (#606). */
        const val LOAN_APPROVAL_POLICIES = "$TENANT/loan-approval-policies"

        /** Loan products and the versions of each (#605). */
        const val LOAN_PRODUCTS = "$TENANT/loan-products"

        /** One version of a loan product's terms, and its decision (#605). */
        const val LOAN_PRODUCT_VERSIONS = "$TENANT/loan-product-versions"

        /** The register of insiders (#606). */
        const val LOAN_INSIDERS = "/loan-insiders"

        /** Applications for a loan (#608). */
        const val LOAN_APPLICATIONS = "/loan-applications"

        /** Loans, their schedules and movements (#609). */
        const val LOANS = "/loans"

        /** What people ask to waive of loans (#614). */
        const val LOAN_WAIVERS = "/loan-waivers"

        /** What waits for a decision in lending, but for the applications (#603). */
        const val LOAN_APPROVALS = "/loan-approvals"

        /** The loans that ran in the old books, behind an opening batch. */
        const val LOAN_OPENINGS = "/loan-openings"

        /** Members who stand for the loans of others (#625). */
        const val GUARANTEES = "/guarantees"

        /** The society's core capital (#606). */
        const val CORE_CAPITAL_FIGURES = "$TENANT/core-capital-figures"

        /** The accounts money moves through (#568, ADR 0067 M2). */
        const val SETTLEMENT_ACCOUNTS = "$TENANT/settlement-accounts"

        /** The layouts of payment files (#568, ADR 0067 M9). */
        const val PAYMENT_FILE_PROFILES = "$TENANT/payment-file-profiles"

        /** Tills and vaults, the sessions of who holds them and the cash between them (#570). */
        const val TILLS = "/tills"
        const val TILL_SESSIONS = "/till-sessions"
        const val TELLER_APPROVALS = "/teller-approvals"

        /** Everything in payments that waits for a decision. */
        const val PAYMENT_APPROVALS = "/payment-approvals"
        const val CASH_TRANSFERS = "/cash-transfers"

        /** Money between the vaults, banks and floats (#576). */
        const val TREASURY_TRANSFERS = "/treasury-transfers"

        /** The statement files of settlement accounts (#571). */
        const val STATEMENT_IMPORTS = "$TENANT/statement-imports"

        /** Money on its way to members, its files and where members are paid (#572). */
        const val PAYOUTS = "/payouts"
        const val PAYOUT_BATCHES = "/payout-batches"
        const val MEMBER_PAYOUT_ACCOUNTS = "/member-payout-accounts"

        /** Money received and the requests to undo it (#573). */
        const val RECEIPTS = "/receipts"
        const val RECEIPT_REVERSALS = "/receipt-reversals"

        /** The cheques of members and of the society (#580). */
        const val CHEQUES = "/cheques"

        /** Money nobody recognises and whose it is said to be (#577). */
        const val SUSPENSE_ITEMS = "/suspense-items"
        const val SUSPENSE_RESOLUTIONS = "/suspense-resolutions"

        /** What statements and the books do not agree on (#579). */
        const val RECONCILIATION_EXCEPTIONS = "/reconciliation-exceptions"

        /** Why something stays open when a business day ends (#582). */
        const val DAY_END_CARRY_FORWARDS = "/day-end-carry-forwards"

        /** What employers deduct from their staff (#575). */
        const val CHECKOFF_CYCLES = "/checkoff-cycles"

        /** What employers say they deducted, and their payments for it. */
        const val CHECKOFF_REMITTANCES = "/checkoff-remittances"

        /** Members' share accounts and their movements (#554, ADR 0064). */
        const val SHARE_ACCOUNTS = "/share-accounts"
        const val SHARE_MOVEMENTS = "/share-movements"

        /** The payments for shares an officer records (#555). */
        const val SHARE_CONTRIBUTIONS = "/share-contributions"

        /** Requests to reverse a share movement (#554, ADR 0064 S19). */
        const val SHARE_REVERSALS = "/share-reversals"

        /** Transfers of shares between members (#556, ADR 0064 S20). */
        const val SHARE_TRANSFERS = "/share-transfers"

        /** What members' shares were when the society moved to Finaxis (#557, ADR 0064 S7). */
        const val SHARE_OPENINGS = "/share-openings"

        /** Offsets of shares against a loan (#558, ADR 0064 S5). */
        const val SHARE_OFFSETS = "/share-offsets"

        /** Dividends declared out of a surplus appropriation (#559, ADR 0064 S6). */
        const val DIVIDEND_DECLARATIONS = "/dividend-declarations"

        /** Members behind with their compulsory shares (#560, ADR 0064 S8). */
        const val SHARE_BUILDUP_ARREARS = "/share-buildup-arrears"

        /** SACCO member register endpoint namespace (ADR 0062). */
        const val MEMBERS = "/members"
        const val MEMBER_CHANGES = "/member-changes"
        const val KYC_REVIEWS = "/kyc-reviews"
        const val MEMBER_STATUS_REQUESTS = "/member-status-requests"
        const val MEMBER_EXITS = "/member-exits"
        const val MEMBER_ACKNOWLEDGEMENTS = "/member-acknowledgements"

        /** Imports of an old register into the member register (#549). */
        const val MEMBER_IMPORTS = "/member-imports"

        /** Data-subject requests of the people whose data is held (#542). */
        const val DATA_SUBJECT_REQUESTS = "/data-subject-requests"

        /** Accounting endpoint namespace. */
        const val ACCOUNTING = "/accounting"

        /** Chart-of-accounts (general-ledger account) endpoint namespace. */
        const val ACCOUNTING_GL_ACCOUNTS = "$ACCOUNTING/gl-accounts"

        /** Fiscal-year (calendar) endpoint namespace. */
        const val ACCOUNTING_FISCAL_YEARS = "$ACCOUNTING/fiscal-years"

        /** Fiscal-period endpoint namespace. */
        const val ACCOUNTING_FISCAL_PERIODS = "$ACCOUNTING/fiscal-periods"

        /** Fiscal-period close-request decision endpoint namespace. */
        const val ACCOUNTING_FISCAL_PERIOD_CLOSE_REQUESTS =
            "$ACCOUNTING/fiscal-period-close-requests"

        /** Posting-rule endpoint namespace. */
        const val ACCOUNTING_POSTING_RULES = "$ACCOUNTING/posting-rules"

        /** Posting-rule version endpoint namespace. */
        const val ACCOUNTING_POSTING_RULE_VERSIONS = "$ACCOUNTING/posting-rule-versions"

        /** Manual-journal endpoint namespace. */
        const val ACCOUNTING_MANUAL_JOURNALS = "$ACCOUNTING/manual-journals"

        /** Posted-journal (search, detail, lineage and reversal) endpoint namespace. */
        const val ACCOUNTING_JOURNALS = "$ACCOUNTING/journals"

        /** Control-account endpoint namespace (reconciliation runs are a sub-resource of one). */
        const val ACCOUNTING_CONTROL_ACCOUNTS = "$ACCOUNTING/control-accounts"

        /** Reconciliation-run endpoint namespace (a run's sign-off). */
        const val ACCOUNTING_RECONCILIATION_RUNS = "$ACCOUNTING/reconciliation-runs"

        /** Daily-balance rebuild history endpoint namespace (read-only). */
        const val ACCOUNTING_DAILY_BALANCE_REBUILDS = "$ACCOUNTING/daily-balance-rebuilds"

        /** Accounting report (trial balance, ledger, roll-up and statements) endpoint namespace. */
        const val ACCOUNTING_REPORTS = "$ACCOUNTING/reports"

        /** Reference exchange-rate (propose, decide, list and detail) endpoint namespace. */
        const val ACCOUNTING_EXCHANGE_RATES = "$ACCOUNTING/exchange-rates"

        /** Exchange-rate tolerance (propose, decide, retire, list and detail) namespace. */
        const val ACCOUNTING_EXCHANGE_RATE_TOLERANCES = "$ACCOUNTING/exchange-rate-tolerances"

        /** Period-end foreign-currency revaluation (preview, run, list and detail) namespace. */
        const val ACCOUNTING_FX_REVALUATIONS = "$ACCOUNTING/fx-revaluations"

        /** Balance-watch threshold (propose, decide, list and detail) namespace. */
        const val ACCOUNTING_BALANCE_WATCH_THRESHOLDS = "$ACCOUNTING/balance-watch-thresholds"

        /** Opening-balance batches (prepare, submit, approve, reject, reverse and reads) (#520). */
        const val ACCOUNTING_OPENING_BALANCES = "$ACCOUNTING/opening-balances"

        /** Surplus appropriations (prepare, submit, approve, reject, reverse and reads) (#524). */
        const val ACCOUNTING_SURPLUS_APPROPRIATIONS = "$ACCOUNTING/surplus-appropriations"

        /** Account-role mapping set (propose, approve, list and detail) namespace (#518). */
        const val ACCOUNTING_ACCOUNT_MAPPING_SETS = "$ACCOUNTING/account-mapping-sets"

        /** What awaits an accounting approval by the caller: list and counts (ADR 0038). */
        const val ACCOUNTING_APPROVALS = "$ACCOUNTING/approvals"

        /** Classification reads: reporting lines, requirements and unclassified accounts (#521). */
        const val ACCOUNTING_CLASSIFICATIONS = "$ACCOUNTING/classifications"

        /** Chart templates of the tenant's pack: list and preview (#523). */
        const val ACCOUNTING_CHART_TEMPLATES = "$ACCOUNTING/chart-templates"

        /** Chart-template adoption (request, decide, withdraw, list and detail) (#523). */
        const val ACCOUNTING_CHART_TEMPLATE_ADOPTIONS = "$ACCOUNTING/chart-template-adoptions"

        /** Platform reads of the chart templates of every pack (#523). */
        const val PLATFORM_CHART_TEMPLATES = "$PLATFORM/chart-templates"

        /** Platform reads of a pack's reporting lines (#523). */
        const val PLATFORM_REPORTING_LINES = "$PLATFORM/reporting-lines"
    }

    /** Authentication and active-context API namespace. */
    const val AUTH = "$API_V1${Routes.AUTH}"

    /** Reserved platform administration namespace. */
    const val PLATFORM = "$API_V1${Routes.PLATFORM}"

    /** Platform tenant administration endpoint namespace. */
    const val PLATFORM_TENANTS = "$API_V1${Routes.PLATFORM_TENANTS}"

    /** Platform-organisation audit log endpoint namespace (read-only). */
    const val PLATFORM_AUDIT_EVENTS = "$API_V1${Routes.PLATFORM_AUDIT_EVENTS}"

    /** Platform tenant data-key endpoint namespace: the KEK re-wrap (#505). */
    const val PLATFORM_DATA_KEYS = "$API_V1${Routes.PLATFORM_DATA_KEYS}"

    /** The background jobs whose retries have ended (ADR 0063). */
    const val PLATFORM_FAILED_JOBS = "$API_V1${Routes.PLATFORM_FAILED_JOBS}"

    /** Platform pending-approval count endpoint namespace (read-only badge counts). */
    const val PLATFORM_APPROVALS = "$API_V1${Routes.PLATFORM_APPROVALS}"

    /** Platform market public holidays, single-step and global (#507, ADR 0060 Q7). */
    const val PLATFORM_MARKET_HOLIDAYS = "$API_V1${Routes.PLATFORM_MARKET_HOLIDAYS}"

    /** The default member message templates (ADR 0062). */
    const val PLATFORM_NOTIFICATION_TEMPLATES =
        "$API_V1${Routes.PLATFORM_NOTIFICATION_TEMPLATES}"

    /** Platform regulatory packs and their versions (#513). */
    const val PLATFORM_REGULATORY_PACKS = "$API_V1${Routes.PLATFORM_REGULATORY_PACKS}"

    /** The active tenant's regulatory profile (#513). */
    const val TENANT_REGULATORY_PROFILE = "$API_V1${Routes.TENANT_REGULATORY_PROFILE}"

    /** The absolute bindings URL of the platform tenant [tenantId] (#513). */
    fun platformTenantRegulatoryBindings(tenantId: UUID): String =
        "$API_V1${Routes.PLATFORM_TENANT_REGULATORY_BINDINGS}".replace(
            "{tenant_id}",
            tenantId.toString(),
        )

    /** Active tenant endpoint namespace. */
    const val TENANT = "$API_V1${Routes.TENANT}"

    /** Branch management endpoint namespace. */
    const val BRANCHES = "$API_V1${Routes.BRANCHES}"

    /** Tenant membership management endpoint namespace. */
    const val MEMBERSHIPS = "$API_V1${Routes.MEMBERSHIPS}"

    /** Tenant branch-assignment management endpoint namespace. */
    const val BRANCH_ASSIGNMENTS = "$API_V1${Routes.BRANCH_ASSIGNMENTS}"

    /** Tenant role management endpoint namespace. */
    const val ROLES = "$API_V1${Routes.ROLES}"

    /** Tenant role-assignment management endpoint namespace. */
    const val ROLE_ASSIGNMENTS = "$API_V1${Routes.ROLE_ASSIGNMENTS}"

    /** Tenant permission catalogue endpoint namespace. */
    const val PERMISSIONS = "$API_V1${Routes.PERMISSIONS}"

    /** Tenant user management endpoint namespace. */
    const val TENANT_USERS = "$API_V1${Routes.TENANT_USERS}"

    /** Platform-wide user lifecycle endpoint namespace. */
    const val PLATFORM_USERS = "$API_V1${Routes.PLATFORM_USERS}"

    /** Tenant setup-level settings endpoint namespace. */
    const val TENANT_SETTINGS = "$API_V1${Routes.TENANT_SETTINGS}"

    /** Tenant controlled business date endpoint namespace (singleton resource). */
    const val BUSINESS_DATE = "$API_V1${Routes.BUSINESS_DATE}"
    const val BUSINESS_DATE_OVERRIDES = "$API_V1${Routes.BUSINESS_DATE_OVERRIDES}"

    /** Tenant business calendar namespace: holidays and branch or tenant closures (#507). */
    const val BUSINESS_CALENDAR = "$API_V1${Routes.BUSINESS_CALENDAR}"

    /** Tenant pending-approval count endpoint namespace (read-only badge counts). */
    const val TENANT_APPROVALS = "$API_V1${Routes.TENANT_APPROVALS}"

    /** Tenant global search endpoint (one bounded page per directory type, read-only). */
    const val SEARCH = "$API_V1${Routes.SEARCH}"

    /** Tenant audit event administration endpoint namespace. */
    const val AUDIT_EVENTS = "$API_V1${Routes.AUDIT_EVENTS}"

    /** Tenant configuration change log (read-only, #504, ADR 0060 D9). */
    const val CONFIGURATION_CHANGES = "$API_V1${Routes.CONFIGURATION_CHANGES}"

    /** Tenant authority limits per role and user (#508, ADR 0060 D10 and Q11). */
    const val AUTHORITY_LIMITS = "$API_V1${Routes.AUTHORITY_LIMITS}"
    const val BYLAWS = "$API_V1${Routes.BYLAWS}"

    /** Which decisions of the tenant need a second person (ADR 0066). */
    const val MAKER_CHECKER_SWITCHES = "$API_V1${Routes.MAKER_CHECKER_SWITCHES}"

    /** Requests to turn a maker-checker switch off (ADR 0066). */
    const val MAKER_CHECKER_SWITCH_REQUESTS = "$API_V1${Routes.MAKER_CHECKER_SWITCH_REQUESTS}"

    /** The tenant's employer register (#540). */
    const val EMPLOYERS = "$API_V1${Routes.EMPLOYERS}"

    /** Member message templates (#536). */
    const val NOTIFICATION_TEMPLATES = "$API_V1${Routes.NOTIFICATION_TEMPLATES}"

    /** The tenant's share products (#553, ADR 0064). */
    const val SHARE_PRODUCTS = "$API_V1${Routes.SHARE_PRODUCTS}"

    /** The versioned terms of the tenant's share products (#553, ADR 0064 S11). */
    const val SHARE_PRODUCT_VERSIONS = "$API_V1${Routes.SHARE_PRODUCT_VERSIONS}"

    /** Absolute URL of [Routes.BOSA_PRODUCTS]. */
    const val BOSA_PRODUCTS = "$API_V1${Routes.BOSA_PRODUCTS}"

    /** Absolute URL of [Routes.BOSA_PRODUCT_VERSIONS]. */
    const val BOSA_PRODUCT_VERSIONS = "$API_V1${Routes.BOSA_PRODUCT_VERSIONS}"

    /** Absolute URL of [Routes.SAVINGS_PRODUCTS]. */
    const val SAVINGS_PRODUCTS = "$API_V1${Routes.SAVINGS_PRODUCTS}"

    /** Absolute URL of [Routes.SAVINGS_PRODUCT_VERSIONS]. */
    const val SAVINGS_PRODUCT_VERSIONS = "$API_V1${Routes.SAVINGS_PRODUCT_VERSIONS}"

    /** Absolute URL of [Routes.BOSA_ACCOUNTS]. */
    const val BOSA_ACCOUNTS = "$API_V1${Routes.BOSA_ACCOUNTS}"

    /** Absolute URL of [Routes.BOSA_ACCOUNT_REQUESTS]. */
    const val BOSA_ACCOUNT_REQUESTS = "$API_V1${Routes.BOSA_ACCOUNT_REQUESTS}"

    /** Absolute URL of [Routes.SAVINGS_ACCOUNTS]. */
    const val SAVINGS_ACCOUNTS = "$API_V1${Routes.SAVINGS_ACCOUNTS}"

    /** Absolute URL of [Routes.SAVINGS_ACCOUNT_REQUESTS]. */
    const val SAVINGS_ACCOUNT_REQUESTS = "$API_V1${Routes.SAVINGS_ACCOUNT_REQUESTS}"

    /** Absolute URL of [Routes.DEPOSIT_APPROVALS]. */
    const val DEPOSIT_APPROVALS = "$API_V1${Routes.DEPOSIT_APPROVALS}"

    /** Absolute URL of [Routes.SAVINGS_WITHDRAWALS]. */
    const val SAVINGS_WITHDRAWALS = "$API_V1${Routes.SAVINGS_WITHDRAWALS}"

    /** Absolute URL of [Routes.MEMBER_DEPOSIT_STATEMENTS]. */
    const val MEMBER_DEPOSIT_STATEMENTS = "$API_V1${Routes.MEMBER_DEPOSIT_STATEMENTS}"

    /** Absolute URL of [Routes.BOSA_CONTRIBUTION_ARREARS]. */
    const val BOSA_CONTRIBUTION_ARREARS = "$API_V1${Routes.BOSA_CONTRIBUTION_ARREARS}"

    /** Absolute URL of [Routes.BOSA_INTEREST_DECLARATIONS]. */
    const val BOSA_INTEREST_DECLARATIONS = "$API_V1${Routes.BOSA_INTEREST_DECLARATIONS}"

    /** Absolute URL of [Routes.BOSA_OPENINGS]. */
    const val BOSA_OPENINGS = "$API_V1${Routes.BOSA_OPENINGS}"

    /** Absolute URL of [Routes.UNCLAIMED_SAVINGS]. */
    const val UNCLAIMED_SAVINGS = "$API_V1${Routes.UNCLAIMED_SAVINGS}"

    /** Absolute URL of [Routes.BOSA_REFUNDS]. */
    const val BOSA_REFUNDS = "$API_V1${Routes.BOSA_REFUNDS}"

    /** Absolute URL of [Routes.SAVINGS_REFUNDS]. */
    const val SAVINGS_REFUNDS = "$API_V1${Routes.SAVINGS_REFUNDS}"

    /** Absolute URL of [Routes.BOSA_OFFSETS]. */
    const val BOSA_OFFSETS = "$API_V1${Routes.BOSA_OFFSETS}"

    /** Absolute URL of [Routes.SAVINGS_OFFSETS]. */
    const val SAVINGS_OFFSETS = "$API_V1${Routes.SAVINGS_OFFSETS}"

    /** Absolute URL of [Routes.SAVINGS_OPENINGS]. */
    const val SAVINGS_OPENINGS = "$API_V1${Routes.SAVINGS_OPENINGS}"

    /** Absolute URL of [Routes.LOAN_APPROVAL_POLICIES]. */
    const val LOAN_APPROVAL_POLICIES = "$API_V1${Routes.LOAN_APPROVAL_POLICIES}"

    /** Absolute URL of [Routes.LOAN_PRODUCTS]. */
    const val LOAN_PRODUCTS = "$API_V1${Routes.LOAN_PRODUCTS}"

    /** Absolute URL of [Routes.LOAN_PRODUCT_VERSIONS]. */
    const val LOAN_PRODUCT_VERSIONS = "$API_V1${Routes.LOAN_PRODUCT_VERSIONS}"

    /** Absolute URL of [Routes.LOAN_INSIDERS]. */
    const val LOAN_INSIDERS = "$API_V1${Routes.LOAN_INSIDERS}"

    /** Absolute URL of [Routes.LOAN_APPLICATIONS]. */
    const val LOAN_APPLICATIONS = "$API_V1${Routes.LOAN_APPLICATIONS}"

    /** Absolute URL of [Routes.LOANS]. */
    const val LOANS = "$API_V1${Routes.LOANS}"

    /** Absolute URL of [Routes.LOAN_WAIVERS]. */
    const val LOAN_WAIVERS = "$API_V1${Routes.LOAN_WAIVERS}"

    /** Absolute URL of [Routes.LOAN_APPROVALS]. */
    const val LOAN_APPROVALS = "$API_V1${Routes.LOAN_APPROVALS}"

    /** Absolute URL of [Routes.GUARANTEES]. */
    const val GUARANTEES = "$API_V1${Routes.GUARANTEES}"

    /** Absolute URL of [Routes.LOAN_OPENINGS]. */
    const val LOAN_OPENINGS = "$API_V1${Routes.LOAN_OPENINGS}"

    /** Absolute URL of [Routes.CORE_CAPITAL_FIGURES]. */
    const val CORE_CAPITAL_FIGURES = "$API_V1${Routes.CORE_CAPITAL_FIGURES}"

    /** The accounts money moves through (#568, ADR 0067 M2). */
    const val SETTLEMENT_ACCOUNTS = "$API_V1${Routes.SETTLEMENT_ACCOUNTS}"

    /** The layouts of payment files (#568, ADR 0067 M9). */
    const val PAYMENT_FILE_PROFILES = "$API_V1${Routes.PAYMENT_FILE_PROFILES}"

    /** Tills and vaults (#570). */
    const val TILLS = "$API_V1${Routes.TILLS}"

    /** The days of the people who hold the tills (#570). */
    const val TILL_SESSIONS = "$API_V1${Routes.TILL_SESSIONS}"

    /** Cash above a teller's own limit, waiting for another person (#578). */
    const val TELLER_APPROVALS = "$API_V1${Routes.TELLER_APPROVALS}"

    /** Everything in payments that waits for a decision. */
    const val PAYMENT_APPROVALS = "$API_V1${Routes.PAYMENT_APPROVALS}"

    /** Cash moving between tills (#570). */
    const val CASH_TRANSFERS = "$API_V1${Routes.CASH_TRANSFERS}"

    /** Money between the vaults, banks and floats (#576). */
    const val TREASURY_TRANSFERS = "$API_V1${Routes.TREASURY_TRANSFERS}"

    /** Members' share accounts and their movements (#554, ADR 0064). */
    const val SHARE_ACCOUNTS = "$API_V1${Routes.SHARE_ACCOUNTS}"
    const val SHARE_MOVEMENTS = "$API_V1${Routes.SHARE_MOVEMENTS}"

    /** The statement files of settlement accounts (#571). */
    const val STATEMENT_IMPORTS = "$API_V1${Routes.STATEMENT_IMPORTS}"

    /** Money on its way to members (#572). */
    const val PAYOUTS = "$API_V1${Routes.PAYOUTS}"

    /** The files that pay them (#572). */
    const val PAYOUT_BATCHES = "$API_V1${Routes.PAYOUT_BATCHES}"

    /** Where members are paid, across the tenant (#572). */
    const val MEMBER_PAYOUT_ACCOUNTS = "$API_V1${Routes.MEMBER_PAYOUT_ACCOUNTS}"

    /** Money received (#573). */
    const val RECEIPTS = "$API_V1${Routes.RECEIPTS}"

    /** Requests to undo a receipt (#573). */
    const val RECEIPT_REVERSALS = "$API_V1${Routes.RECEIPT_REVERSALS}"

    /** The cheques of members and of the society (#580). */
    const val CHEQUES = "$API_V1${Routes.CHEQUES}"

    /** Items in suspense and their resolutions, as absolute URLs (#577). */
    const val SUSPENSE_ITEMS = "$API_V1${Routes.SUSPENSE_ITEMS}"
    const val SUSPENSE_RESOLUTIONS = "$API_V1${Routes.SUSPENSE_RESOLUTIONS}"

    /** What statements and the books do not agree on, as an absolute URL (#579). */
    const val RECONCILIATION_EXCEPTIONS = "$API_V1${Routes.RECONCILIATION_EXCEPTIONS}"

    /** Why something stays open when a business day ends. */
    const val DAY_END_CARRY_FORWARDS = "$API_V1${Routes.DAY_END_CARRY_FORWARDS}"

    /** What employers deduct from their staff (#575). */
    const val CHECKOFF_CYCLES = "$API_V1${Routes.CHECKOFF_CYCLES}"

    /** What employers say they deducted, as clients call it. */
    const val CHECKOFF_REMITTANCES = "$API_V1${Routes.CHECKOFF_REMITTANCES}"

    /** The payments for shares an officer records (#555). */
    const val SHARE_CONTRIBUTIONS = "$API_V1${Routes.SHARE_CONTRIBUTIONS}"

    /** Requests to reverse a share movement (#554, ADR 0064 S19). */
    const val SHARE_REVERSALS = "$API_V1${Routes.SHARE_REVERSALS}"

    /** Transfers of shares between members (#556, ADR 0064 S20). */
    const val SHARE_TRANSFERS = "$API_V1${Routes.SHARE_TRANSFERS}"

    /** What members' shares were when the society moved to Finaxis (#557, ADR 0064 S7). */
    const val SHARE_OPENINGS = "$API_V1${Routes.SHARE_OPENINGS}"

    /** Offsets of shares against a loan (#558, ADR 0064 S5). */
    const val SHARE_OFFSETS = "$API_V1${Routes.SHARE_OFFSETS}"

    /** Dividends declared out of a surplus appropriation (#559, ADR 0064 S6). */
    const val DIVIDEND_DECLARATIONS = "$API_V1${Routes.DIVIDEND_DECLARATIONS}"

    /** Members behind with their compulsory shares (#560, ADR 0064 S8). */
    const val SHARE_BUILDUP_ARREARS = "$API_V1${Routes.SHARE_BUILDUP_ARREARS}"

    /** SACCO member register endpoint namespace (ADR 0062). */
    const val MEMBERS = "$API_V1${Routes.MEMBERS}"
    const val MEMBER_CHANGES = "$API_V1${Routes.MEMBER_CHANGES}"
    const val KYC_REVIEWS = "$API_V1${Routes.KYC_REVIEWS}"
    const val MEMBER_STATUS_REQUESTS = "$API_V1${Routes.MEMBER_STATUS_REQUESTS}"
    const val MEMBER_EXITS = "$API_V1${Routes.MEMBER_EXITS}"
    const val MEMBER_ACKNOWLEDGEMENTS = "$API_V1${Routes.MEMBER_ACKNOWLEDGEMENTS}"
    const val MEMBER_IMPORTS = "$API_V1${Routes.MEMBER_IMPORTS}"

    /** Data-subject requests of the people whose data is held (#542). */
    const val DATA_SUBJECT_REQUESTS = "$API_V1${Routes.DATA_SUBJECT_REQUESTS}"

    /** Accounting endpoint namespace. */
    const val ACCOUNTING = "$API_V1${Routes.ACCOUNTING}"

    /** Chart-of-accounts (general-ledger account) endpoint namespace. */
    const val ACCOUNTING_GL_ACCOUNTS = "$API_V1${Routes.ACCOUNTING_GL_ACCOUNTS}"

    /** Fiscal-year (calendar) endpoint namespace. */
    const val ACCOUNTING_FISCAL_YEARS = "$API_V1${Routes.ACCOUNTING_FISCAL_YEARS}"

    /** Fiscal-period endpoint namespace. */
    const val ACCOUNTING_FISCAL_PERIODS = "$API_V1${Routes.ACCOUNTING_FISCAL_PERIODS}"

    /** Fiscal-period close-request decision endpoint namespace. */
    const val ACCOUNTING_FISCAL_PERIOD_CLOSE_REQUESTS =
        "$API_V1${Routes.ACCOUNTING_FISCAL_PERIOD_CLOSE_REQUESTS}"

    /** Posting-rule endpoint namespace. */
    const val ACCOUNTING_POSTING_RULES = "$API_V1${Routes.ACCOUNTING_POSTING_RULES}"

    /** Posting-rule version endpoint namespace. */
    const val ACCOUNTING_POSTING_RULE_VERSIONS = "$API_V1${Routes.ACCOUNTING_POSTING_RULE_VERSIONS}"

    /** Manual-journal endpoint namespace. */
    const val ACCOUNTING_MANUAL_JOURNALS = "$API_V1${Routes.ACCOUNTING_MANUAL_JOURNALS}"

    /** Posted-journal (search, detail, lineage and reversal) endpoint namespace. */
    const val ACCOUNTING_JOURNALS = "$API_V1${Routes.ACCOUNTING_JOURNALS}"

    /** Control-account endpoint namespace (reconciliation runs are a sub-resource of one). */
    const val ACCOUNTING_CONTROL_ACCOUNTS = "$API_V1${Routes.ACCOUNTING_CONTROL_ACCOUNTS}"

    /** Reconciliation-run endpoint namespace (a run's sign-off). */
    const val ACCOUNTING_RECONCILIATION_RUNS = "$API_V1${Routes.ACCOUNTING_RECONCILIATION_RUNS}"

    /** Daily-balance rebuild history endpoint namespace (read-only). */
    const val ACCOUNTING_DAILY_BALANCE_REBUILDS =
        "$API_V1${Routes.ACCOUNTING_DAILY_BALANCE_REBUILDS}"

    /** Accounting report (trial balance, ledger, roll-up and statements) endpoint namespace. */
    const val ACCOUNTING_REPORTS = "$API_V1${Routes.ACCOUNTING_REPORTS}"

    /** Reference exchange-rate (propose, decide, list and detail) endpoint namespace. */
    const val ACCOUNTING_EXCHANGE_RATES = "$API_V1${Routes.ACCOUNTING_EXCHANGE_RATES}"

    /** Exchange-rate tolerance (propose, decide, retire, list and detail) namespace. */
    const val ACCOUNTING_EXCHANGE_RATE_TOLERANCES =
        "$API_V1${Routes.ACCOUNTING_EXCHANGE_RATE_TOLERANCES}"

    /** Period-end foreign-currency revaluation (preview, run, list and detail) namespace. */
    const val ACCOUNTING_FX_REVALUATIONS = "$API_V1${Routes.ACCOUNTING_FX_REVALUATIONS}"

    /** Balance-watch threshold (propose, decide, list and detail) namespace. */
    const val ACCOUNTING_BALANCE_WATCH_THRESHOLDS =
        "$API_V1${Routes.ACCOUNTING_BALANCE_WATCH_THRESHOLDS}"

    /**
     * Opening-balance batches (#520): the absolute twin of
     * [Routes.ACCOUNTING_OPENING_BALANCES].
     */
    const val ACCOUNTING_OPENING_BALANCES = "$API_V1${Routes.ACCOUNTING_OPENING_BALANCES}"

    /**
     * Surplus appropriations (#524): the absolute twin of
     * [Routes.ACCOUNTING_SURPLUS_APPROPRIATIONS].
     */
    const val ACCOUNTING_SURPLUS_APPROPRIATIONS =
        "$API_V1${Routes.ACCOUNTING_SURPLUS_APPROPRIATIONS}"

    /** Account-role mapping set (propose, approve, list and detail) namespace (#518). */
    const val ACCOUNTING_ACCOUNT_MAPPING_SETS = "$API_V1${Routes.ACCOUNTING_ACCOUNT_MAPPING_SETS}"

    /** What awaits an accounting approval by the caller: list and counts (ADR 0038). */
    const val ACCOUNTING_APPROVALS = "$API_V1${Routes.ACCOUNTING_APPROVALS}"

    /** Classification reads: reporting lines, requirements and unclassified accounts (#521). */
    const val ACCOUNTING_CLASSIFICATIONS = "$API_V1${Routes.ACCOUNTING_CLASSIFICATIONS}"

    /** Chart templates of the tenant's pack (#523). */
    const val ACCOUNTING_CHART_TEMPLATES = "$API_V1${Routes.ACCOUNTING_CHART_TEMPLATES}"

    /** Chart-template adoptions (#523). */
    const val ACCOUNTING_CHART_TEMPLATE_ADOPTIONS =
        "$API_V1${Routes.ACCOUNTING_CHART_TEMPLATE_ADOPTIONS}"

    /** Platform reads of chart templates (#523). */
    const val PLATFORM_CHART_TEMPLATES = "$API_V1${Routes.PLATFORM_CHART_TEMPLATES}"

    /** Platform reads of reporting lines (#523). */
    const val PLATFORM_REPORTING_LINES = "$API_V1${Routes.PLATFORM_REPORTING_LINES}"
}
