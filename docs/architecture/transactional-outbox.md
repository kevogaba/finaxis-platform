# Transactional outbox

Work that must follow a committed change, but not hold it up, goes through Namastack's outbox. It
is the only outbox here ([ADR 0008](../adr/0008-transactional-outbox-over-direct-amqp.md)), and it
runs inside the application: no message broker is involved
([ADR 0063](../adr/0063-in-process-outbox-dispatch-and-failure-model.md), which also says where
each kind of work runs).

```text
business transaction:  state + audit + outbox record        all or nothing
                               |
after the commit:      Namastack calls the event's handler   retried until it succeeds
                               |
handler:               queues a JobRunr job                  at most one job per event
                               |
JobRunr worker:        calls Keycloak or the mail server     retried for about three days
```

## The events

Only an event that something consumes is published. Every other fact is in the transition log and
`audit_event`.

| Event | Handler id | What it queues |
| --- | --- | --- |
| `OrganisationActivated` | `lifecycle.bootstrap-administrator` | The first administrator's set-up |
| `KeycloakProvisioningRequested` | `lifecycle.provision-keycloak-user` | The user's Keycloak account |
| `InvitationEmailRequested` | `lifecycle.send-keycloak-invitation` | Keycloak's invitation email |
| `ApplicationInviteRequested` | `lifecycle.send-application-invite` | The organisation-invite email |
| `MembershipActivated` | `lifecycle.welcome-member` | The welcome email |
| `BusinessDateLeft` | `lifecycle.build-daily-balances` | Accounting's balances for the day left behind |
| | the same | One job for each module's `DayLeftTask`, such as the daily interest of savings (#592) |
| `TenantDataKeyRotated` | `data-keys.rekey-tenant` | Moving the tenant's ciphertext to its new key |
| `DividendComputationRequested` | `shares.compute-dividend` | What each share account earns (#559) |
| `DividendApproved` | `shares.post-dividend` | The journals of an approved dividend (#562) |
| `DividendPayoutRequested` | `shares.pay-dividend-out` | Each member's dividend, by their route (#564) |
| `InterestDeclared` | `deposits.compute-interest` | What each BOSA account gets for a year (#593) |
| `InterestApproved` | `deposits.post-interest` | The journals of approved BOSA interest (#593) |
| `InterestPaymentRequested` | `deposits.pay-interest` | Each member's BOSA interest, by their route (#593) |

The lifecycle events are declared in `LifecycleEvents.kt` and handled in `LifecycleOutboxHandlers`;
the data-key event in `TenantDataKeys.kt` and `DataKeyOutboxHandlers`, the dividend events in
`DividendEvents.kt` and `ShareOutboxHandlers`, and the deposit events in `InterestDeclarationEvents.kt` and
`DepositOutboxHandlers`.

## Adding one

1. Declare a class of its own that implements `OutboxEvent`. It carries identifiers only: records
   are kept, so a name or an email address would be a copy nobody maintains. The job reads the
   person when it runs. `LifecycleOutboxHandlersTests` refuses other fields.
2. Publish it inside the transaction that makes the change: a transition's `eventFactories`, or
   `TransitionEventPublisher`. An event that only matters inside the process implements
   `TransitionEvent` instead and is not stored.
3. Handle it in a method marked `@OutboxHandler(id = "<module>.<action>")`. **The id is stored in
   every record: never rename it while records wait.**
4. The handler touches only the database and is safe to run twice. It never calls another service:
   it queues a job under a deterministic id.
5. Register the class and the method for the native image with a subclass of `OutboxHandlerHints`,
   as `LifecycleOutboxHints` is.

## What is guaranteed

- **All or nothing.** The record commits with the change. Publishing outside a transaction fails.
- **At least once.** A process that dies after the handler and before the record is marked complete
  runs the handler again. The job's deterministic id makes the second run a no-op.
- **In order per key**, and no order between keys.
- **One instance at a time.** Namastack assigns each partition of the outbox to one instance and
  moves it when that instance stops.

A handler that fails is retried 5 times, from 2 s up to 5 min apart. The record is then `FAILED`
and stays so until a person acts: see
[background jobs](../operations/background-jobs.md#the-outbox).

## The tables

`outbox_record`, `outbox_partition` and `outbox_instance` belong to Namastack, which creates them in
the schema `platform_runtime`. They are outside Flyway on purpose: a copy of a library's schema
drifts at its next upgrade. `OutboxSchemaAndRetryIntegrationTests` checks the columns we rely on.
A record is `NEW`, `COMPLETED` or `FAILED`.

## Tests

| Test | Proves |
| --- | --- |
| `OutboxTransactionRollbackIntegrationTests` | A failed change leaves no record |
| `OrganisationActivationOutboxIntegrationTests` | A committed one is dispatched |
| `LifecycleOutboxHandlersTests` | A repeated dispatch queues one job; ids, fields and native-image registration |
| `ApplicationInvitePipelineIntegrationTests`, `MembershipActivationPipelineIntegrationTests` | From the change to the email |
| `OutboxMaintenanceIntegrationTests` | Deletion of old records, and the start-up check |
