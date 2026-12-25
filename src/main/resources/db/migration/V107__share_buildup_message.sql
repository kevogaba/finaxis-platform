-- #560 (ADR 0064 S8): the platform default templates of member.shares.overdue, the message to a
-- member who has paid less for their compulsory shares than is due by now, by SMS and email, in
-- English and Kiswahili. Data only: no table, no permission, no grant, no trigger. Who is behind is
-- worked out as it is read, so nothing is stored about a member.
--
-- The messages name no amount: a text may be read by someone else.
--
-- EXISTING TENANTS. Nobody is behind in a tenant whose by-laws and pack state no build-up, so a
-- tenant in use sends nothing until it sets the rule up.
--
-- One transaction; not idempotent (a second run breaks the templates' unique key).

WITH wording (language, greeting, subject, sentence) AS (
    VALUES
        ('en', 'Dear', 'Your member shares',
         'Your payment for member shares is behind. Please contact our office. '
             'Member number: {member_number}.'),
        -- The Kiswahili wording needs a fluent reader, as V80's does.
        ('sw', 'Ndugu', 'Hisa zako za uanachama',
         'Malipo ya hisa zako za uanachama yamechelewa. Tafadhali wasiliana na ofisi yetu. '
             'Namba ya uanachama: {member_number}.')
)
INSERT INTO public.notification_template (
    event_code, channel, language, subject, body, active, created_at, updated_at
)
SELECT 'member.shares.overdue', 'SMS', language, CAST(NULL AS TEXT),
       '{society_name}: ' || greeting || ' {member_name}. ' || sentence, TRUE, NOW(), NOW()
FROM wording
UNION ALL
SELECT 'member.shares.overdue', 'EMAIL', language, subject,
       greeting || ' {member_name},' || E'\n\n' || sentence || E'\n\n' || '{society_name}',
       TRUE, NOW(), NOW()
FROM wording;

DO $$
BEGIN
    IF (
        SELECT COUNT(*)
        FROM public.notification_template
        WHERE organisation_id IS NULL AND active AND event_code = 'member.shares.overdue'
    ) <> 4 THEN
        RAISE EXCEPTION 'V107 post-condition failed: expected 4 default templates of '
            'member.shares.overdue';
    END IF;
END $$;
