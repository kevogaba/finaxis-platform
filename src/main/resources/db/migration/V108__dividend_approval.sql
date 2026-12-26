-- #562 (ADR 0064 S6, S19, S21): what the approval, the posting and the reversal of a dividend need
-- beside what V106 already holds. Design authority: docs/database/shares-erd.md
-- ("dividend_declaration", "dividend_allocation").
--
-- WHAT IT ADDS.
--   1. dividend_declaration.return_reason (why a checker sent it back, while it is a draft again)
--      and deducts_share_arrears (what the by-laws said when it was approved), the foreign key of
--      its capital evidence to stored_object (V78), and a CHECK that an approved dividend holds its
--      evidence, its tax rate, its pack version and that by-law.
--   2. dividend_allocation.tax_journal_entry_id: the tax withheld is a journal of its own, because
--      a posting rule posts all of its lines and the ledger has no line of zero.
--   3. The permission section (from the marker to the end): dividend.approve (HIGH, id 013 of the
--      44000000-... block), its view requirement and its grants to the administrator roles.
--
-- EXISTING TENANTS. No dividend can have been approved before this migration, so no row changes.
--
-- GRANTS. The application role may update the three new columns, beside those V106 gave it.
--
-- RE-RUNS. Part 1 and 2 are not re-runnable (ADD COLUMN without IF NOT EXISTS). Part 3 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (DividendApprovalPermissionMigrationTests). Post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '44000000-0000-0000-0000-000000000013' OR permission_code = 'dividend.approve'
    ) THEN
        RAISE EXCEPTION 'V108: 44000000-...-013 or dividend.approve is already taken';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.dividend_declaration
        WHERE status IN ('APPROVED', 'POSTED', 'REVERSED')
    ) THEN
        RAISE EXCEPTION 'V108: a dividend was approved before anything could approve one';
    END IF;
END $$;

ALTER TABLE public.dividend_declaration
    ADD COLUMN return_reason TEXT,
    ADD COLUMN deducts_share_arrears BOOLEAN,
    ADD CONSTRAINT fk_dividend_declaration_capital_evidence
        FOREIGN KEY (organisation_id, capital_evidence_document_id)
        REFERENCES public.stored_object (organisation_id, id),
    ADD CONSTRAINT chk_dividend_declaration_return
        CHECK (return_reason IS NULL OR (status IN ('DRAFT', 'CANCELLED')
            AND char_length(return_reason) BETWEEN 1 AND 500
            AND return_reason ~ '[^[:space:]]')),
    ADD CONSTRAINT chk_dividend_declaration_gates
        CHECK (status NOT IN ('APPROVED', 'POSTED', 'REVERSED')
            OR num_nulls(capital_evidence_document_id, withholding_tax_percent, pack_version_id,
                deducts_share_arrears) = 0);

ALTER TABLE public.dividend_allocation
    ADD COLUMN tax_journal_entry_id UUID,
    ADD CONSTRAINT fk_dividend_allocation_tax_journal
        FOREIGN KEY (organisation_id, tax_journal_entry_id)
        REFERENCES public.journal_entry (organisation_id, id),
    ADD CONSTRAINT chk_dividend_allocation_tax_posted
        CHECK (tax_journal_entry_id IS NULL OR journal_entry_id IS NOT NULL);

COMMENT ON COLUMN public.dividend_declaration.return_reason IS
    'Why a checker returned the dividend; cleared when it is submitted again. Not in audit_event.';
COMMENT ON COLUMN public.dividend_declaration.deducts_share_arrears IS
    'Whether the dividend first pays the shares a member is behind with: the by-law '
    'dividend_deducts_share_arrears on the day of the approval (ADR 0064 S21).';
COMMENT ON COLUMN public.dividend_allocation.tax_journal_entry_id IS
    'The journal that moved the tax of this allocation''s batch from the members to the revenue '
    'authority; null when the whole batch owed none.';

GRANT UPDATE (return_reason, deducts_share_arrears)
    ON TABLE public.dividend_declaration TO "${app-role}";
GRANT UPDATE (tax_journal_entry_id) ON TABLE public.dividend_allocation TO "${app-role}";

-- ---------------------------------------------------------------------------------------------
-- The permission (ADR 0064, block 44000000-..., module shares)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('44000000-0000-0000-0000-000000000013', 'dividend.approve', 'Approve dividends',
     'shares', 'Approve a dividend, which posts it, return it for a correction, and reverse a '
     'posted one (ADR 0064 S6, S21).', 'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'dividend.view'
WHERE mutation.permission_code = 'dividend.approve'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): the new code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code = 'dividend.approve'
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold it (V23's rule). No
-- other seeded bundle does.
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
  AND p.permission_code = 'dividend.approve'
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    seeded BIGINT;
    paired BIGINT;
    held BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'shares' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND id = '44000000-0000-0000-0000-000000000013' AND permission_code = 'dividend.approve'
      AND kind = 'MUTATION' AND risk_level = 'HIGH';
    IF seeded <> 1 THEN
        RAISE EXCEPTION 'V108 post-condition failed: dividend.approve is not '
            'seeded as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'dividend.view'
      AND m.permission_code = 'dividend.approve';
    IF paired <> 1 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = 'dividend.approve') <> 1 THEN
        RAISE EXCEPTION 'V108 post-condition failed: expected exactly one view requirement for '
            'the dividend mutation, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'dividend.approve'
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 1 THEN
        RAISE EXCEPTION 'V108 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 1 '
            'code', held;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM public.role r
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (r.role_code = 'TENANT_ADMIN'
           OR (r.role_code = 'local-admin'
               AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))
      AND (SELECT COUNT(*) FROM public.role_permission rp
           JOIN public.permission p ON p.id = rp.permission_id
           WHERE rp.role_id = r.id
             AND p.permission_code = 'dividend.approve') <> 1;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V108 post-condition failed: % tenant administrator role(s) lack '
            'dividend.approve', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'dividend.approve'
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V108 post-condition failed: % grant(s) of dividend.approve sit outside '
            'the administrator roles', widened;
    END IF;
END $$;
