-- ADR 0064 S19 (owner decision of 2026-12-26) and ADR 0066: the share-reversal switch becomes a
-- declared maker-checker switch, on by default, so a stored `false` of it, which one person could
-- write and nobody approved, is retired.
--
-- WHAT. Every CURRENT (effective_to IS NULL) row of
-- `require_maker_checker_for_share_reversals` holding `false` is closed, the way the application
-- closes a superseded setting and V109 did: effective_to is set, never a DELETE, so the history
-- shows who had it off. From this release the switch goes off only through a request a second
-- person approves; a tenant that wants it off asks again.
--
-- LEFT ALONE. A `true` row, an unset switch, and every other key.
--
-- HOW. effective_to is GREATEST(NOW(), effective_from + 1 second), as V31 and V109, for
-- chk_organisation_setting_range. Only effective_to and updated_at are written. Idempotent.
-- Data only: no schema, no permission, no trigger (ADR 0024 does not apply).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    still_current BIGINT;
BEGIN
    UPDATE public.organisation_setting
    SET effective_to = GREATEST(NOW(), effective_from + INTERVAL '1 second'),
        updated_at = NOW()
    WHERE effective_to IS NULL
      AND setting_key = 'require_maker_checker_for_share_reversals'
      AND setting_value #>> '{}' = 'false';

    SELECT COUNT(*) INTO still_current
    FROM public.organisation_setting
    WHERE effective_to IS NULL
      AND setting_key = 'require_maker_checker_for_share_reversals'
      AND setting_value #>> '{}' = 'false';
    IF still_current <> 0 THEN
        RAISE EXCEPTION 'V112 expected no current false share-reversal switch rows but found %',
            still_current;
    END IF;
END
$$;
