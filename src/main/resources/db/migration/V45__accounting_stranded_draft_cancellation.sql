-- Issue #390: an administrator may cancel a draft whose author can no longer act.
--
-- WHY. #364 made a DRAFT GL account and a DRAFT manual journal their author's alone. A draft whose
-- author has left stays DRAFT for good, and a GL account draft also keeps its account_code under
-- the tenant-unique key and blocks its parent's deactivation. The owner's decision: only an
-- administrator may cancel such a draft. Design: docs/database/accounting-erd.md ("A stranded
-- draft is cancelled by an administrator").
--
-- WHAT.
--   1. accounting_draft.cancel   MUTATION, TENANT scope, HIGH, module accounting. Requires
--                                gl_account.view AND journal.view. Checked through the break-glass
--                                path by GlAccountLifecycleService.cancelStranded and
--                                ManualJournalService.cancelStranded (a person, a reason, a refusal
--                                audited DENIED).
--   2. chk_gl_account_status widened for CANCELLED, the terminal state of a cancelled draft. The
--      manual journal needs no widening: chk_manual_journal_status has admitted CANCELLED since
--      V10.
--   3. uq_gl_account_organisation_code rebuilt as a partial unique index that does not count a
--      CANCELLED row, so a cancelled draft frees its code. Same name, so the application's
--      duplicate-code translation and the documents keep naming it. No foreign key references
--      (organisation_id, account_code); every reference to gl_account is by id, and the row is
--      never deleted.
--
-- IDENTIFIER. 41000000-...-000000000028 is the next free id after V41's ...27 in the accounting
-- block; no later migration allocated one there.
--
-- GRANTS. V23's rule, as V41 applies it: PLATFORM_SUPER_ADMIN holds every ACTIVE code, and every
-- seeded tenant administrator (TENANT_ADMIN of every tenant, and the bootstrap local-admin of
-- FINAXIS-LOCAL) holds every ACTIVE TENANT-scope code; a tenant approved after this file gets it
-- through the TENANT_ADMIN bundle derived from the catalogue. Nobody else is granted it: not
-- ACCOUNTING_APPROVER, not ACCOUNTING_OPERATOR, no other seeded bundle, no PLATFORM_SUPPORT and no
-- direct membership override; roles a tenant composed itself (system_role = FALSE) are never
-- touched.
--
-- CATALOGUE METADATA. Both columns of V22 are NOT NULL, so kind and grant_scope are written with
-- the row, and both view requirements with them (ADR 0030).
--
-- gl_account is a small configuration table, not a hot one, so the index is built in this
-- transaction (not CONCURRENTLY) under a bounded lock wait. Re-runnable: the permission inserts are
-- ON CONFLICT DO NOTHING and the schema steps drop what they replace first. No trigger, no data
-- change, no new table (so no grant to the application role is needed).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF (
        SELECT COUNT(*) FROM permission
        WHERE permission_code IN ('gl_account.view', 'journal.view')
          AND status = 'ACTIVE' AND kind = 'VIEW'
    ) <> 2 THEN
        RAISE EXCEPTION 'Expected the ACTIVE VIEW permissions gl_account.view and journal.view';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'Expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF EXISTS (
        SELECT 1 FROM permission
        WHERE id = '41000000-0000-0000-0000-000000000028'
          AND permission_code <> 'accounting_draft.cancel'
    ) THEN
        RAISE EXCEPTION 'The accounting identifier 41000000-...-028 is taken by another code';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The permission
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('41000000-0000-0000-0000-000000000028', 'accounting_draft.cancel',
     'Cancel stranded accounting draft', 'accounting',
     'Cancel a GL account or manual-journal draft whose author can no longer act: held by the '
     || 'administrator roles and granted to anyone else deliberately.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
  ON required_view.permission_code IN ('gl_account.view', 'journal.view')
WHERE mutation.permission_code = 'accounting_draft.cancel'
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code = 'accounting_draft.cancel'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- Every seeded tenant administrator holds every ACTIVE tenant-scope code (V23).
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE r.system_role
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
  AND (
      r.role_code = 'TENANT_ADMIN'
      OR (r.role_code = 'local-admin'
          AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
  )
  AND p.permission_code = 'accounting_draft.cancel'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- 2. CANCELLED, the fifth GL account status
-- ---------------------------------------------------------------------------------------------

ALTER TABLE gl_account DROP CONSTRAINT IF EXISTS chk_gl_account_status;
ALTER TABLE gl_account
    ADD CONSTRAINT chk_gl_account_status
        CHECK (status IN ('DRAFT', 'PENDING_APPROVAL', 'ACTIVE', 'INACTIVE', 'CANCELLED'));

COMMENT ON COLUMN gl_account.status IS
    'DRAFT, PENDING_APPROVAL, ACTIVE, INACTIVE, CANCELLED. There is deliberately no REJECTED: '
    'rejection returns the account to DRAFT. CANCELLED (V45, #390) is terminal and reached only '
    'from DRAFT, by an administrator cancelling a draft whose author can no longer act; it frees '
    'the account_code under uq_gl_account_organisation_code and carries no control '
    'classification.';

COMMENT ON TABLE gl_account_transition_log IS
    'Append-only history of chart-of-accounts lifecycle transitions, written by the common '
    'transition executor: SUBMIT, APPROVE, REJECT, DEACTIVATE (issue #38) and CANCEL (V45, '
    '#390: an administrator cancelling a stranded DRAFT, the reason in reason).';

-- ---------------------------------------------------------------------------------------------
-- 3. A cancelled draft frees its code
-- ---------------------------------------------------------------------------------------------

ALTER TABLE gl_account DROP CONSTRAINT IF EXISTS uq_gl_account_organisation_code;
DROP INDEX IF EXISTS uq_gl_account_organisation_code;
CREATE UNIQUE INDEX uq_gl_account_organisation_code
    ON gl_account (organisation_id, account_code)
    WHERE status <> 'CANCELLED';

COMMENT ON INDEX uq_gl_account_organisation_code IS
    'Account codes are unique per tenant among the accounts that are not CANCELLED (V45, #390): a '
    'cancelled draft frees its code. Also the lookup by code and the chart listing''s keyset, '
    'both of which skip CANCELLED rows.';

DO $$
DECLARE
    seeded  INT;
    paired  INT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded
    FROM permission
    WHERE permission_code = 'accounting_draft.cancel'
      AND id = '41000000-0000-0000-0000-000000000028'
      AND module_code = 'accounting'
      AND kind = 'MUTATION' AND status = 'ACTIVE' AND grant_scope = 'TENANT'
      AND risk_level = 'HIGH';
    IF seeded <> 1 THEN
        RAISE EXCEPTION 'Expected accounting_draft.cancel seeded once but found %', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM permission_view_requirement r
    JOIN permission m ON m.id = r.permission_id
    JOIN permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code = 'accounting_draft.cancel'
      AND v.permission_code IN ('gl_account.view', 'journal.view');
    IF paired <> 2 THEN
        RAISE EXCEPTION
            'Expected accounting_draft.cancel to require two views but found % pairing(s)', paired;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM permission p
    WHERE p.permission_code = 'accounting_draft.cancel'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp
          WHERE rp.role_id = '50000000-0000-0000-0000-000000000001' AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION 'PLATFORM_SUPER_ADMIN lacks accounting_draft.cancel';
    END IF;

    SELECT COUNT(*) INTO missing
    FROM role r
    CROSS JOIN permission p
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (
          r.role_code = 'TENANT_ADMIN'
          OR (r.role_code = 'local-admin'
              AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
      )
      AND p.permission_code = 'accounting_draft.cancel'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp WHERE rp.role_id = r.id AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION '% seeded tenant administrator(s) lack accounting_draft.cancel', missing;
    END IF;

    -- The point of the code: no seeded non-admin role receives it from this file. A role a tenant
    -- composed itself is its own decision and is not checked here.
    SELECT COUNT(*) INTO widened
    FROM role_permission rp
    JOIN role r ON r.id = rp.role_id
    JOIN permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'accounting_draft.cancel'
      AND r.system_role
      AND r.role_code NOT IN ('TENANT_ADMIN', 'local-admin', 'PLATFORM_SUPER_ADMIN');
    IF widened > 0 THEN
        RAISE EXCEPTION '% non-administrator role(s) hold accounting_draft.cancel', widened;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_indexes
        WHERE schemaname = 'public' AND tablename = 'gl_account'
          AND indexname = 'uq_gl_account_organisation_code'
          AND indexdef LIKE 'CREATE UNIQUE INDEX%'
          AND indexdef LIKE '%WHERE (status <> ''CANCELLED''::text)%'
    ) THEN
        RAISE EXCEPTION 'Expected uq_gl_account_organisation_code to be a partial unique index';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'public.gl_account'::regclass
          AND conname = 'uq_gl_account_organisation_code'
    ) THEN
        RAISE EXCEPTION 'The table constraint uq_gl_account_organisation_code still exists';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'public.gl_account'::regclass
          AND conname = 'chk_gl_account_status'
          AND pg_get_constraintdef(oid) LIKE '%CANCELLED%'
    ) THEN
        RAISE EXCEPTION 'Expected chk_gl_account_status to admit CANCELLED';
    END IF;
END $$;
