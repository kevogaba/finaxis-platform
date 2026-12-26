-- Issue #550 (epic #530, owner decision 60): why a legacy member imported as exited left.
-- Design authority: docs/database/member-erd.md ("member") and ADR 0062.
--
-- WHAT IT ADDS. member.imported_exit_reason, the optional exit_reason column of a legacy import
-- file, with the exit kinds of member_exit (V93). An imported member has no member_exit row: that
-- table records an exit made here, with its evidence. No message reaches a member recorded as dead
-- by either.
--
-- Personal data: in the access export, and nulled by erasure. No grant change (the application
-- role updates member, V76), no permission, no data, no trigger. Existing rows keep NULL, which
-- means not stated. One transaction under a 5 s lock timeout.

SET LOCAL lock_timeout = '5s';

ALTER TABLE public.member
    ADD COLUMN imported_exit_reason TEXT,
    ADD CONSTRAINT chk_member_imported_exit_reason CHECK (
        imported_exit_reason IS NULL OR (
            imported_exit_reason IN ('VOLUNTARY', 'DECEASED', 'EXPELLED')
            AND status = 'EXITED'
            AND import_batch_id IS NOT NULL));

COMMENT ON COLUMN public.member.imported_exit_reason IS
    'Why a member a legacy import brought in as exited had left, if the file said. Personal data.';
