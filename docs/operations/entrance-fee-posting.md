# Entrance fee posting

A member whose by-laws charge an entrance fee is posted a journal in the same transaction that
admits them (#544, [ADR 0062](../adr/0062-member-register-kyc-and-lifecycle.md)). Nothing is
seeded: each tenant sets up the posting once. A tenant whose fee is zero needs none of it.

## Set up

1. A fiscal year with an open period for the business date.
2. Two postable accounts in the functional currency: where the money is held (an asset or
   liability) and the fee income.
3. A posting rule for event `MEMBER_ENTRANCE_FEE` with one fact, `ENTRANCE_FEE`: a debit and a
   credit leg of 100 percent each, submitted and approved by a second person.
4. The legs name either fixed accounts, or the roles `SETTLEMENT` (debit) and `FEES` (credit).
5. With roles: an approved account mapping set that maps both, and its id in the tenant setting
   `member_fee_mapping_set_id` ([tenant settings](tenant-settings.md)).

## Admitting

The officer selects the member's home branch first, and needs `member.approve` there. The proof of
payment holds the payment reference. `GET /api/v1/members/{member_id}/admission-fee` shows the
amount and what the member register would refuse.

A reference already used by another member only warns. The count includes withdrawn and rejected
applications, so a person captured again with the same payment also raises it.

| Refusal | What to do |
|---|---|
| `member.admission_branch_not_selected` | Select the member's home branch |
| `member.payment_reference_missing` | The application's proof of payment has no reference; withdraw and capture again |
| `member.admission_fee_currency` | The by-laws' fee is in another currency than the books |
| `accounting.*` | Fix the rule, the mapping set, the accounts or the period, then admit again |
| `accounting.posting_retries_exhausted` | Admit again |

A refusal admits nobody and uses no member number.

## When payments come through receipts

Once the tenant turned `payments_through_receipts` on ([tenant settings](tenant-settings.md)), the
application needs no proof of payment. A teller records the applicant's money as a receipt and it is
held for them. Admission takes the fee from it, then pays the shares and whatever else the member
owes from what is left. The rule's debit leg must be the receipts clearing account.

| Refusal | What to do |
|---|---|
| `member.admission_fee_not_held` | Less than the fee is held for the applicant; record the rest |
| `member.admission_fee_not_cleared` | The rule does not debit the receipts clearing account; fix it |

## Correcting

An accountant reverses a wrong fee journal with `journal.reverse`. The member register does not
reverse or refund, and the member stays admitted. The journal's source id is the member id.
