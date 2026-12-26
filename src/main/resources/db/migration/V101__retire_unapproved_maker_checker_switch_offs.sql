-- ADR 0066 (#550, owner decision 58): a stored `false` of the two older maker-checker switches
-- was never approved by a second person, so it is retired.
--
-- WHAT. Every CURRENT (effective_to IS NULL) row of `require_maker_checker_for_user_invites` or
-- `require_maker_checker_for_branch_creation` holding `false` is closed, the way the application
-- closes a superseded setting and V31 did: effective_to is set, never a DELETE, so the history
-- shows who had it off. From this release a switch goes off only through a request a second
-- person approves; a tenant that wants it off asks again.
--
-- LEFT ALONE. A `true` row, an unset switch, and every other key.
-- `require_maker_checker_for_period_close` is off by default, so its `false` changes nothing.
--
-- HOW. effective_to is GREATEST(NOW(), effective_from + 1 second), as V31, for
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
      AND setting_key IN (
          'require_maker_checker_for_user_invites',
          'require_maker_checker_for_branch_creation'
      )
      AND setting_value #>> '{}' = 'false';

    SELECT COUNT(*) INTO still_current
    FROM public.organisation_setting
    WHERE effective_to IS NULL
      AND setting_key IN (
          'require_maker_checker_for_user_invites',
          'require_maker_checker_for_branch_creation'
      )
      AND setting_value #>> '{}' = 'false';
    IF still_current <> 0 THEN
        RAISE EXCEPTION 'V101 expected no current false maker-checker rows but found %',
            still_current;
    END IF;
END
$$;
