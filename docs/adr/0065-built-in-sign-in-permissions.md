# ADR 0065: Built-In Sign-In Permissions

## Status

**Accepted, 2026-12-24**, by the owner.

This narrows two rules for three permission codes only: the direct `DENY` override
([authorization model](../security/authorization-model.md), "Effective permissions") and the
tenant-scope role grant that organisation discovery required.

## Context

Signing in to the application takes three permissions:

| Code | Needed to |
| --- | --- |
| `auth.select_organisation` | see an organisation in `GET /auth/organisations` and select it |
| `auth.select_branch` | list the assigned branches and select one |
| `iam.profile.read` | read `GET /auth/me` |

Until now a member held them only through a role. A member with no role, or whose custom role did
not name them, or whose only role was scoped to a branch, was `ACTIVE` and could not sign in: the
organisation was missing from the list, selecting it was a `403`, and so was the profile. Nothing
told an administrator that a role had to name them.

None of the three gives access to tenant data. They let a person reach the point where their other
permissions are evaluated.

## Decision

1. **Every `ACTIVE` membership holds the three codes, tenant-wide, without a role or a grant.** They
   are `BuiltInPermissions.CODES`, applied where access is computed: `EffectivePermissionResolver`
   (every authorisation decision), `UserProfileService` (`permission_scopes`, as `TENANT`) and the
   organisation discovery query, which asks for an `ACTIVE` membership of an `ACTIVE` organisation
   and nothing more.
2. **A direct `DENY` does not remove them.** A person is kept out of an organisation by suspending
   or revoking their membership, which removes everything at once. `DENY` still removes every other
   code.
3. **A membership that is not `ACTIVE` holds nothing**, these three included. The checks on the
   user's status, the organisation's status and the branch assignment are unchanged.
4. **It applies to memberships of the `PLATFORM` organisation too.** Entering the platform context
   gives a member no platform permission.
5. **The catalogue and the seeded roles are unchanged.** The codes stay in the catalogue, in the
   seeded bundles and assignable. Adding them to a role, or removing them from one, has no effect on
   an active member, and neither has a code's status in the catalogue. No migration is needed.

## Alternatives rejected

- **A default "Member" role, assigned to every member.** It needs a migration for existing tenants,
  an assignment on every path that activates a membership, and protection against being removed or
  edited, and it would still fail when any of those is missed.
- **Keeping `DENY` for the three codes.** It would leave two ways to keep a person out, one of which
  (an `ACTIVE` member who cannot sign in) looks like a fault. Nothing in the application writes a
  membership override today.
- **Dropping the three checks.** The routes and `AuthSelectionService` would lose their named
  permission, and a non-active membership would need a new check in each place.

## Consequences

- An active member with no role signs in and sees an empty application. That is the intended
  starting point for a member whose role is assigned later.
- Taking `iam.profile.read` out of a role no longer closes the profile to its holders.
- The effective-permission cache is cleared when an instance starts. While an older instance still
  runs during a deployment it can store a set without the three codes, which the cache's five-minute
  time-to-live bounds.
