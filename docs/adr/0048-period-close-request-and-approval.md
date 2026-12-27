# ADR 0048: A Per-Tenant Switch Makes A Period Close A Request And An Approval

## Status

Accepted and implemented: `V47` adds the `fiscal_period_close_request` table and its store, and
`FiscalPeriodCloseRequestService` with `FiscalPeriodLifecycleService.approveCloseRequest` the acts,
behind the tenant setting below. One refinement from implementation is recorded under decision 5:
the approval does not read the switch.

Date: 2026-12-09

Builds on:

- [ADR 0032](0032-per-tenant-maker-checker-switches.md), the per-tenant maker-checker switches;
- [ADR 0022](0022-accounting-date-and-fiscal-period-concurrency.md), the period lock protocol;
- #363's `FiscalPeriodCloseReadinessPolicy`;
- #364's separation-of-duties controls (`AccountingControls`).

Closes the deferral recorded under "Separation of duties (#364)" in
`docs/security/accounting-authorization.md`.

Amended by [ADR 0066](0066-a-tenant-switch-for-every-maker-checker-decision.md) (#550): the
switch is still off by default, and turning it off now needs a second person.

Amended: `GET /fiscal-periods/{id}/close-readiness` tells what would refuse the close as the books
stand (`FiscalPeriodCloseReadinessPolicy.problemsOf`, without a lock). Decision 5 stands: a request
is still accepted with problems outstanding, because they may be gone when it is approved.

## Context

A period close needs `fiscal_period.close`, a reason and a person. It has no second actor.

Reopen and lock are the two-actor acts: the closer can do neither. That covers what a close can
cause *after* it happens. It does not give a tenant a second person *before* posting into the
period stops.

#364 deferred a second actor on close for two reasons:

- It needs a pending state, which the period's own FSM does not have.
- A tenant with a single administrator must still be able to close a month.

The owner's answer to Q4 is that the second actor on close is **switchable per tenant, off by
default**. Every other accounting act keeps a mandatory second actor.

Two constraints shape the design:

- **Accounting cannot read lifecycle.** The `accounting` module's `allowedDependencies` name no
  lifecycle package. Tenant settings, and the organisation row they serialise on, belong to
  lifecycle.
- **Readiness is decided under the period's lock.** ADR 0022 and #363 put "may the books close?"
  inside `FiscalPeriodCloseReadinessPolicy`, evaluated against the snapshot read under the period's
  exclusive lock. A two-step close must not move that decision to the request, because the request
  is made before the lock that matters.

## Decision

1. **The switch is the tenant setting `require_maker_checker_for_period_close`.**
   - Its type is `BOOLEAN`, in the `Approvals` group, with catalogue default `false`.
   - **It is on only while the tenant stores the literal `true`.** An unset setting and any other
     value mean off.
   - This is the opposite polarity to ADR 0032's two switches, on purpose. Those protect controls
     that existed before their switch did, so they fail closed. This one adds a control that did not
     exist, and the owner's default for it is off.
   - It joins `TenantSettingCatalog.makerCheckerKeys`. A change is therefore audited `HIGH`, and it
     takes the organisation row lock (`FOR NO KEY UPDATE`), exactly as ADR 0032 decided for the
     other two keys.

2. **Accounting reads the switch through a port of its own.**
   - The port is `AccountingCloseControls.periodCloseRequiresSecondActor(organisationId)`, in the
     accounting root package beside `AccountingTenantLookup`. Lifecycle implements it.
   - The implementation reads the setting **after taking the organisation row `FOR SHARE`**. That
     lock conflicts with the setting writer's `FOR NO KEY UPDATE`, so a close never acts on a value
     a committed change has replaced.
   - The port answers a boolean and exposes no setting key.

3. **A close request is its own small aggregate, `fiscal_period_close_request`.** It is not a
   period state.
   - The period keeps its four states (`FUTURE`, `OPEN`, `CLOSED`, `LOCKED`). A `PENDING_CLOSE`
     state would have to be honoured by the posting path, the readiness policy, the business-date
     advance and every report, and posting into a period awaiting its close is legal and wanted.
   - A request is `PENDING`, then `APPROVED`, `REJECTED` or `WITHDRAWN`, and is terminal after that.
   - At most one request per period is `PENDING`, enforced by a partial unique index.
   - The request keeps its own free text: the request reason and the decision reason. They belong
     on the aggregate, not in `audit_event` (#366).
   - Column definitions are in `docs/database/accounting-erd.md`, "Column definitions for the issue
     #379 table".

4. **Every request act reuses `fiscal_period.close`.** That covers request, approve, reject and
   withdraw; there is no new permission code and no catalogue change. The two halves are told
   apart by **identity**, as reopen and lock already are:
   - The approver and the rejecter are never the requester. The refusal is 403
     `accounting.fiscal_period_close_self_approval`.
   - Only the requester withdraws. The refusal is 403
     `accounting.fiscal_period_close_not_the_requester`.

   The database repeats the rule as a backstop:
   `CHECK (status NOT IN ('APPROVED', 'REJECTED') OR decided_by <> requested_by)`.

   A separate `fiscal_period.close_request` code was considered. It would let a role request
   without being able to approve. Nobody has asked for that, it would cost a permission migration
   and V23-style grants, and `ACCOUNTING_APPROVER` would hold both codes anyway. It stays a
   one-migration follow-up if a tenant needs it.

5. **What each act does.** Every act is a `@Transactional` method of
   `FiscalPeriodLifecycleService`, beside `close`. Each one reconciles the command with the ambient
   context, refuses a system actor (`requireAccountableActor`) and takes a reason through
   `requireReason` where marked.

   | Act | Reason | Takes, in this order | Refused when |
   | --- | --- | --- | --- |
   | Request | required, 1-500 characters | the period lock (bounded by the close lock timeout) | the period is not `OPEN`; a request is already `PENDING` (409 `accounting.fiscal_period_close_request_pending`) |
   | Approve | none of its own (the close's reason is the request's) | the period lock, then the request `FOR UPDATE` | the request is not `PENDING`; the approver is the requester; the policy refuses |
   | Reject | required | the period lock, then the request `FOR UPDATE` | the request is not `PENDING`; the rejecter is the requester |
   | Withdraw | none | the period lock, then the request `FOR UPDATE` | the request is not `PENDING`; the actor is not the requester |

   - The policy in the Approve row is `FiscalPeriodCloseReadinessPolicy`, evaluated against the
     period as read under its lock, with the request's `close_before_period_end`.
   - **Approval runs the close itself.** It is the same `CLOSE` transition, the same readiness
     policy, the same transition-log row and the same `closeProof`. The approver is the
     transition's actor. The request's reason becomes the close's `status_reason`. The log row's
     metadata adds `closeRequestId` and `requestedBy`.
   - The approval does **not** read the switch (an earlier draft of this table said it did).
     Approval needs a second person whatever the switch says (decision 6), so the value could
     change nothing, and not reading it keeps the organisation row out of the approval's locks.
   - Readiness is **not** decided at request time. A request is a statement of intent; the books
     are proven ready by the act that closes them, under the lock, or not at all.

6. **The direct close and the request path never coexist on one period.**
   - With the switch **on**, `close` is refused with 409
     `accounting.fiscal_period_close_requires_approval`. This is read under the period lock, as
     decision 2 describes.
   - With the switch **off**, `close` works as today, but a `PENDING` request on the period refuses
     it (409 `accounting.fiscal_period_close_request_pending`). The request is withdrawn or decided
     first.
   - So a period leaves `OPEN` only through the approval of its pending request, or through a
     direct close while none is pending. A `PENDING` request never sits on a closed period.
   - A tenant may use requests with the switch off. Approval still needs a second person: the
     switch decides whether the direct path exists, not what a request means.

7. **Locks are taken in one order.** The order is period (`FOR UPDATE`, as today), then request
   (`FOR UPDATE`), then organisation (`FOR SHARE`, only to read the switch, and only by the direct
   close). The readiness policy's `FOR SHARE` on the previous period comes after all of them.
   - The setting writer takes only the organisation row, and no request path takes a period lock
     while holding the organisation row, so the order cannot cycle.
   - The maker lookup (the request's `requested_by`) is read under the request lock, which is
     itself taken under the period lock. That is what makes the self-approval rule hold against a
     concurrent withdraw-and-re-request.

8. **Audited as the rest of accounting is.** Rows are built through `AccountingAuditCommands`, with
   ids, codes and lengths only, never a reason:
   - `fiscal_period.close_request` when a request is made.
   - `fiscal_period.close_request_reject` when one is rejected.
   - `fiscal_period.close_request_withdraw` when one is withdrawn.
   - An approval writes the existing `fiscal_period.close` row, with the facts `closeRequestId` and
     `requestedBy` added.
   - A refused self-approval, a refused withdraw by someone else, a system actor and a missing
     reason each write one independent `DENIED` row. That row goes through
     `AuditService.recordIndependently`, carries the refusal code, and is written before the
     refusal is raised.

## Consequences

- No behaviour changes until a tenant stores `true`. The direct close is refused only while a
  request is pending, and nobody makes requests today.
- A tenant that switches the control on cannot close a month alone. Its administrator turns the
  switch off again, which is audited `HIGH`. ADR 0032 accepted the same trade.
- A request's reason and the rejection's reason live on the request row, readable through the
  request list (`fiscal_period.view`) and never through `audit.view`.
- `V47` adds one table, the repository's only migration for this issue. The application role gets
  `SELECT, INSERT` and a column-level `UPDATE` on the decision columns only, never `DELETE`. The
  requester, the request reason and the period cannot be rewritten.
- The REST routes came with #52 (ADR 0051, PR 2): `POST /api/v1/accounting/fiscal-periods/{id}/
  close-requests`, `GET` of the same path, and `POST /api/v1/accounting/fiscal-period-close-requests/
  {id}/approve|reject|withdraw`, documented in `docs/api/foundation-api.md`. They call the
  services' joining entries and change none of their rules.

## Not covered

- A separate `fiscal_period.close_request` code (decision 4).
- Expiring a stale request. A pending request blocks only the direct close, and the requester or a
  checker can end it.
- Counting pending close requests in close-of-business readiness (ADR 0038's approval counts).
