# ADR 0066: A Tenant Switch For Every Maker-Checker Decision

## Status

Accepted and implemented as a foundation (part of #550). Owner decisions of 2026-12-25 and
2026-12-26. Numbered 0065 until another ADR 0065 reached `main`.

Date: 2026-12-25

Builds on [ADR 0032](0032-per-tenant-maker-checker-switches.md), which wired the first two
switches.

## Context

Many decisions need two people. A tenant with few staff must be able to say, decision by decision,
whether it keeps that rule. ADR 0032 gave two flows a switch and ADR 0048 gave period close one;
every other second-person rule is unconditional, and each new flow decided for itself.

## Decision

1. **Every maker-checker decision is governed by its own tenant setting.** One switch per
   decision, never shared. This is a standing rule for all new work. A second-person rule without a
   switch needs an ADR saying why.
2. **On by default.** A decision needs a second person unless the tenant stores the literal
   `false`. Unset, `true` and any other value mean required.
3. **Off means self-approval, not a shorter flow.** The steps, states and permissions are
   unchanged. The proposer may approve their own request only if they also hold the approve
   permission, and that act is audited `HIGH` as a self-approval (ADR 0032's meaning). A table of
   a switched flow therefore has no `CHECK (decided_by <> requested_by)`: the service enforces the
   rule. A decision a tenant may not relax (a platform act) keeps its `CHECK`.
4. **Turning a switch off needs two people.** A holder of `maker_checker_switch.disable` requests
   it and a second holder approves or rejects; only the requester withdraws. Both must hold the
   permission when the switch goes off. This control has no switch and is always on. The tenant
   administrator roles hold the permission by default (V23's rule), with the platform super
   administrator; no other seeded bundle does.
5. **Turning a switch on is immediate**, through the ordinary tenant settings routes
   (`settings.update`): storing `true` or deleting the setting. No ordinary write moves a switch
   from on to off (`lifecycle.maker_checker_switch_needs_approval`): not `PUT` `false`, and not
   the deletion of a stored `true` of a switch that is off by default. A tenant draft cannot name
   a declared switch, and cannot store a value that turns a catalogue one off.
6. **Serialised with the acts it governs.** A change takes the organisation row
   `FOR NO KEY UPDATE`; a deciding act takes it `FOR SHARE` and reads the setting row `FOR SHARE`.
   A change waits for an act that has read the switch, and an act under an older `SERIALIZABLE`
   snapshot fails and retries instead of using a `false` that has since been withdrawn.
7. **Records.** Each act on a request writes one `HIGH` audit row, a refused self-decision a
   `DENIED` one; the approval also writes the settings audit row and the configuration change, with
   the approver (ADR 0060 D9). `maker_checker_switch_request` (`V92`) keeps who asked and why.

## How a flow adds its switch

1. Declare a bean in the flow's own module (add `common::maker-checker` to its
   `allowedDependencies`):

   ```kotlin
   @Component
   class MemberExitSwitch : MakerCheckerSwitch(
       key = "require_maker_checker_for_member_exit",
       label = "Require a second person to approve a member exit",
       description = "When on, the person who recorded an exit cannot approve it.",
   )
   ```

   That alone adds the setting to the catalogue (group `Approvals`, default `true`), the request
   routes and the refusal of a direct `false`.
2. In the deciding act, inside its write transaction, only when the actor is the proposer:

   ```kotlin
   val selfApproval = actor == request.proposedBy
   if (selfApproval && switches.requiresSecondPerson(organisationId, exitSwitch)) refuse()
   // ... and audit HIGH with selfApproved = true when selfApproval
   ```

3. Add the setting to `docs/operations/tenant-settings.md`, and update the tests that count the
   tenant settings.

## Consequences

- The three older switches follow this rule (#550). Period close keeps its opposite default: it
  is on only for a stored `true`, because it adds a control. A `false` stored for user invitations
  or branch creation before the move was never approved by a second person, so `V109` retired it
  (owner decision): the control is on again until two people turn it off. #550 moves E2's merged
  flows onto switches.
- The share reversal's switch ([ADR 0064](0064-member-share-capital-and-dividends.md) S19) is a
  declared switch like any other (owner decision of 2026-12-26). It was an ordinary setting, off by
  default; `V112` retired a stored `false` as `V109` did.
- Approvals made in the platform organisation have no tenant and are unchanged.
- A choice about evidence, such as whether an exit needs a signed letter, is not a maker-checker.
- **Limit.** Two holders means two accounts. An administrator who can create and authorise a second
  account can act as both.
