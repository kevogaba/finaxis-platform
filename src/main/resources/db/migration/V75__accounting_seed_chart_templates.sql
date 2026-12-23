-- V75: the starting chart and the reporting lines of the four packs (#525, ADR 0061 D7 and D8;
-- docs/database/accounting-erd.md, "As built (#525)"). DATA ONLY: no table, grant, permission or
-- trigger. It writes 20 reporting lines and one chart template, SACCO-GENERIC version 1, per
-- pack: 190 accounts for each Tanzanian pack and 154 for each Kenyan one.
--
-- PROVENANCE. The six-digit TCDC codes come from an UNOFFICIAL reference copy of Appendix 6 of
-- "A Risk Based Supervision Manual for SACCOS" (April 2022), with paraphrased labels. It is a list
-- of codes and is not a hierarchy. The hierarchy, the header codes, the classes and flags, and
-- every code marked "inferred" are ours. No official TCDC default chart was available. The Kenyan
-- codes are placeholders, not SASRA codes. All of it is provisional and will be corrected when
-- official documents arrive.
--
-- The five-level minimum and the default chart come from TCDC, "Guidelines on Acquisition or
-- Developing a Core SACCOS System in Tanzania" (31 October 2024), section 4(i).
--
-- INFERRED POSTING ACCOUNTS. Tanzania (101009 carries a listed label):
--   100901, 100902, 100903, 101009, 100904, 200901, 300901, 300902, 400901, 400902, 400903,
--   400904, 500901
-- Kenya, where every code is a placeholder, these captions are ours too:
--   1.1.2.1.02, 1.3.3.1.01, 1.4.3.1.01, 1.5.1.1.03, 1.5.1.1.04, 1.5.2.1.01, 1.5.2.1.02,
--   1.5.2.1.03, 2.1.1.2.01, 2.2.1.1.02, 2.3.2.1.03, 4.1.1.1.03, 4.2.2.1.01, 4.2.2.1.02,
--   4.2.2.1.03, 5.3.1.1.02
-- Every header account, in both charts, is inferred.
--
-- CITATIONS OF THE REPORTING LINES (reporting_line has no citation column). "(caption)" means the
-- caption is taken from that item, and the cash-flow line and its section are inferred: none of
-- the instruments read prescribes cash-flow lines. A cell with no "(caption)" and no "inferred" is
-- a component the instrument names. GN 675 is of 2019; LN 82 is of 2020; LN 95 is of 2010 as made
-- (its 2022 revision was not checked). The duty to produce the statements is in GN 675
-- reg 5(3)(b)(vi) (projections, category B licence applications only), LN 82 reg 56(2)(e) and (f),
-- LN 95 reg 55(2)(e) and (f) and section B of the TCDC core-system guidelines above. The
-- operating, investing and financing sections follow IAS 7 from general knowledge: IAS 7 and
-- IAS 1 were not read (UNVERIFIED).
--   CASH_FLOW CASH_EQUIVALENTS: TZ inferred;
--     NWDT LN 82 Form 2G item 1 (caption);
--     DT LN 95 Form 6 item 1 (caption).
--   CASH_FLOW DEPRECIATION: TZ inferred;
--     NWDT LN 82 Form 2F item 7.4 (caption);
--     DT LN 95 Form 7 item 7.4 (caption).
--   CASH_FLOW IMPAIRMENT: TZ inferred;
--     NWDT LN 82 Form 2G item 4.2; reg 40(7) (caption);
--     DT LN 95 Form 6 item 4.2; reg 42(1) (caption).
--   CASH_FLOW LOANS_TO_MEMBERS: TZ inferred;
--     NWDT LN 82 Form 2G item 4.1 (caption);
--     DT LN 95 Form 6 item 4.1 (caption).
--   CASH_FLOW MEMBER_DEPOSITS: TZ inferred;
--     NWDT LN 82 Form 2G item 7 (caption);
--     DT LN 95 Form 6 items 7-9 (caption).
--   CASH_FLOW OTHER_ASSETS: TZ inferred;
--     NWDT LN 82 Form 2G items 2, 5, 6.5 (caption);
--     DT LN 95 Form 6 items 2, 5, 6.5 (caption).
--   CASH_FLOW OTHER_LIABILITIES: TZ inferred;
--     NWDT LN 82 Form 2G item 8 (caption);
--     DT LN 95 Form 6 item 10 (caption).
--   CASH_FLOW INTER_BRANCH: TZ inferred (engine need);
--     NWDT inferred (engine need);
--     DT inferred (engine need).
--   CASH_FLOW INVESTMENTS: TZ inferred;
--     NWDT LN 82 Form 2G item 3 (caption);
--     DT LN 95 Form 6 item 3 (caption).
--   CASH_FLOW PROPERTY_EQUIPMENT: TZ inferred;
--     NWDT LN 82 Form 2G item 6 (caption);
--     DT LN 95 Form 6 item 6 (caption).
--   CASH_FLOW BORROWINGS: TZ inferred;
--     NWDT LN 82 Form 2G item 8.6 (caption);
--     DT LN 95 Form 6 item 10.6 (caption).
--   CASH_FLOW SHARE_CAPITAL: TZ GN 675 reg 3 "core capital" (fully paid up membership
--     shares) (caption);
--     NWDT LN 82 Form 2G item 9 (caption);
--     DT LN 95 Form 6 item 11 (caption).
--   CASH_FLOW GRANTS_OTHER_CAPITAL: TZ GN 675 reg 3 (capital grants and donations)
--     (caption);
--     NWDT LN 82 Form 2G item 10 (caption);
--     DT LN 95 Form 6 item 12 (caption).
--   CASH_FLOW RESERVES_RETAINED: TZ GN 675 reg 3 (statutory reserve fund, retained
--     earnings) (caption);
--     NWDT LN 82 Form 2G items 11, 12 (caption);
--     DT LN 95 Form 6 items 13, 14 (caption).
--   EQUITY_COMPONENT SHARE_CAPITAL: TZ GN 675 reg 3 "core capital" (fully paid up
--     membership shares);
--     NWDT LN 82 Form 2G item 9;
--     DT LN 95 Form 6 item 11.
--   EQUITY_COMPONENT GRANTS_DONATIONS: TZ GN 675 reg 3 (capital grants and donations);
--     NWDT LN 82 Form 2G item 10;
--     DT LN 95 Form 6 item 12.
--   EQUITY_COMPONENT STATUTORY_RESERVE: TZ GN 675 reg 3 and reg 22(2)(b) (statutory
--     reserve fund);
--     NWDT LN 82 Form 2G item 12.1;
--     DT LN 95 Form 6 item 14.1.
--   EQUITY_COMPONENT REVALUATION_RESERVE: TZ inferred; label from unofficial list, code
--     300008;
--     NWDT LN 82 Form 2G item 12.3;
--     DT LN 95 Form 6 item 14.3.
--   EQUITY_COMPONENT OTHER_RESERVES: TZ inferred; code 300009 of the unofficial list;
--     NWDT LN 82 Form 2G item 12.2;
--     DT LN 95 Form 6 item 14.2.
--   EQUITY_COMPONENT RETAINED_EARNINGS: TZ GN 675 reg 3 (retained earnings);
--     NWDT LN 82 Form 2G item 11;
--     DT LN 95 Form 6 item 13.
--
-- The captions of the Kenyan accounts come from Forms 2F, 2G and 2H of LN 82 and Forms 6, 7 and 8
-- of LN 95; the ERD names the item beside each account.
--
-- The Kiswahili names and labels are UNREVIEWED DRAFTS, to be corrected later.
--
-- RETAINED EARNINGS is not open to manual journals (#524, ADR 0061 A7).
--
-- NOT PUBLISHED HERE: required_classification_schemes. The runbook
-- docs/operations/publish-classification-schemes.md publishes it, after these lines exist.
--
-- RULE. A migration that adds a pack seeds its lines, and one that ends a line leaves a
-- replacement of the same code. One that changes or merges line codes also repoints the tenants'
-- classifications AND rewrites chart_template_account.classifications of the pack's templates,
-- which only a migration can do (the runbook holds the recipe).
--
-- One transaction, lock_timeout 5 s. Pre- and post-conditions are asserted in-file. Not
-- re-runnable: a second run is refused by the pre-conditions. A test never changes a seeded row.

SET LOCAL lock_timeout = '5s';

-- ---------------------------------------------------------------------------------------------
-- 1. Pre-conditions.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    expected RECORD;
    pack RECORD;
    languages JSONB;
BEGIN
    IF pg_catalog.to_regclass('public.reporting_line') IS NULL
        OR pg_catalog.to_regclass('public.chart_template') IS NULL
        OR pg_catalog.to_regclass('public.chart_template_account') IS NULL
    THEN
        RAISE EXCEPTION 'V75: the tables of V72 and V73 are missing';
    END IF;
    FOR expected IN
        SELECT * FROM (VALUES
            ('TZ-TCDC-TIER3A', '["en", "sw"]'::JSONB), ('TZ-TCDC-TIER3B', '["en", "sw"]'::JSONB),
            ('KE-SASRA-DT', '["en"]'::JSONB), ('KE-SASRA-NWDT', '["en"]'::JSONB)
        ) AS e (pack_code, languages)
    LOOP
        SELECT p.id, p.status INTO pack
        FROM public.regulatory_pack p
        WHERE p.pack_code = expected.pack_code;
        IF NOT FOUND OR pack.status <> 'ACTIVE' THEN
            RAISE EXCEPTION 'V75: pack % is missing or not ACTIVE', expected.pack_code;
        END IF;
        SELECT r.value INTO languages
        FROM public.regulatory_pack_version v
        JOIN public.regulatory_parameter r
          ON r.pack_version_id = v.id AND r.parameter_revision = v.parameter_revision
        WHERE v.pack_id = pack.id AND v.version_number = 1
          AND r.parameter_key = 'supported_languages';
        IF languages IS NULL OR NOT (languages @> expected.languages
                AND languages <@ expected.languages) THEN
            RAISE EXCEPTION 'V75: pack % does not list the languages %',
                expected.pack_code, expected.languages;
        END IF;
        IF EXISTS (SELECT 1 FROM public.reporting_line l WHERE l.pack_id = pack.id) THEN
            RAISE EXCEPTION 'V75: pack % already has a reporting line', expected.pack_code;
        END IF;
        IF EXISTS (SELECT 1 FROM public.chart_template t WHERE t.pack_id = pack.id) THEN
            RAISE EXCEPTION 'V75: pack % already has a chart template', expected.pack_code;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 2. The data. Each statement inserts one market's rows into both of its packs; the parent key
--    of chart_template_account is checked at the end of the statement.
-- ---------------------------------------------------------------------------------------------

INSERT INTO public.reporting_line (
    pack_id, scheme, statement_code, section, line_code, sign, sort_order, labels,
    effective_from, created_at, updated_at
)
SELECT p.id, v.scheme, v.scheme, v.section, v.line_code, 1, v.sort_order,
    pg_catalog.jsonb_build_object('en', v.label_en, 'sw', v.label_sw),
    DATE '2026-01-01', pg_catalog.now(), pg_catalog.now()
FROM (VALUES
    (10, 'CASH_FLOW', 'CASH', 'CASH_EQUIVALENTS',
     'Cash and cash equivalents',
     'Fedha taslimu na mali zinazolingana nazo'),
    (20, 'CASH_FLOW', 'OPERATING', 'DEPRECIATION',
     'Depreciation and amortisation',
     'Uchakavu na upunguzaji wa thamani'),
    (30, 'CASH_FLOW', 'OPERATING', 'IMPAIRMENT',
     'Impairment allowances and suspended interest',
     'Matengo ya upungufu wa thamani na riba iliyositishwa'),
    (40, 'CASH_FLOW', 'OPERATING', 'LOANS_TO_MEMBERS',
     'Change in loans to members',
     'Mabadiliko ya mikopo kwa wanachama'),
    (50, 'CASH_FLOW', 'OPERATING', 'MEMBER_DEPOSITS',
     'Change in members'' savings and deposits',
     'Mabadiliko ya akiba na amana za wanachama'),
    (60, 'CASH_FLOW', 'OPERATING', 'OTHER_ASSETS',
     'Change in receivables and other assets',
     'Mabadiliko ya wadaiwa na mali nyingine'),
    (70, 'CASH_FLOW', 'OPERATING', 'OTHER_LIABILITIES',
     'Change in payables and other liabilities',
     'Mabadiliko ya wadai na dhima nyingine'),
    (80, 'CASH_FLOW', 'OPERATING', 'INTER_BRANCH',
     'Inter-branch balances',
     'Salio baina ya matawi'),
    (90, 'CASH_FLOW', 'INVESTING', 'INVESTMENTS',
     'Investments',
     'Uwekezaji'),
    (100, 'CASH_FLOW', 'INVESTING', 'PROPERTY_EQUIPMENT',
     'Property and equipment',
     'Mali za kudumu'),
    (110, 'CASH_FLOW', 'FINANCING', 'BORROWINGS',
     'External borrowing',
     'Mikopo kutoka nje'),
    (120, 'CASH_FLOW', 'FINANCING', 'SHARE_CAPITAL',
     'Share capital',
     'Mtaji wa hisa'),
    (130, 'CASH_FLOW', 'FINANCING', 'GRANTS_OTHER_CAPITAL',
     'Grants and other capital',
     'Ruzuku na mtaji mwingine'),
    (140, 'CASH_FLOW', 'FINANCING', 'RESERVES_RETAINED',
     'Distributions and reserve movements',
     'Mgawanyo wa ziada na mabadiliko ya matengo'),
    (150, 'EQUITY_COMPONENT', NULL, 'SHARE_CAPITAL',
     'Share capital',
     'Mtaji wa hisa'),
    (160, 'EQUITY_COMPONENT', NULL, 'GRANTS_DONATIONS',
     'Grants and donations',
     'Ruzuku na misaada'),
    (170, 'EQUITY_COMPONENT', NULL, 'STATUTORY_RESERVE',
     'Statutory reserve',
     'Tengo la kisheria'),
    (180, 'EQUITY_COMPONENT', NULL, 'REVALUATION_RESERVE',
     'Revaluation reserve',
     'Tengo la uthamini upya'),
    (190, 'EQUITY_COMPONENT', NULL, 'OTHER_RESERVES',
     'Other capital and reserves',
     'Mtaji na matengo mengine'),
    (200, 'EQUITY_COMPONENT', NULL, 'RETAINED_EARNINGS',
     'Retained earnings',
     'Malimbikizo ya faida')
) AS v (sort_order, scheme, section, line_code, label_en, label_sw)
CROSS JOIN public.regulatory_pack p
WHERE p.pack_code IN ('TZ-TCDC-TIER3A', 'TZ-TCDC-TIER3B');

INSERT INTO public.reporting_line (
    pack_id, scheme, statement_code, section, line_code, sign, sort_order, labels,
    effective_from, created_at, updated_at
)
SELECT p.id, v.scheme, v.scheme, v.section, v.line_code, 1, v.sort_order,
    pg_catalog.jsonb_build_object('en', v.label_en),
    DATE '2026-01-01', pg_catalog.now(), pg_catalog.now()
FROM (VALUES
    (10, 'CASH_FLOW', 'CASH', 'CASH_EQUIVALENTS',
     'Cash and cash equivalents'),
    (20, 'CASH_FLOW', 'OPERATING', 'DEPRECIATION',
     'Depreciation and amortisation'),
    (30, 'CASH_FLOW', 'OPERATING', 'IMPAIRMENT',
     'Impairment allowances and suspended interest'),
    (40, 'CASH_FLOW', 'OPERATING', 'LOANS_TO_MEMBERS',
     'Change in loans to members'),
    (50, 'CASH_FLOW', 'OPERATING', 'MEMBER_DEPOSITS',
     'Change in members'' savings and deposits'),
    (60, 'CASH_FLOW', 'OPERATING', 'OTHER_ASSETS',
     'Change in receivables and other assets'),
    (70, 'CASH_FLOW', 'OPERATING', 'OTHER_LIABILITIES',
     'Change in payables and other liabilities'),
    (80, 'CASH_FLOW', 'OPERATING', 'INTER_BRANCH',
     'Inter-branch balances'),
    (90, 'CASH_FLOW', 'INVESTING', 'INVESTMENTS',
     'Investments'),
    (100, 'CASH_FLOW', 'INVESTING', 'PROPERTY_EQUIPMENT',
     'Property and equipment'),
    (110, 'CASH_FLOW', 'FINANCING', 'BORROWINGS',
     'External borrowing'),
    (120, 'CASH_FLOW', 'FINANCING', 'SHARE_CAPITAL',
     'Share capital'),
    (130, 'CASH_FLOW', 'FINANCING', 'GRANTS_OTHER_CAPITAL',
     'Grants and other capital'),
    (140, 'CASH_FLOW', 'FINANCING', 'RESERVES_RETAINED',
     'Distributions and reserve movements'),
    (150, 'EQUITY_COMPONENT', NULL, 'SHARE_CAPITAL',
     'Share capital'),
    (160, 'EQUITY_COMPONENT', NULL, 'GRANTS_DONATIONS',
     'Grants and donations'),
    (170, 'EQUITY_COMPONENT', NULL, 'STATUTORY_RESERVE',
     'Statutory reserve'),
    (180, 'EQUITY_COMPONENT', NULL, 'REVALUATION_RESERVE',
     'Revaluation reserve'),
    (190, 'EQUITY_COMPONENT', NULL, 'OTHER_RESERVES',
     'Other capital and reserves'),
    (200, 'EQUITY_COMPONENT', NULL, 'RETAINED_EARNINGS',
     'Retained earnings')
) AS v (sort_order, scheme, section, line_code, label_en)
CROSS JOIN public.regulatory_pack p
WHERE p.pack_code IN ('KE-SASRA-DT', 'KE-SASRA-NWDT');

INSERT INTO public.chart_template (
    pack_id, code, version_number, name, status, effective_from, created_at, updated_at
)
SELECT p.id, 'SACCO-GENERIC', 1, 'Generic SACCO chart (provisional)', 'ACTIVE',
    DATE '2026-01-01', pg_catalog.now(), pg_catalog.now()
FROM public.regulatory_pack p
WHERE p.pack_code IN ('TZ-TCDC-TIER3A', 'TZ-TCDC-TIER3B', 'KE-SASRA-DT', 'KE-SASRA-NWDT');

INSERT INTO public.chart_template_account (
    chart_template_id, account_code, parent_code, account_class, account_usage,
    is_contra_account, manual_posting_allowed, is_monetary, control_subledger_kind, designation,
    balance_watch, names, classifications, sort_order, created_at, updated_at
)
SELECT t.id, v.account_code, v.parent_code, v.account_class, v.account_usage,
    v.contra, v.manual, v.monetary, v.control_kind, v.designation, v.watch,
    pg_catalog.jsonb_build_object('en', v.name_en, 'sw', v.name_sw),
    CASE WHEN v.cash_flow IS NULL THEN '{}'::JSONB
         ELSE pg_catalog.jsonb_build_object(
             'CASH_FLOW', pg_catalog.jsonb_build_object('CASH_FLOW', v.cash_flow)) END
    || CASE WHEN v.equity IS NULL THEN '{}'::JSONB
         ELSE pg_catalog.jsonb_build_object('EQUITY_COMPONENT',
             pg_catalog.jsonb_build_object('EQUITY_COMPONENT', v.equity)) END,
    v.sort_order, pg_catalog.now(), pg_catalog.now()
FROM (VALUES
    (10, '1', NULL, 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Assets',
     'Mali'),
    (20, '1.1', '1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Cash and balances',
     'Fedha taslimu na salio'),
    (30, '1.1.1', '1.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Cash',
     'Fedha taslimu'),
    (40, '1.1.1.1', '1.1.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Cash on hand',
     'Fedha taslimu mkononi'),
    (50, '100000', '1.1.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'CASH_EQUIVALENTS', NULL,
     'Physical cash (vault)',
     'Fedha taslimu kasikini'),
    (60, '100901', '1.1.1.1', 'ASSET', 'POSTABLE', FALSE, FALSE, TRUE,
     'TELLER_CASH', NULL, NULL, 'CASH_EQUIVALENTS', NULL,
     'Cash held by tellers',
     'Fedha taslimu kwa watunza fedha'),
    (70, '1.1.2', '1.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Balances held outside the society',
     'Salio lililo nje ya chama'),
    (80, '1.1.2.1', '1.1.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Bank balances',
     'Salio benki'),
    (90, '100007', '1.1.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'CASH_EQUIVALENTS', NULL,
     'Current bank balances',
     'Salio la akaunti za hundi benki'),
    (100, '100014', '1.1.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'CASH_EQUIVALENTS', NULL,
     'Non-interest-earning institutional deposits',
     'Amana zisizo na riba katika taasisi'),
    (110, '1.1.2.2', '1.1.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Mobile and agent balances',
     'Salio la simu na mawakala'),
    (120, '100008', '1.1.2.2', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'CASH_EQUIVALENTS', NULL,
     'Mobile wallet balances',
     'Salio la pochi za simu'),
    (130, '100015', '1.1.2.2', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'CASH_EQUIVALENTS', NULL,
     'Agent banking balances',
     'Salio la uwakala wa benki'),
    (140, '1.2', '1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Loans to members',
     'Mikopo kwa wanachama'),
    (150, '1.2.1', '1.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Loan portfolio',
     'Jalada la mikopo'),
    (160, '1.2.1.1', '1.2.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Loan principal',
     'Mtaji wa mikopo'),
    (170, '100902', '1.2.1.1', 'ASSET', 'POSTABLE', FALSE, FALSE, TRUE,
     'LOAN_PRINCIPAL', NULL, NULL, 'LOANS_TO_MEMBERS', NULL,
     'Member loan principal (control)',
     'Mtaji wa mikopo ya wanachama (udhibiti)'),
    (180, '100010', '1.2.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'LOANS_TO_MEMBERS', NULL,
     'Short-term lending (up to one year)',
     'Mikopo ya muda mfupi (hadi mwaka mmoja)'),
    (190, '100011', '1.2.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'LOANS_TO_MEMBERS', NULL,
     'Medium-term lending (between one and three years)',
     'Mikopo ya muda wa kati (kati ya mwaka mmoja na mitatu)'),
    (200, '100012', '1.2.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'LOANS_TO_MEMBERS', NULL,
     'Long-term lending (over three years)',
     'Mikopo ya muda mrefu (zaidi ya miaka mitatu)'),
    (210, '100013', '1.2.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'LOANS_TO_MEMBERS', NULL,
     'Loan participation exposures',
     'Ushiriki katika mikopo ya pamoja'),
    (220, '1.2.1.2', '1.2.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Loan allowances and suspended interest',
     'Tengo la mikopo na riba iliyositishwa'),
    (230, '100003', '1.2.1.2', 'ASSET', 'POSTABLE', TRUE, TRUE, TRUE,
     NULL, NULL, NULL, 'IMPAIRMENT', NULL,
     'Allowance for impaired loans',
     'Tengo la mikopo chechefu'),
    (240, '100903', '1.2.1.2', 'ASSET', 'POSTABLE', TRUE, TRUE, TRUE,
     NULL, NULL, NULL, 'IMPAIRMENT', NULL,
     'Loan interest in suspense',
     'Riba ya mikopo iliyositishwa'),
    (250, '1.3', '1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Investments',
     'Uwekezaji'),
    (260, '1.3.1', '1.3', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Financial investments',
     'Uwekezaji wa kifedha'),
    (270, '1.3.1.1', '1.3.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Government securities',
     'Dhamana za Serikali'),
    (280, '102003', '1.3.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Government securities maturing within 30 days',
     'Dhamana za Serikali zinazoiva ndani ya siku 30'),
    (290, '102004', '1.3.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Government securities maturing after 30 days',
     'Dhamana za Serikali zinazoiva baada ya siku 30'),
    (300, '1.3.1.2', '1.3.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Placements with financial institutions',
     'Uwekezaji katika taasisi za fedha'),
    (310, '102005', '1.3.1.2', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Financial institution investments maturing within 30 days',
     'Uwekezaji katika taasisi za fedha unaoiva ndani ya siku 30'),
    (320, '102006', '1.3.1.2', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Financial institution investments maturing after 30 days',
     'Uwekezaji katika taasisi za fedha unaoiva baada ya siku 30'),
    (330, '1.3.1.3', '1.3.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Cooperative and other investments',
     'Uwekezaji katika ushirika na mwingine'),
    (340, '102007', '1.3.1.3', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Investments in other cooperatives / second-tier institutions',
     'Uwekezaji katika vyama vingine vya ushirika / taasisi za ngazi ya pili'),
    (350, '102002', '1.3.1.3', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Miscellaneous investments',
     'Uwekezaji mwinginewo'),
    (360, '1.3.1.4', '1.3.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Investment allowances',
     'Tengo la uwekezaji'),
    (370, '102008', '1.3.1.4', 'ASSET', 'POSTABLE', TRUE, TRUE, TRUE,
     NULL, NULL, NULL, 'IMPAIRMENT', NULL,
     'Allowance for investment impairment',
     'Tengo la upungufu wa thamani ya uwekezaji'),
    (380, '1.3.2', '1.3', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Non-financial investments',
     'Uwekezaji usio wa kifedha'),
    (390, '1.3.2.1', '1.3.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Non-financial investment assets',
     'Mali za uwekezaji usio wa kifedha'),
    (400, '102009', '1.3.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Non-financial investments',
     'Uwekezaji usio wa kifedha'),
    (410, '1.4', '1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Property and equipment',
     'Mali za kudumu'),
    (420, '1.4.1', '1.4', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Property and equipment at cost',
     'Mali za kudumu kwa gharama'),
    (430, '1.4.1.1', '1.4.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Land and buildings',
     'Ardhi na majengo'),
    (440, '101001', '1.4.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Land at cost',
     'Ardhi kwa gharama'),
    (450, '101002', '1.4.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Buildings at cost',
     'Majengo kwa gharama'),
    (460, '101008', '1.4.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Leasehold improvements at cost',
     'Maboresho ya majengo ya kupanga kwa gharama'),
    (470, '1.4.1.2', '1.4.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Equipment and furniture',
     'Vifaa na samani'),
    (480, '101003', '1.4.1.2', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Equipment',
     'Vifaa'),
    (490, '101005', '1.4.1.2', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Furniture and fittings',
     'Samani na viambatisho'),
    (500, '101007', '1.4.1.2', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Other tangible fixed assets',
     'Mali nyingine za kudumu zinazoshikika'),
    (510, '1.4.2', '1.4', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Revaluation and depreciation',
     'Uthamini upya na uchakavu'),
    (520, '1.4.2.1', '1.4.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Revaluation of property',
     'Uthamini upya wa mali'),
    (530, '101009', '1.4.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Fixed asset revaluation',
     'Uthamini upya wa mali za kudumu'),
    (540, '1.4.2.2', '1.4.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Accumulated depreciation',
     'Malimbikizo ya uchakavu'),
    (550, '101006', '1.4.2.2', 'ASSET', 'POSTABLE', TRUE, TRUE, FALSE,
     NULL, NULL, NULL, 'DEPRECIATION', NULL,
     'Accumulated depreciation',
     'Malimbikizo ya uchakavu'),
    (560, '1.5', '1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Receivables and other assets',
     'Wadaiwa na mali nyingine'),
    (570, '1.5.1', '1.5', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Receivables',
     'Wadaiwa'),
    (580, '1.5.1.1', '1.5.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'General receivables',
     'Wadaiwa wa jumla'),
    (590, '100016', '1.5.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Receivables due within 30 days',
     'Madai yanayolipwa ndani ya siku 30'),
    (600, '100017', '1.5.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Receivables due after 30 days',
     'Madai yanayolipwa baada ya siku 30'),
    (610, '1.5.1.2', '1.5.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Accrued income',
     'Mapato yaliyolimbikizwa'),
    (620, '100018', '1.5.1.2', 'ASSET', 'POSTABLE', FALSE, FALSE, TRUE,
     'ACCRUED_INTEREST_RECEIVABLE', NULL, NULL, 'OTHER_ASSETS', NULL,
     'Accrued lending revenue',
     'Riba ya mikopo iliyolimbikizwa'),
    (630, '100019', '1.5.1.2', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Accrued investment revenue',
     'Mapato ya uwekezaji yaliyolimbikizwa'),
    (640, '100004', '1.5.1.2', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Other income accrued',
     'Mapato mengine yaliyolimbikizwa'),
    (650, '1.5.1.3', '1.5.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Internal receivables',
     'Madai ya ndani'),
    (660, '100001', '1.5.1.3', 'ASSET', 'POSTABLE', FALSE, FALSE, FALSE,
     NULL, 'INTER_BRANCH', NULL, 'INTER_BRANCH', NULL,
     'Receivables within the institution',
     'Madai ya ndani ya chama'),
    (670, '1.5.2', '1.5', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other assets',
     'Mali nyingine'),
    (680, '1.5.2.1', '1.5.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Prepayments and miscellaneous assets',
     'Malipo ya awali na mali nyinginezo'),
    (690, '100005', '1.5.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Prepayments',
     'Malipo ya awali'),
    (700, '100020', '1.5.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Assets under liquidation',
     'Mali zinazofilisiwa'),
    (710, '100021', '1.5.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Miscellaneous assets',
     'Mali nyinginezo'),
    (720, '1.5.2.2', '1.5.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Suspense and clearing',
     'Akaunti za muda na za upatanisho'),
    (730, '100022', '1.5.2.2', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, 'SUSPENSE', 'OTHER_ASSETS', NULL,
     'Asset suspense',
     'Akaunti ya muda ya mali'),
    (740, '100904', '1.5.2.2', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, 'CLEARING', 'OTHER_ASSETS', NULL,
     'Payments clearing',
     'Upatanisho wa malipo'),
    (750, '1.5.2.3', '1.5.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other asset allowances',
     'Tengo la mali nyingine'),
    (760, '100023', '1.5.2.3', 'ASSET', 'POSTABLE', TRUE, TRUE, TRUE,
     NULL, NULL, NULL, 'IMPAIRMENT', NULL,
     'Allowance for other asset impairment',
     'Tengo la upungufu wa thamani ya mali nyingine'),
    (770, '2', NULL, 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Liabilities',
     'Dhima'),
    (780, '2.1', '2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Members'' savings and deposits',
     'Akiba na amana za wanachama'),
    (790, '2.1.1', '2.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Savings and deposits',
     'Akiba na amana'),
    (800, '2.1.1.1', '2.1.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Savings and deposit balances',
     'Salio la akiba na amana'),
    (810, '200901', '2.1.1.1', 'LIABILITY', 'POSTABLE', FALSE, FALSE, TRUE,
     'SAVINGS_DEPOSITS', NULL, NULL, 'MEMBER_DEPOSITS', NULL,
     'Member savings and deposits (control)',
     'Akiba na amana za wanachama (udhibiti)'),
    (820, '200016', '2.1.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'MEMBER_DEPOSITS', NULL,
     'Savings balances',
     'Akiba'),
    (830, '200017', '2.1.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'MEMBER_DEPOSITS', NULL,
     'Time deposits',
     'Amana za muda maalum'),
    (840, '200018', '2.1.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'MEMBER_DEPOSITS', NULL,
     'Special-purpose savings',
     'Akiba za malengo maalum'),
    (850, '200019', '2.1.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'MEMBER_DEPOSITS', NULL,
     'Miscellaneous savings',
     'Akiba nyinginezo'),
    (860, '2.1.1.2', '2.1.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest due to members',
     'Riba inayodaiwa na wanachama'),
    (870, '200021', '2.1.1.2', 'LIABILITY', 'POSTABLE', FALSE, FALSE, TRUE,
     'ACCRUED_INTEREST_PAYABLE', NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Interest payable on savings',
     'Riba ya akiba inayopaswa kulipwa'),
    (880, '2.2', '2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'External borrowing',
     'Mikopo kutoka nje'),
    (890, '2.2.1', '2.2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Near-term borrowing',
     'Mikopo ya muda wa karibu'),
    (900, '2.2.1.1', '2.2.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Near-term lenders',
     'Wakopeshaji wa muda wa karibu'),
    (910, '200014', '2.2.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'BORROWINGS', NULL,
     'Near-term borrowing from cooperatives / second-tier institutions',
     'Mikopo ya muda wa karibu kutoka vyama vya ushirika / taasisi za ngazi ya pili'),
    (920, '200015', '2.2.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'BORROWINGS', NULL,
     'Near-term borrowing from banks and financial institutions',
     'Mikopo ya muda wa karibu kutoka benki na taasisi za fedha'),
    (930, '2.2.2', '2.2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Longer-term borrowing',
     'Mikopo ya muda mrefu zaidi'),
    (940, '2.2.2.1', '2.2.2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Longer-term lenders',
     'Wakopeshaji wa muda mrefu zaidi'),
    (950, '201012', '2.2.2.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'BORROWINGS', NULL,
     'Longer-term borrowing from cooperatives / second-tier institutions',
     'Mikopo ya muda mrefu zaidi kutoka vyama vya ushirika / taasisi za ngazi ya pili'),
    (960, '201013', '2.2.2.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'BORROWINGS', NULL,
     'Longer-term borrowing from banks and financial institutions',
     'Mikopo ya muda mrefu zaidi kutoka benki na taasisi za fedha'),
    (970, '2.2.3', '2.2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest on borrowing',
     'Riba ya mikopo kutoka nje'),
    (980, '2.2.3.1', '2.2.3', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest due to lenders',
     'Riba inayodaiwa na wakopeshaji'),
    (990, '200022', '2.2.3.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Interest payable on external debt',
     'Riba ya mikopo kutoka nje inayopaswa kulipwa'),
    (1000, '2.3', '2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Payables and other liabilities',
     'Wadai na dhima nyingine'),
    (1010, '2.3.1', '2.3', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Payables',
     'Wadai'),
    (1020, '2.3.1.1', '2.3.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Trade and other payables',
     'Wadai wa biashara na wengine'),
    (1030, '200020', '2.3.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Trade and other payables due within 30 days',
     'Wadai wa biashara na wengine wa ndani ya siku 30'),
    (1040, '200000', '2.3.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Miscellaneous payables',
     'Wadai wengineo'),
    (1050, '2.3.1.2', '2.3.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Taxes',
     'Kodi'),
    (1060, '200006', '2.3.1.2', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Outstanding tax liabilities',
     'Kodi inayodaiwa'),
    (1070, '2.3.2', '2.3', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Internal and other liabilities',
     'Dhima za ndani na nyingine'),
    (1080, '2.3.2.1', '2.3.2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Internal payables',
     'Madeni ya ndani'),
    (1090, '200023', '2.3.2.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Internal payables',
     'Madeni ya ndani ya chama'),
    (1100, '2.3.2.2', '2.3.2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Suspense and other liabilities',
     'Dhima za muda na nyinginezo'),
    (1110, '200024', '2.3.2.2', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, 'SUSPENSE', 'OTHER_LIABILITIES', NULL,
     'Liability suspense',
     'Akaunti ya muda ya dhima'),
    (1120, '200025', '2.3.2.2', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Miscellaneous liabilities',
     'Dhima nyinginezo'),
    (1130, '3', NULL, 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Equity',
     'Mtaji'),
    (1140, '3.1', '3', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Capital',
     'Mtaji uliochangwa'),
    (1150, '3.1.1', '3.1', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Share capital',
     'Mtaji wa hisa'),
    (1160, '3.1.1.1', '3.1.1', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Shares',
     'Hisa'),
    (1170, '300005', '3.1.1.1', 'EQUITY', 'POSTABLE', FALSE, FALSE, FALSE,
     'SHARE_CAPITAL', NULL, NULL, 'SHARE_CAPITAL', 'SHARE_CAPITAL',
     'Members'' share capital',
     'Mtaji wa hisa za wanachama'),
    (1180, '300006', '3.1.1.1', 'EQUITY', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'SHARE_CAPITAL', 'SHARE_CAPITAL',
     'Voluntary share capital',
     'Mtaji wa hisa za hiari'),
    (1190, '300007', '3.1.1.1', 'EQUITY', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'SHARE_CAPITAL', 'SHARE_CAPITAL',
     'Other share capital',
     'Mtaji mwingine wa hisa'),
    (1200, '3.1.2', '3.1', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other capital',
     'Mtaji mwingine'),
    (1210, '3.1.2.1', '3.1.2', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Temporary capital and grants',
     'Mtaji wa muda na ruzuku'),
    (1220, '300009', '3.1.2.1', 'EQUITY', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'GRANTS_OTHER_CAPITAL', 'OTHER_RESERVES',
     'Temporary capital',
     'Mtaji wa muda'),
    (1230, '300010', '3.1.2.1', 'EQUITY', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'GRANTS_OTHER_CAPITAL', 'GRANTS_DONATIONS',
     'Donations and grants recorded in capital',
     'Misaada na ruzuku iliyowekwa kwenye mtaji'),
    (1240, '3.2', '3', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Reserves and surplus',
     'Matengo na ziada'),
    (1250, '3.2.1', '3.2', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Reserves',
     'Matengo'),
    (1260, '3.2.1.1', '3.2.1', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Statutory reserves',
     'Matengo ya kisheria'),
    (1270, '300011', '3.2.1.1', 'EQUITY', 'POSTABLE', FALSE, FALSE, FALSE,
     NULL, 'STATUTORY_RESERVE', NULL, 'RESERVES_RETAINED', 'STATUTORY_RESERVE',
     'Reserve funds',
     'Fedha za matengo'),
    (1280, '3.2.1.2', '3.2.1', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Revaluation reserves',
     'Matengo ya uthamini upya'),
    (1290, '300008', '3.2.1.2', 'EQUITY', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', 'REVALUATION_RESERVE',
     'Fixed asset revaluation reserve',
     'Tengo la uthamini upya wa mali za kudumu'),
    (1300, '3.2.1.3', '3.2.1', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other reserves and funds',
     'Matengo na mifuko mingine'),
    (1310, '300901', '3.2.1.3', 'EQUITY', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'RESERVES_RETAINED', 'OTHER_RESERVES',
     'Other reserves',
     'Matengo mengine'),
    (1320, '300902', '3.2.1.3', 'EQUITY', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'RESERVES_RETAINED', 'OTHER_RESERVES',
     'Share transfer fund',
     'Mfuko wa uhamisho wa hisa'),
    (1330, '3.2.2', '3.2', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Accumulated surplus',
     'Ziada iliyolimbikizwa'),
    (1340, '3.2.2.1', '3.2.2', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Prior-year surplus',
     'Ziada ya miaka iliyopita'),
    (1350, '300012', '3.2.2.1', 'EQUITY', 'POSTABLE', FALSE, FALSE, FALSE,
     NULL, 'RETAINED_EARNINGS', NULL, 'RESERVES_RETAINED', 'RETAINED_EARNINGS',
     'Accumulated prior-year surplus or loss',
     'Malimbikizo ya faida au hasara ya miaka iliyopita'),
    (1360, '4', NULL, 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Income',
     'Mapato'),
    (1370, '4.1', '4', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Financial income',
     'Mapato ya kifedha'),
    (1380, '4.1.1', '4.1', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Income from members',
     'Mapato kutoka kwa wanachama'),
    (1390, '4.1.1.1', '4.1.1', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest from members',
     'Riba kutoka kwa wanachama'),
    (1400, '400004', '4.1.1.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest earned on lending',
     'Riba ya mikopo'),
    (1410, '4.1.1.2', '4.1.1', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Fees and penalties',
     'Ada na adhabu'),
    (1420, '400003', '4.1.1.2', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Fee and commission revenue',
     'Mapato ya ada na kamisheni'),
    (1430, '400009', '4.1.1.2', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Penalty revenue',
     'Mapato ya adhabu'),
    (1440, '4.1.2', '4.1', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Income from investments',
     'Mapato ya uwekezaji'),
    (1450, '4.1.2.1', '4.1.2', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest from investments',
     'Riba ya uwekezaji'),
    (1460, '400005', '4.1.2.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest earned on public securities',
     'Riba ya dhamana za Serikali'),
    (1470, '400006', '4.1.2.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest earned on institutional deposits',
     'Riba ya amana katika taasisi'),
    (1480, '400007', '4.1.2.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest earned from cooperatives / second-tier institutions',
     'Riba kutoka vyama vya ushirika / taasisi za ngazi ya pili'),
    (1490, '400008', '4.1.2.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest earned on miscellaneous investments',
     'Riba ya uwekezaji mwingine'),
    (1500, '4.2', '4', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other income',
     'Mapato mengine'),
    (1510, '4.2.1', '4.2', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Grants, recoveries and exceptional income',
     'Ruzuku, marejesho na mapato yasiyo ya kawaida'),
    (1520, '4.2.1.1', '4.2.1', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Miscellaneous income',
     'Mapato mengineyo'),
    (1530, '400011', '4.2.1.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Exceptional revenue',
     'Mapato yasiyo ya kawaida'),
    (1540, '402001', '4.2.1.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Donations and grants recorded as income',
     'Misaada na ruzuku iliyowekwa kwenye mapato'),
    (1550, '400901', '4.2.1.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Recoveries on loans written off',
     'Marejesho ya mikopo iliyofutwa'),
    (1560, '4.2.2', '4.2', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Foreign exchange',
     'Fedha za kigeni'),
    (1570, '4.2.2.1', '4.2.2', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Foreign exchange gains and losses',
     'Faida na hasara za fedha za kigeni'),
    (1580, '400902', '4.2.2.1', 'INCOME', 'POSTABLE', FALSE, FALSE, FALSE,
     NULL, 'FX_REALISED', NULL, NULL, NULL,
     'Realised foreign exchange gain or loss',
     'Faida au hasara halisi ya fedha za kigeni'),
    (1590, '400903', '4.2.2.1', 'INCOME', 'POSTABLE', FALSE, FALSE, FALSE,
     NULL, 'FX_REVALUATION', NULL, NULL, NULL,
     'Foreign exchange revaluation gain or loss',
     'Faida au hasara ya uthamini wa fedha za kigeni'),
    (1600, '400904', '4.2.2.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, 'FX_ROUNDING', NULL, NULL, NULL,
     'Foreign exchange rounding',
     'Tofauti za kuzungusha fedha za kigeni'),
    (1610, '5', NULL, 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Expenses',
     'Matumizi'),
    (1620, '5.1', '5', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Financial expenses',
     'Matumizi ya kifedha'),
    (1630, '5.1.1', '5.1', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest expense',
     'Gharama za riba'),
    (1640, '5.1.1.1', '5.1.1', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest costs',
     'Gharama za riba kwa aina'),
    (1650, '500007', '5.1.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest cost of borrowing',
     'Gharama za riba ya mikopo kutoka nje'),
    (1660, '500008', '5.1.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest cost on member deposits and savings',
     'Gharama za riba ya amana na akiba za wanachama'),
    (1670, '500009', '5.1.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Miscellaneous interest cost',
     'Gharama nyinginezo za riba'),
    (1680, '5.2', '5', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Operating expenses',
     'Matumizi ya uendeshaji'),
    (1690, '5.2.1', '5.2', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Staff costs',
     'Gharama za watumishi'),
    (1700, '5.2.1.1', '5.2.1', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Salaries and benefits',
     'Mishahara na stahiki'),
    (1710, '500000', '5.2.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Employee wages and salaries',
     'Mishahara na ujira wa watumishi'),
    (1720, '500010', '5.2.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other employee costs and benefits',
     'Gharama nyingine na stahiki za watumishi'),
    (1730, '5.2.2', '5.2', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Premises and administration',
     'Majengo na utawala'),
    (1740, '5.2.2.1', '5.2.2', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Premises and equipment',
     'Majengo na vifaa'),
    (1750, '500011', '5.2.2.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Premises rental',
     'Kodi ya pango'),
    (1760, '501003', '5.2.2.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Repairs and upkeep',
     'Matengenezo na ukarabati'),
    (1770, '502000', '5.2.2.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Depreciation charge',
     'Gharama ya uchakavu'),
    (1780, '5.2.2.2', '5.2.2', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Administration',
     'Utawala'),
    (1790, '500012', '5.2.2.2', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'General operating costs',
     'Gharama za jumla za uendeshaji'),
    (1800, '500013', '5.2.2.2', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Professional service costs',
     'Gharama za huduma za kitaalamu'),
    (1810, '500014', '5.2.2.2', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Miscellaneous operating costs',
     'Gharama nyinginezo za uendeshaji'),
    (1820, '5.3', '5', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Impairment, tax and exceptional costs',
     'Upungufu wa thamani, kodi na gharama zisizo za kawaida'),
    (1830, '5.3.1', '5.3', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Impairment',
     'Upungufu wa thamani'),
    (1840, '5.3.1.1', '5.3.1', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Impairment charges',
     'Gharama za upungufu wa thamani'),
    (1850, '500015', '5.3.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Loan impairment expense',
     'Gharama ya upungufu wa thamani ya mikopo'),
    (1860, '500016', '5.3.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Investment and other impairment expense',
     'Gharama ya upungufu wa thamani ya uwekezaji na mali nyingine'),
    (1870, '5.3.2', '5.3', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Tax and exceptional costs',
     'Kodi na gharama zisizo za kawaida'),
    (1880, '5.3.2.1', '5.3.2', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Tax and exceptional expenditure',
     'Kodi na matumizi yasiyo ya kawaida'),
    (1890, '500017', '5.3.2.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Exceptional expenditure',
     'Matumizi yasiyo ya kawaida'),
    (1900, '500901', '5.3.2.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Income tax expense',
     'Gharama ya kodi ya mapato')
) AS v (sort_order, account_code, parent_code, account_class, account_usage, contra,
    manual, monetary, control_kind, designation, watch, cash_flow, equity, name_en, name_sw)
CROSS JOIN (
    SELECT t.id
    FROM public.chart_template t
    JOIN public.regulatory_pack p ON p.id = t.pack_id
    WHERE p.pack_code IN ('TZ-TCDC-TIER3A', 'TZ-TCDC-TIER3B') AND t.code = 'SACCO-GENERIC'
) AS t;

INSERT INTO public.chart_template_account (
    chart_template_id, account_code, parent_code, account_class, account_usage,
    is_contra_account, manual_posting_allowed, is_monetary, control_subledger_kind, designation,
    balance_watch, names, classifications, sort_order, created_at, updated_at
)
SELECT t.id, v.account_code, v.parent_code, v.account_class, v.account_usage,
    v.contra, v.manual, v.monetary, v.control_kind, v.designation, v.watch,
    pg_catalog.jsonb_build_object('en', v.name_en),
    CASE WHEN v.cash_flow IS NULL THEN '{}'::JSONB
         ELSE pg_catalog.jsonb_build_object(
             'CASH_FLOW', pg_catalog.jsonb_build_object('CASH_FLOW', v.cash_flow)) END
    || CASE WHEN v.equity IS NULL THEN '{}'::JSONB
         ELSE pg_catalog.jsonb_build_object('EQUITY_COMPONENT',
             pg_catalog.jsonb_build_object('EQUITY_COMPONENT', v.equity)) END,
    v.sort_order, pg_catalog.now(), pg_catalog.now()
FROM (VALUES
    (10, '1', NULL, 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Assets'),
    (20, '1.1', '1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Cash and cash equivalents'),
    (30, '1.1.1', '1.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Cash'),
    (40, '1.1.1.1', '1.1.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Cash in hand'),
    (50, '1.1.1.1.01', '1.1.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'CASH_EQUIVALENTS', NULL,
     'Cash in hand (vault)'),
    (60, '1.1.1.1.02', '1.1.1.1', 'ASSET', 'POSTABLE', FALSE, FALSE, TRUE,
     'TELLER_CASH', NULL, NULL, 'CASH_EQUIVALENTS', NULL,
     'Cash held by tellers'),
    (70, '1.1.2', '1.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Balances with institutions'),
    (80, '1.1.2.1', '1.1.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Cash at bank'),
    (90, '1.1.2.1.01', '1.1.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'CASH_EQUIVALENTS', NULL,
     'Current accounts with banks'),
    (100, '1.1.2.1.02', '1.1.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'CASH_EQUIVALENTS', NULL,
     'Mobile money balances'),
    (110, '1.2', '1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Loans to members'),
    (120, '1.2.1', '1.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Loan portfolio'),
    (130, '1.2.1.1', '1.2.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Gross loan portfolio'),
    (140, '1.2.1.1.01', '1.2.1.1', 'ASSET', 'POSTABLE', FALSE, FALSE, TRUE,
     'LOAN_PRINCIPAL', NULL, NULL, 'LOANS_TO_MEMBERS', NULL,
     'Member loan principal'),
    (150, '1.2.1.2', '1.2.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Loan allowances and suspended interest'),
    (160, '1.2.1.2.01', '1.2.1.2', 'ASSET', 'POSTABLE', TRUE, TRUE, TRUE,
     NULL, NULL, NULL, 'IMPAIRMENT', NULL,
     'Allowance for loan loss'),
    (170, '1.2.1.2.02', '1.2.1.2', 'ASSET', 'POSTABLE', TRUE, TRUE, TRUE,
     NULL, NULL, NULL, 'IMPAIRMENT', NULL,
     'Loan interest in suspense'),
    (180, '1.3', '1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Financial investments'),
    (190, '1.3.1', '1.3', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Debt and placements'),
    (200, '1.3.1.1', '1.3.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Securities and placements'),
    (210, '1.3.1.1.01', '1.3.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Government securities'),
    (220, '1.3.1.1.02', '1.3.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Placements with banks, SACCOs and similar institutions'),
    (230, '1.3.1.1.03', '1.3.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Commercial papers, notes and bonds'),
    (240, '1.3.2', '1.3', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Equity and funds'),
    (250, '1.3.2.1', '1.3.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Funds and shares'),
    (260, '1.3.2.1.01', '1.3.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Collective investment schemes'),
    (270, '1.3.2.1.02', '1.3.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Equity investments in subsidiaries and related entities'),
    (280, '1.3.2.1.03', '1.3.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'INVESTMENTS', NULL,
     'Investments in companies'),
    (290, '1.3.3', '1.3', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Investment allowances'),
    (300, '1.3.3.1', '1.3.3', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Allowances on investments'),
    (310, '1.3.3.1.01', '1.3.3.1', 'ASSET', 'POSTABLE', TRUE, TRUE, TRUE,
     NULL, NULL, NULL, 'IMPAIRMENT', NULL,
     'Allowance for investment impairment'),
    (320, '1.4', '1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Property and equipment'),
    (330, '1.4.1', '1.4', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Property'),
    (340, '1.4.1.1', '1.4.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Land, buildings and leases'),
    (350, '1.4.1.1.01', '1.4.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Investment properties'),
    (360, '1.4.1.1.02', '1.4.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Land and buildings'),
    (370, '1.4.1.1.03', '1.4.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Prepaid lease rentals'),
    (380, '1.4.2', '1.4', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Equipment and intangibles'),
    (390, '1.4.2.1', '1.4.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Equipment and intangible assets'),
    (400, '1.4.2.1.01', '1.4.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Furniture, equipment and vehicles'),
    (410, '1.4.2.1.02', '1.4.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', NULL,
     'Intangible assets'),
    (420, '1.4.3', '1.4', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Depreciation and amortisation'),
    (430, '1.4.3.1', '1.4.3', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Accumulated depreciation and amortisation'),
    (440, '1.4.3.1.01', '1.4.3.1', 'ASSET', 'POSTABLE', TRUE, TRUE, FALSE,
     NULL, NULL, NULL, 'DEPRECIATION', NULL,
     'Accumulated depreciation and amortisation'),
    (450, '1.5', '1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Receivables and other assets'),
    (460, '1.5.1', '1.5', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Receivables'),
    (470, '1.5.1.1', '1.5.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Prepayments and sundry receivables'),
    (480, '1.5.1.1.01', '1.5.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Prepayments'),
    (490, '1.5.1.1.02', '1.5.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Sundry receivables'),
    (500, '1.5.1.1.03', '1.5.1.1', 'ASSET', 'POSTABLE', FALSE, FALSE, TRUE,
     'ACCRUED_INTEREST_RECEIVABLE', NULL, NULL, 'OTHER_ASSETS', NULL,
     'Accrued interest on loans'),
    (510, '1.5.1.1.04', '1.5.1.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Accrued investment income'),
    (520, '1.5.1.2', '1.5.1', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Tax and retirement benefit receivables'),
    (530, '1.5.1.2.01', '1.5.1.2', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Tax recoverable'),
    (540, '1.5.1.2.02', '1.5.1.2', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Deferred tax assets'),
    (550, '1.5.1.2.03', '1.5.1.2', 'ASSET', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Retirement benefit assets'),
    (560, '1.5.2', '1.5', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other assets'),
    (570, '1.5.2.1', '1.5.2', 'ASSET', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Internal, suspense and other assets'),
    (580, '1.5.2.1.01', '1.5.2.1', 'ASSET', 'POSTABLE', FALSE, FALSE, FALSE,
     NULL, 'INTER_BRANCH', NULL, 'INTER_BRANCH', NULL,
     'Inter-branch account'),
    (590, '1.5.2.1.02', '1.5.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, 'SUSPENSE', 'OTHER_ASSETS', NULL,
     'Asset suspense'),
    (600, '1.5.2.1.03', '1.5.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, 'CLEARING', 'OTHER_ASSETS', NULL,
     'Payments clearing'),
    (610, '1.5.2.1.04', '1.5.2.1', 'ASSET', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_ASSETS', NULL,
     'Other assets'),
    (620, '2', NULL, 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Liabilities'),
    (630, '2.1', '2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Members'' deposits'),
    (640, '2.1.1', '2.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Deposits'),
    (650, '2.1.1.1', '2.1.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Deposit balances'),
    (660, '2.1.1.1.01', '2.1.1.1', 'LIABILITY', 'POSTABLE', FALSE, FALSE, TRUE,
     'SAVINGS_DEPOSITS', NULL, NULL, 'MEMBER_DEPOSITS', NULL,
     'Members'' deposits'),
    (670, '2.1.1.2', '2.1.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest due to members'),
    (680, '2.1.1.2.01', '2.1.1.2', 'LIABILITY', 'POSTABLE', FALSE, FALSE, TRUE,
     'ACCRUED_INTEREST_PAYABLE', NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Interest payable on deposits'),
    (690, '2.2', '2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'External borrowings'),
    (700, '2.2.1', '2.2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Borrowings'),
    (710, '2.2.1.1', '2.2.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Lenders'),
    (720, '2.2.1.1.01', '2.2.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'BORROWINGS', NULL,
     'External borrowings'),
    (730, '2.2.1.1.02', '2.2.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Interest payable on borrowings'),
    (740, '2.3', '2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Payables and other liabilities'),
    (750, '2.3.1', '2.3', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Payables'),
    (760, '2.3.1.1', '2.3.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Tax and dividends'),
    (770, '2.3.1.1.01', '2.3.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Tax payable'),
    (780, '2.3.1.1.02', '2.3.1.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'RESERVES_RETAINED', NULL,
     'Dividends payable'),
    (790, '2.3.1.2', '2.3.1', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Accounts payable'),
    (800, '2.3.1.2.01', '2.3.1.2', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Accounts payable'),
    (810, '2.3.2', '2.3', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other liabilities'),
    (820, '2.3.2.1', '2.3.2', 'LIABILITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Deferred, suspense and other liabilities'),
    (830, '2.3.2.1.01', '2.3.2.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Deferred tax liability'),
    (840, '2.3.2.1.02', '2.3.2.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Retirement benefits liability'),
    (850, '2.3.2.1.03', '2.3.2.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, 'SUSPENSE', 'OTHER_LIABILITIES', NULL,
     'Liability suspense'),
    (860, '2.3.2.1.04', '2.3.2.1', 'LIABILITY', 'POSTABLE', FALSE, TRUE, TRUE,
     NULL, NULL, NULL, 'OTHER_LIABILITIES', NULL,
     'Other liabilities'),
    (870, '3', NULL, 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Equity'),
    (880, '3.1', '3', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Capital'),
    (890, '3.1.1', '3.1', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Share capital'),
    (900, '3.1.1.1', '3.1.1', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Shares'),
    (910, '3.1.1.1.01', '3.1.1.1', 'EQUITY', 'POSTABLE', FALSE, FALSE, FALSE,
     'SHARE_CAPITAL', NULL, NULL, 'SHARE_CAPITAL', 'SHARE_CAPITAL',
     'Members'' share capital'),
    (920, '3.1.2', '3.1', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Grants and donations'),
    (930, '3.1.2.1', '3.1.2', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Grants and donations in equity'),
    (940, '3.1.2.1.01', '3.1.2.1', 'EQUITY', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'GRANTS_OTHER_CAPITAL', 'GRANTS_DONATIONS',
     'Grants and donations'),
    (950, '3.2', '3', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Reserves and surplus'),
    (960, '3.2.1', '3.2', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Reserves'),
    (970, '3.2.1.1', '3.2.1', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Statutory and other reserves'),
    (980, '3.2.1.1.01', '3.2.1.1', 'EQUITY', 'POSTABLE', FALSE, FALSE, FALSE,
     NULL, 'STATUTORY_RESERVE', NULL, 'RESERVES_RETAINED', 'STATUTORY_RESERVE',
     'Statutory reserve'),
    (990, '3.2.1.1.02', '3.2.1.1', 'EQUITY', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'RESERVES_RETAINED', 'OTHER_RESERVES',
     'Other reserves'),
    (1000, '3.2.1.1.03', '3.2.1.1', 'EQUITY', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, 'PROPERTY_EQUIPMENT', 'REVALUATION_RESERVE',
     'Revaluation reserve'),
    (1010, '3.2.2', '3.2', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Retained earnings'),
    (1020, '3.2.2.1', '3.2.2', 'EQUITY', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Prior years'' retained earnings'),
    (1030, '3.2.2.1.01', '3.2.2.1', 'EQUITY', 'POSTABLE', FALSE, FALSE, FALSE,
     NULL, 'RETAINED_EARNINGS', NULL, 'RESERVES_RETAINED', 'RETAINED_EARNINGS',
     'Retained earnings'),
    (1040, '4', NULL, 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Income'),
    (1050, '4.1', '4', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Financial income'),
    (1060, '4.1.1', '4.1', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Income from the loan portfolio'),
    (1070, '4.1.1.1', '4.1.1', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest, fees and penalties'),
    (1080, '4.1.1.1.01', '4.1.1.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest on loans'),
    (1090, '4.1.1.1.02', '4.1.1.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Fees and commissions on loans'),
    (1100, '4.1.1.1.03', '4.1.1.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Penalties on loans'),
    (1110, '4.1.2', '4.1', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Income from investments'),
    (1120, '4.1.2.1', '4.1.2', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Investment income'),
    (1130, '4.1.2.1.01', '4.1.2.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Income from government securities'),
    (1140, '4.1.2.1.02', '4.1.2.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Income from placements with institutions'),
    (1150, '4.1.2.1.03', '4.1.2.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Income from other investments'),
    (1160, '4.2', '4', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other income'),
    (1170, '4.2.1', '4.2', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other operating and non-operating income'),
    (1180, '4.2.1.1', '4.2.1', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Recoveries, other income and donations'),
    (1190, '4.2.1.1.01', '4.2.1.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Recoveries on loans written off'),
    (1200, '4.2.1.1.02', '4.2.1.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other operating income'),
    (1210, '4.2.1.1.03', '4.2.1.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Non-operating income'),
    (1220, '4.2.1.1.04', '4.2.1.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Donations recorded as income'),
    (1230, '4.2.2', '4.2', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Foreign exchange'),
    (1240, '4.2.2.1', '4.2.2', 'INCOME', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Foreign exchange gains and losses'),
    (1250, '4.2.2.1.01', '4.2.2.1', 'INCOME', 'POSTABLE', FALSE, FALSE, FALSE,
     NULL, 'FX_REALISED', NULL, NULL, NULL,
     'Realised foreign exchange gain or loss'),
    (1260, '4.2.2.1.02', '4.2.2.1', 'INCOME', 'POSTABLE', FALSE, FALSE, FALSE,
     NULL, 'FX_REVALUATION', NULL, NULL, NULL,
     'Foreign exchange revaluation gain or loss'),
    (1270, '4.2.2.1.03', '4.2.2.1', 'INCOME', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, 'FX_ROUNDING', NULL, NULL, NULL,
     'Foreign exchange rounding'),
    (1280, '5', NULL, 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Expenses'),
    (1290, '5.1', '5', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Financial expenses'),
    (1300, '5.1.1', '5.1', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest and charges'),
    (1310, '5.1.1.1', '5.1.1', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest, fees and other financial expenses'),
    (1320, '5.1.1.1.01', '5.1.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Interest expense on deposits'),
    (1330, '5.1.1.1.02', '5.1.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Cost of external borrowings'),
    (1340, '5.1.1.1.03', '5.1.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Fees and commissions expense'),
    (1350, '5.1.1.1.04', '5.1.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Other financial expense'),
    (1360, '5.2', '5', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Operating expenses'),
    (1370, '5.2.1', '5.2', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'People'),
    (1380, '5.2.1.1', '5.2.1', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Personnel and governance'),
    (1390, '5.2.1.1.01', '5.2.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Personnel expenses'),
    (1400, '5.2.1.1.02', '5.2.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Governance expenses'),
    (1410, '5.2.2', '5.2', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Administration'),
    (1420, '5.2.2.1', '5.2.2', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Administration and marketing'),
    (1430, '5.2.2.1.01', '5.2.2.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Marketing expenses'),
    (1440, '5.2.2.1.02', '5.2.2.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Depreciation and amortisation'),
    (1450, '5.2.2.1.03', '5.2.2.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Administrative expenses'),
    (1460, '5.3', '5', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Impairment, tax and non-operating expenses'),
    (1470, '5.3.1', '5.3', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Impairment'),
    (1480, '5.3.1.1', '5.3.1', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Provisions'),
    (1490, '5.3.1.1.01', '5.3.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Provision for loan losses'),
    (1500, '5.3.1.1.02', '5.3.1.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Impairment of investments and other assets'),
    (1510, '5.3.2', '5.3', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Tax and non-operating expenses'),
    (1520, '5.3.2.1', '5.3.2', 'EXPENSE', 'HEADER', FALSE, FALSE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Taxes and other expenses'),
    (1530, '5.3.2.1.01', '5.3.2.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Income tax'),
    (1540, '5.3.2.1.02', '5.3.2.1', 'EXPENSE', 'POSTABLE', FALSE, TRUE, FALSE,
     NULL, NULL, NULL, NULL, NULL,
     'Non-operating expense')
) AS v (sort_order, account_code, parent_code, account_class, account_usage, contra,
    manual, monetary, control_kind, designation, watch, cash_flow, equity, name_en)
CROSS JOIN (
    SELECT t.id
    FROM public.chart_template t
    JOIN public.regulatory_pack p ON p.id = t.pack_id
    WHERE p.pack_code IN ('KE-SASRA-DT', 'KE-SASRA-NWDT') AND t.code = 'SACCO-GENERIC'
) AS t;

-- ---------------------------------------------------------------------------------------------
-- 3. Post-conditions.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    packs CONSTANT text[] := ARRAY[
        'TZ-TCDC-TIER3A', 'TZ-TCDC-TIER3B',
        'KE-SASRA-DT', 'KE-SASRA-NWDT'];
    listed CONSTANT text[] := ARRAY[
        '100000', '100001', '100003', '100004', '100005', '100007', '100008', '100010',
        '100011', '100012', '100013', '100014', '100015', '100016', '100017', '100018',
        '100019', '100020', '100021', '100022', '100023', '101001', '101002', '101003',
        '101005', '101006', '101007', '101008', '102002', '102003', '102004', '102005',
        '102006', '102007', '102008', '102009', '200000', '200006', '200014', '200015',
        '200016', '200017', '200018', '200019', '200020', '200021', '200022', '200023',
        '200024', '200025', '201012', '201013', '300005', '300006', '300007', '300008',
        '300009', '300010', '300011', '300012', '400003', '400004', '400005', '400006',
        '400007', '400008', '400009', '400011', '402001', '500000', '500007', '500008',
        '500009', '500010', '500011', '500012', '500013', '500014', '500015', '500016',
        '500017', '501003', '502000'];
    pack_name text;
    target_pack UUID;
    template UUID;
    tanzanian boolean;
    found_count BIGINT;
    offender text;
    contra text[];
BEGIN
    FOREACH pack_name IN ARRAY packs LOOP
        tanzanian := pack_name LIKE 'TZ-%';
        SELECT p.id INTO target_pack FROM public.regulatory_pack p WHERE p.pack_code = pack_name;

        SELECT count(*) INTO found_count FROM public.reporting_line l
        WHERE l.pack_id = target_pack AND l.scheme = 'CASH_FLOW';
        IF found_count <> 14 THEN
            RAISE EXCEPTION 'V75 post-condition failed: % has % CASH_FLOW lines, not 14',
                pack_name, found_count;
        END IF;
        SELECT count(*) INTO found_count FROM public.reporting_line l
        WHERE l.pack_id = target_pack AND l.scheme = 'EQUITY_COMPONENT';
        IF found_count <> 6 THEN
            RAISE EXCEPTION 'V75 post-condition failed: % has % EQUITY_COMPONENT lines, not 6',
                pack_name, found_count;
        END IF;
        SELECT count(*) INTO found_count FROM public.reporting_line l WHERE l.pack_id = target_pack;
        IF found_count <> 20 THEN
            RAISE EXCEPTION 'V75 post-condition failed: % has % lines, not 20',
                pack_name, found_count;
        END IF;

        SELECT count(*) INTO found_count FROM public.chart_template t
        WHERE t.pack_id = target_pack;
        SELECT t.id INTO template FROM public.chart_template t
        WHERE t.pack_id = target_pack AND t.code = 'SACCO-GENERIC' AND t.version_number = 1
          AND t.status = 'ACTIVE';
        IF found_count <> 1 OR template IS NULL THEN
            RAISE EXCEPTION 'V75 post-condition failed: % lacks its one template', pack_name;
        END IF;
        SELECT count(*) INTO found_count FROM public.chart_template_account a
        WHERE a.chart_template_id = template;
        IF found_count <> (CASE WHEN tanzanian THEN 190 ELSE 154 END) THEN
            RAISE EXCEPTION 'V75 post-condition failed: % template has % accounts',
                pack_name, found_count;
        END IF;

        -- Every account is reached from a root; posting accounts sit at level 5, headers above
        -- it with at least one child.
        WITH RECURSIVE tree AS (
            SELECT a.account_code, a.account_usage, 1 AS depth
            FROM public.chart_template_account a
            WHERE a.chart_template_id = template AND a.parent_code IS NULL
            UNION ALL
            SELECT c.account_code, c.account_usage, t.depth + 1
            FROM public.chart_template_account c
            JOIN tree t ON c.parent_code = t.account_code
            WHERE c.chart_template_id = template AND t.depth < 6
        )
        SELECT a.account_code INTO offender
        FROM public.chart_template_account a
        LEFT JOIN tree t ON t.account_code = a.account_code
        WHERE a.chart_template_id = template
          AND (t.depth IS NULL
              OR (a.account_usage = 'POSTABLE' AND t.depth <> 5)
              OR (a.account_usage = 'HEADER' AND (t.depth > 4 OR NOT EXISTS (
                  SELECT 1 FROM public.chart_template_account c
                  WHERE c.chart_template_id = template AND c.parent_code = a.account_code))))
        LIMIT 1;
        IF offender IS NOT NULL THEN
            RAISE EXCEPTION 'V75 post-condition failed: % account % breaks the five levels',
                pack_name, offender;
        END IF;

        SELECT a.account_code INTO offender
        FROM public.chart_template_account a
        JOIN public.chart_template_account p
          ON p.chart_template_id = a.chart_template_id AND p.account_code = a.parent_code
        WHERE a.chart_template_id = template
          AND (p.account_usage <> 'HEADER' OR p.account_class <> a.account_class)
        LIMIT 1;
        IF offender IS NOT NULL THEN
            RAISE EXCEPTION 'V75 post-condition failed: % account % has a wrong parent',
                pack_name, offender;
        END IF;

        -- A posting balance-sheet account names a cash-flow line of its own pack in force, an
        -- equity account an equity component too, and no other account names any line.
        SELECT a.account_code INTO offender
        FROM public.chart_template_account a
        WHERE a.chart_template_id = template
          AND (
              (a.account_usage = 'POSTABLE' AND a.account_class IN ('ASSET', 'LIABILITY', 'EQUITY'))
                  <> (a.classifications ? 'CASH_FLOW')
              OR (a.account_usage = 'POSTABLE' AND a.account_class = 'EQUITY')
                  <> (a.classifications ? 'EQUITY_COMPONENT')
              OR EXISTS (
                  SELECT 1
                  FROM pg_catalog.jsonb_each(a.classifications) s (scheme, statements)
                  CROSS JOIN LATERAL pg_catalog.jsonb_each_text(s.statements) x (statement, line)
                  WHERE NOT EXISTS (
                      SELECT 1 FROM public.reporting_line l
                      WHERE l.pack_id = target_pack AND l.scheme = s.scheme
                        AND l.statement_code = x.statement AND l.line_code = x.line
                        AND l.effective_from <= DATE '2026-01-01'
                        AND (l.effective_to IS NULL OR l.effective_to >= DATE '2026-01-01'))))
        LIMIT 1;
        IF offender IS NOT NULL THEN
            RAISE EXCEPTION 'V75 post-condition failed: % account % is classified wrongly',
                pack_name, offender;
        END IF;

        SELECT pg_catalog.string_agg(x.designation, ',' ORDER BY x.designation) INTO offender
        FROM public.chart_template_account x
        WHERE x.chart_template_id = template AND x.designation IS NOT NULL;
        IF offender IS DISTINCT FROM
            'FX_REALISED,FX_REVALUATION,FX_ROUNDING,INTER_BRANCH,'
            || 'RETAINED_EARNINGS,STATUTORY_RESERVE'
        THEN
            RAISE EXCEPTION 'V75 post-condition failed: % designations are %', pack_name, offender;
        END IF;
        SELECT pg_catalog.string_agg(x.control_subledger_kind, ','
            ORDER BY x.control_subledger_kind) INTO offender
        FROM public.chart_template_account x
        WHERE x.chart_template_id = template AND x.control_subledger_kind IS NOT NULL;
        IF offender IS DISTINCT FROM 'ACCRUED_INTEREST_PAYABLE,ACCRUED_INTEREST_RECEIVABLE,'
            || 'LOAN_PRINCIPAL,SAVINGS_DEPOSITS,SHARE_CAPITAL,TELLER_CASH'
        THEN
            RAISE EXCEPTION 'V75 post-condition failed: % control kinds are %', pack_name, offender;
        END IF;

        -- The gl_account CHECKs the template table does not copy. Retained earnings is also closed
        -- to manual posting (#524).
        SELECT a.account_code INTO offender
        FROM public.chart_template_account a
        WHERE a.chart_template_id = template
          AND (
              (a.account_usage = 'HEADER' AND (a.manual_posting_allowed OR a.is_contra_account
                  OR a.is_monetary))
              OR (a.is_monetary AND a.account_class NOT IN ('ASSET', 'LIABILITY'))
              OR (a.control_subledger_kind IS NOT NULL
                  AND (a.account_usage <> 'POSTABLE' OR a.manual_posting_allowed))
              OR (a.balance_watch IS NOT NULL AND (a.account_usage <> 'POSTABLE'
                  OR a.account_class NOT IN ('ASSET', 'LIABILITY')
                  OR a.control_subledger_kind IS NOT NULL))
              OR (a.designation IS NOT NULL AND (a.account_usage <> 'POSTABLE'
                  OR a.control_subledger_kind IS NOT NULL OR a.is_contra_account
                  OR a.manual_posting_allowed <> (a.designation = 'FX_ROUNDING')))
              OR (a.designation IN ('FX_ROUNDING', 'FX_REVALUATION', 'FX_REALISED')
                  AND a.account_class NOT IN ('INCOME', 'EXPENSE'))
              OR (a.designation IN ('RETAINED_EARNINGS', 'STATUTORY_RESERVE')
                  AND a.account_class <> 'EQUITY')
              OR (a.designation = 'INTER_BRANCH' AND (a.account_class NOT IN ('ASSET', 'LIABILITY')
                  OR a.is_monetary OR a.balance_watch IS NOT NULL)))
        LIMIT 1;
        IF offender IS NOT NULL THEN
            RAISE EXCEPTION 'V75 post-condition failed: % account % has a shape gl_account refuses',
                pack_name, offender;
        END IF;

        contra := CASE WHEN tanzanian
            THEN ARRAY['100003', '100023', '100903', '101006', '102008']
            ELSE ARRAY['1.2.1.2.01', '1.2.1.2.02', '1.3.3.1.01', '1.4.3.1.01'] END;
        IF contra IS DISTINCT FROM ARRAY(
            SELECT a.account_code FROM public.chart_template_account a
            WHERE a.chart_template_id = template AND a.is_contra_account
            ORDER BY a.account_code COLLATE "C")
        THEN
            RAISE EXCEPTION 'V75 post-condition failed: % has the wrong contra accounts', pack_name;
        END IF;

        SELECT a.account_code INTO offender
        FROM public.chart_template_account a
        CROSS JOIN LATERAL pg_catalog.unnest(
            CASE WHEN tanzanian THEN ARRAY['en', 'sw'] ELSE ARRAY['en'] END) AS lang (code)
        WHERE a.chart_template_id = template
          AND (a.names ->> lang.code IS NULL
              OR (a.names ->> lang.code) !~ '[^[:space:]]'
              OR pg_catalog.char_length(a.names ->> lang.code) > 200)
        LIMIT 1;
        IF offender IS NOT NULL THEN
            RAISE EXCEPTION 'V75 post-condition failed: % account % has a bad name',
                pack_name, offender;
        END IF;
        SELECT l.line_code INTO offender
        FROM public.reporting_line l
        CROSS JOIN LATERAL pg_catalog.unnest(
            CASE WHEN tanzanian THEN ARRAY['en', 'sw'] ELSE ARRAY['en'] END) AS lang (code)
        WHERE l.pack_id = target_pack
          AND (l.labels ->> lang.code IS NULL
              OR (l.labels ->> lang.code) !~ '[^[:space:]]'
              OR pg_catalog.char_length(l.labels ->> lang.code) > 200)
        LIMIT 1;
        IF offender IS NOT NULL THEN
            RAISE EXCEPTION 'V75 post-condition failed: % line % has a bad label',
                pack_name, offender;
        END IF;

        IF tanzanian THEN
            SELECT c.code INTO offender
            FROM pg_catalog.unnest(listed) AS c (code)
            WHERE NOT EXISTS (
                SELECT 1 FROM public.chart_template_account a
                WHERE a.chart_template_id = template AND a.account_code = c.code
                  AND a.account_usage = 'POSTABLE')
            LIMIT 1;
            IF offender IS NOT NULL OR pg_catalog.cardinality(listed) <> 83 THEN
                RAISE EXCEPTION 'V75 post-condition failed: % lacks listed code %',
                    pack_name, offender;
            END IF;
        END IF;
    END LOOP;
END $$;
