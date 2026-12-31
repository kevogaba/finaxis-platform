-- Issue #617 (E6.13, epic #603): the messages that tell a member about a loan.
-- Design authority: docs/database/lending-erd.md ("Messages (#617)") and ADR 0069 (N4). If this
-- file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS. The platform default templates, by SMS and email, in English and Kiswahili, of six
-- events: an application received, refused and offered, a loan paid out, an instalment due soon and
-- a loan in arrears. Data only: no table, no permission, no grant.
--
-- EXISTING TENANTS. None has a loan, so none gets a message. A society may write its own templates.
--
-- No trigger (ADR 0024 does not apply). One transaction; not idempotent (the pre-condition refuses
-- a second run).

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM public.notification_template WHERE event_code LIKE 'member.loan.%'
    ) THEN
        RAISE EXCEPTION 'V147 pre-condition failed: a template of a loan event exists already';
    END IF;
END $$;

-- They name no amount: a text may be read by someone else.
WITH wording (event_code, language, greeting, subject, sentence) AS (
    VALUES
        ('member.loan.received', 'en', 'Dear', 'We received your loan application',
         'We have received your loan application and will tell you what is decided. Member '
             'number: {member_number}.'),
        ('member.loan.refused', 'en', 'Dear', 'Your loan application was not approved',
         'We could not approve your loan application. Reason: {reason}. Please contact our office '
             'if you have questions. Member number: {member_number}.'),
        ('member.loan.offered', 'en', 'Dear', 'Your loan application was approved',
         'Your loan application was approved. Please come to our office to read the offer and '
             'accept it. Member number: {member_number}.'),
        ('member.loan.paid_out', 'en', 'Dear', 'Your loan has been paid out',
         'Your loan has been paid out. Your loan agreement says when each instalment is due. If '
             'you did not ask for a loan, contact our office at once. Member number: '
             '{member_number}.'),
        ('member.loan.due_soon', 'en', 'Dear', 'Your loan instalment is due soon',
         'An instalment of your loan is due on {due_date}. If your employer deducts it from your '
             'pay, you need to do nothing. Member number: {member_number}.'),
        ('member.loan.in_arrears', 'en', 'Dear', 'Your loan payment is late',
         'A payment on your loan is late. Please pay as soon as you can or contact our office. '
             'Member number: {member_number}.'),
        -- The Kiswahili wording needs a fluent reader, as V80's does.
        ('member.loan.received', 'sw', 'Ndugu', 'Tumepokea maombi yako ya mkopo',
         'Tumepokea maombi yako ya mkopo na tutakujulisha uamuzi. Namba ya uanachama: '
             '{member_number}.'),
        ('member.loan.refused', 'sw', 'Ndugu', 'Maombi yako ya mkopo hayakukubaliwa',
         'Hatukuweza kukubali maombi yako ya mkopo. Sababu: {reason}. Tafadhali wasiliana na '
             'ofisi yetu ukiwa na maswali. Namba ya uanachama: {member_number}.'),
        ('member.loan.offered', 'sw', 'Ndugu', 'Maombi yako ya mkopo yamekubaliwa',
         'Maombi yako ya mkopo yamekubaliwa. Tafadhali fika ofisini kwetu usome masharti ya mkopo '
             'na kuyakubali. Namba ya uanachama: {member_number}.'),
        ('member.loan.paid_out', 'sw', 'Ndugu', 'Mkopo wako umetolewa',
         'Mkopo wako umetolewa. Mkataba wako wa mkopo unaonyesha tarehe ya kila rejesho. Kama '
             'hukuomba mkopo, wasiliana na ofisi yetu mara moja. Namba ya uanachama: '
             '{member_number}.'),
        ('member.loan.due_soon', 'sw', 'Ndugu', 'Rejesho la mkopo wako linakaribia',
         'Rejesho la mkopo wako linatakiwa kulipwa tarehe {due_date}. Kama mwajiri wako '
             'hukata kwenye mshahara wako, huhitaji kufanya chochote. Namba ya uanachama: '
             '{member_number}.'),
        ('member.loan.in_arrears', 'sw', 'Ndugu', 'Malipo ya mkopo wako yamechelewa',
         'Malipo ya mkopo wako yamechelewa. Tafadhali lipa mapema iwezekanavyo au wasiliana na '
             'ofisi yetu. Namba ya uanachama: {member_number}.')
)
INSERT INTO public.notification_template (
    event_code, channel, language, subject, body, active, created_at, updated_at
)
SELECT event_code, 'SMS', language, CAST(NULL AS TEXT),
       '{society_name}: ' || greeting || ' {member_name}. ' || sentence, TRUE, NOW(), NOW()
FROM wording
UNION ALL
SELECT event_code, 'EMAIL', language, subject,
       greeting || ' {member_name},' || E'\n\n' || sentence || E'\n\n' || '{society_name}',
       TRUE, NOW(), NOW()
FROM wording;

DO $$
BEGIN
    IF (
        SELECT COUNT(*)
        FROM public.notification_template
        WHERE organisation_id IS NULL AND active AND event_code LIKE 'member.loan.%'
    ) <> 24 THEN
        RAISE EXCEPTION 'V147 post-condition failed: expected 24 default templates';
    END IF;
END $$;
