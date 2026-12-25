# Member dormancy

The daily JobRunr job `member-dormancy-daily` makes quiet members `DORMANT` (#547, ADR 0062). No
route and no user does so.

- **Schedule:** `finaxis.member.dormancy.schedule` (`FINAXIS_MEMBER_DORMANCY_SCHEDULE`), 04:40 by
  default. At least one container must run the job worker.
- **Who:** `ACTIVE` members of `ACTIVE` tenants that have a business date. Suspended, exiting,
  exited and erased members, and a member with a status change waiting for its second person, are
  left alone.
- **When:** the by-laws' `dormancy_months` have passed, on the business date, since the latest of
  the member's admission, their last becoming `ACTIVE`, their last activity in any product, and the
  day each product's history starts.
- **What:** status `DORMANT`, a `MARK_DORMANT` history row, one `member.dormancy_mark` audit row and
  change-log rows (all `SYSTEM`), and the `member.dormant` message. Staff reactivate by a status
  request.

## Nothing happens

It does nothing for a tenant while any of these holds:

- no product implements `MemberActivity`, or none runs for the tenant (none does yet);
- a product's history started less than a whole dormancy period ago;
- no by-law version is in force, or it states no `dormancy_months`.

## Adding a provider

Implement `com.finaxis.platform.member.MemberActivity` as a bean. `coversFrom` must be the first day
from which the product would know of any activity: a date that is too early makes long-standing
members dormant at once. Report only the member's own acts.

## Failures and meters

Each member is marked in a transaction of their own; a failure is logged as
`member.dormancy_daily_failed` with the class name and tried again at the next run, as is the rest
of a tenant whose reads fail. The job is safe to run twice. Meters:
`finaxis.member.dormancy.marked`, `.failed_members`, `.failed_tenants`.
