# Queue-only activity Room 11→12 storage specification

Documentation only; proposed for independent review. Authority:
[accepted integration proposal](android-queue-only-activity-integration-proposal.md)
at Android commit `61bc8fd`. Backend authority remains
`ee522f68ce68fa18d88b729accda73160ab24c48`, not a deployment claim.
No Kotlin, migration, DAO, executable digest or test is implemented here.
Activity submission and stage transitions remain blocked.

## 1. Current source and scope

Paths below are relative to `app/src/main/java/com/agrios/app/`.

| Current source | Relevant behavior and required integration point |
| --- | --- |
| `core/database/AppDatabase.kt:40`, `:67`, `:141` | Version 11, three self-profile cache tables, registered migration chain. Add only the v12 storage described below; do not change cache semantics. |
| `data/local/entity/SyncQueueEntity.kt:14` | Globally keyed event with immutable owner/content, reservation Boolean and nullable claim. Add nullable intent linkage only. |
| `data/local/dao/SyncQueueDao.kt:44`, `:65`, `:78` | Existing enqueue, whole-batch reservation and conditional settlement. Generic enqueue/claims must explicitly exclude activities. |
| `data/local/dao/SyncQueueDao.kt:99`, `:113`, `:176`, `:188`, `:199`, `:216`, `:224`, `:227` | Selection, deletion, cleanup, test rearming and payload/entity repair currently lack paired-activity rules. Reservation alone does not protect an unsent immutable activity. |
| `core/sync/SyncManager.kt:103`, `:125`, `:168`, `:191`, `:208`, `:341` | Generic selection, Gson event construction, claims, settlement and failed-item repair need an activity-only path; legacy accepted strings must not settle activities. |
| `core/sync/QueueSingleFlight.kt:18`, `core/sync/DepartingQueueHold.kt:8` | Once-per-process recovery and captured departing-owner hold. Extend to paired activity state without releasing claims. |
| `core/sync/SyncWorker.kt:57`, `:122`, `:133` | Save-trigger context, queue processing and WorkManager retry. A wake-up is not retransmission permission. |

Current generated v11 schema export is not a reviewed baseline yet. Before
implementing the bump, pin/export/review v11 and its exact source commit.
Existing v10→v11 evidence stays version-specific. Current-schema tests may
advance deliberately; historical harnesses must not silently target v12.

## 2. Exact proposed migration DDL

The following fenced SQL is a specification, not an executable migration.
Execute it only in the future registered Room 11→12 migration transaction.
All omitted defaults mean **no SQL default**. No backfill, table rewrite,
trigger, cascaded action or source/queue deletion is permitted.

```sql
ALTER TABLE sync_queue ADD COLUMN activity_intent_id TEXT;
CREATE UNIQUE INDEX index_sync_queue_activity_intent_id
ON sync_queue(activity_intent_id);

CREATE TABLE queued_activity_intents (
    activity_id TEXT NOT NULL,
    event_id TEXT NOT NULL,
    tenant_id TEXT NOT NULL,
    user_id TEXT NOT NULL,
    farmer_id TEXT NOT NULL,
    crop_cycle_id TEXT NOT NULL,
    requested_stage_id TEXT,
    requested_stage_code TEXT,
    intent_version TEXT NOT NULL,
    canonical_intent_text TEXT NOT NULL,
    intent_sha256 TEXT NOT NULL,
    event_wire_utf8 BLOB NOT NULL,
    disposition TEXT NOT NULL,
    dispatch_claim_id TEXT,
    diagnostic_code TEXT,
    accepted_outcome TEXT,
    PRIMARY KEY(activity_id)
);
CREATE UNIQUE INDEX index_queued_activity_intents_event_id
ON queued_activity_intents(event_id);
CREATE INDEX index_queued_activity_intents_tenant_id_user_id_disposition
ON queued_activity_intents(tenant_id, user_id, disposition);
```

SQLite's nullable unique index permits all historical queue linkage values
to stay NULL. It permits at most one non-null queue link per intent ID.
Activity IDs and event IDs are each globally unique in the intent table;
collisions with another owner reject without exposing that row.

There are intentionally **no cross-table foreign keys**: a non-null link
must not block retaining a corrupt/orphan row or encourage reconstructing
its missing partner. SQL does not prove pairing, owner equality, UUID/hash
syntax, disposition vocabulary, wire/text equality or authorized transitions.
Those are mandatory transactional checks below, not claimed schema guarantees.
No `REPLACE`, update-upsert, raw public insert or delete API for intents.
The new table is the local activity intent, not a second editable business
record. Canonical text and frozen wire contain its full submitted content.

Only `disposition`, `dispatch_claim_id`, `diagnostic_code` and
`accepted_outcome` may change after insert. The queue's content and link
never change for an activity. No JWT, device key, role, OTP or runtime
coordinator/epoch is persisted in either new storage field or diagnostic.

## 3. Pair and proof predicates

Define ACTIVITY(q) as
`q.activity_intent_id IS NOT NULL OR lower(trim(q.entity_type)) IN
('crop_activity','cropactivity') OR EXISTS (SELECT 1 FROM
queued_activity_intents i WHERE i.event_id = q.event_id)`.
The retained-intent lookup deliberately has no owner or disposition filter:
an intent reserves its event identity even if the queue link/type is
missing or corrupt, or only the intent survives. This deliberately
quarantines legacy aliases, linked rows and retained-intent collisions;
it is not authority to emit aliases or reconstruct a missing pair.
A mismatch is private integrity evidence only, never information returned
to another owner.

Generic enqueue must check the incoming event ID against retained intent
event IDs inside its insertion transaction, before inserting or treating a
queue collision as an idempotent no-op. Any match rejects with a fixed
sanitized category regardless of incoming owner/type/link. Generic selection,
mutation, reservation, settlement, repair and deletion all require
NOT ACTIVITY(q), in addition to their existing predicates, and recheck it
inside their write transaction. Generic non-activity behavior otherwise
stays unchanged. A prior snapshot without linkage does not bypass the
current retained-intent check.

Define OWNER(t,u) as exact nonblank retained tenant/user plus an
`auth_state` row with `id=1`, `is_authenticated=1`,
`reauth_required=0`, nonblank JWT, and exact tenant/user equality.
The coordinator must own this database and validate the exact captured
state and epoch immediately around each short Room write transaction;
SQL OWNER alone is not exact-session authorization. Never lock auth across HTTP.

PAIR(q,i) requires:

- `q.activity_intent_id=i.activity_id=q.entity_id`;
  `q.event_id=i.event_id`; queue owner equals intent owner;
- queue type exactly `crop_activity`, operation exactly `CREATE`,
  version exactly 1, and all identities validated canonical UUIDs;
- exact equality of parsed farmer/cycle/requested-stage context in immutable
  wire and canonical text to the separately stored context columns;
- wire matches the retained queue payload/dependency/version/metadata
  representation, preserving original absence/null and dependency ordering;
  the activity-only transport sends the retained wire, not a Gson rebuild;
- independently recomputed local canonical intent/version/hash matches all
  stored proof. A server response cannot repair missing proof.

The queue schema has no metadata column: this producer's metadata is exactly
the frozen wire's empty object, never supplied later by the dispatcher.
Payload and dependency text spellings are frozen at preparation; compare
exact retained text as well as the decoded wire relationships.
Use null-safe `IS :expected` for nullable columns and byte-for-byte
BLOB equality for wire. No normalization during collision or settlement.

SNAPSHOT means every queue column (including timestamps, retry/error/history,
owner, reservation, claim and linkage) and every intent column from selection,
not just business fields. Within a Room transaction, load by exact IDs and
owner, compare full typed snapshots, then issue the conditional UPDATE.
Full snapshot comparison is an application/transactional guarantee; it is
not implied by an UPDATE that checks only status and claim.

## 4. Conditional DAO operations

Use one internal `QueuedActivityStore` as the production mutation boundary.
Its DAO primitives stay internal; no public queue producer may call them.
Each method uses `db.withTransaction` and a fresh exact-lease check except
conservative startup/integrity holds, which require no active account.

### Insert

Require OWNER and validated immutable proof. Insert the intent as PENDING,
claim/diagnostic/outcome NULL and queue as PENDING, reserved=0, claim=NULL,
retry_count=0 with the matching non-null linkage. Use plain aborting inserts:
one inserted row each or rollback. Inspect collisions first in the transaction:
an existing exact pair with identical immutable proof is an idempotent local
no-op, preserving its current state, history and claim; do not revive it.
One partner only, changed owner/content or conflicting global IDs rejects,
with fixed diagnostics and zero inserted rows. Collision inspection across
owners stays private and cannot return foreign content to the caller.

### Select and reserve whole batch

Activity-only selection joins both partners on exact linkage and event ID,
requires OWNER, PAIR, intent=PENDING, queue=PENDING, reserved=0,
both claims NULL, retry_count<max_retries, and next_retry_after NULL or
<=now. Order by existing priority then created_at and event ID. Proof
verification and full snapshot matching repeat inside reservation.

Reserve under the selected initiating lease. For each member:
queue UPDATE predicates are exact event/link/tenant/user, pending/unreserved,
NULL claim, retry eligibility and OWNER. Set SYNCING, reserved=1, fresh
batch claim. Intent UPDATE predicates are exact activity/event/owner,
PENDING and NULL claim; set IN_FLIGHT and the same claim. Require exactly
1 affected row per partner, after full snapshot checks. Any 0 or >1
count or proof mismatch throws and rolls back every earlier reservation.
No transport is admitted until the complete transaction commits.

### Validate response and settle pair

Validate the entire activity response against the original batch before
settlement; obey the accepted proposal's whole-response gate. For each
accepted event require exact IDs, type, version/digest and supported outcome;
failed/conflict events need unique matching event IDs and no competing
outcome. Missing events are uncertain, not rejected.

In one exact-lease Room transaction, require PAIR, full claimed snapshots,
queue SYNCING/reserved=1/claim=:batchClaim, intent IN_FLIGHT with the
same claim, and OWNER. Each queue UPDATE and intent UPDATE must affect
exactly 1 row. Acceptance sets queue SYNCED and intent SYNCED with
accepted_outcome COMMITTED or EXACT_REPLAY. Rejection sets queue FAILED /
intent REJECTED_HELD; conflict sets CONFLICTED / CONFLICT_HELD.
Omission sets queue SYNCING / intent UNCERTAIN_HELD. Keep reservation and
claims in every case. Store only fixed diagnostic codes; never raw payloads
or exceptions in errors. If any partner/snapshot/row count disagrees,
rollback all settlements and conservatively hold the still-in-flight batch.
Do not attach a second attempt to the same claim.

### Holds, recovery and orphan quarantine

Startup runs under the queue's single-flight boundary **before selection**.
With no active-auth lookup, inspect retained activity/linkage rows and intents.
For a matching IN_FLIGHT pair, condition on exact IDs/owner/claim/snapshot,
set intent UNCERTAIN_HELD and keep queue SYNCING/reserved=1. Require 1 row
per intended update (including a queue update when it already has those values).
For consistent already-held or SYNCED pairs, verify and leave unchanged.
Never modify another operation because its owner happens to be logged in.

For inconsistent or missing partners, write INTEGRITY_HELD on every
identifiable intent and set reserved=1 plus a fixed integrity diagnostic
on every identifiable non-SYNCED queue partner. Preserve its existing status,
claim, content and IDs, even if an existing claim is NULL. Do not invent a
partner, owner or claim. A SYNCED queue remains SYNCED/reserved unchanged,
but receives a fixed integrity diagnostic and is excluded by ACTIVITY from
legacy cleanup; the readable intent becomes INTEGRITY_HELD.
Condition each update on the exact scanned snapshot, with no current-owner
substitution; any changed row aborts this quarantine transaction and stops
selection until a fresh integrity pass can complete. This is conservative
integrity maintenance, not replacement-account inspection or settlement.
Missing rows yield an expected absent lookup, never an UPDATE of a different
row. Unknown owners remain invisible to normal attention observers.

Legacy activity queue rows with NULL link are reserved and labelled by this
pass; no intent is backfilled. Queue-only orphans stay reserved. Intent-only
orphans become INTEGRITY_HELD. No orphan is a producer or dependency success.

## 5. Complete transition vocabulary

| From | To | Sole authority |
| --- | --- | --- |
| Absent | PENDING | Atomic local pair insert under captured lease |
| PENDING | IN_FLIGHT | Atomic whole-batch reserve under initiating lease |
| IN_FLIGHT | SYNCED | Fully correlated acceptance plus conditional paired settlement |
| IN_FLIGHT | REJECTED_HELD / CONFLICT_HELD | Exact correlated explicit outcome |
| IN_FLIGHT | UNCERTAIN_HELD | Transport/parse/correlation uncertainty, missing result, session loss or restart |
| Any readable disposition | INTEGRITY_HELD | Missing/mismatched proof or partner under conservative integrity pass |
| Same disposition | Same disposition | Verified no-op, never resetting evidence or claim |

No other transition exists in this slice. In particular, no held state can
return to PENDING or IN_FLIGHT, and no late response can release a hold.
A session loss after possible dispatch triggers a captured-owner conservative
hold, not settlement. A session loss before reservation commits rolls back
the attempted reservation and performs no transmission. A successful
reservation followed by proven no network admission is still conservatively
held; this slice does not attempt to prove non-dispatch or grant retry.

## 6. Integration inventory and preserved behavior

- Split generic and activity selection/claim/settlement in SyncQueueDao and
  SyncManager. Generic getPendingBatch must exclude ACTIVITY rows even if
  malformed, unreserved or ownerless. Activity dispatch uses frozen wire
  with the same AuthInterceptor lease path and activity-only batch transport.
- Exclude ACTIVITY from deleteOwnedUnreserved, deleteByEventId,
  deleteDynamicSyncTestRows, cleanupSynced, resetSyncedItemForUncertainRetry,
  makePendingRetryReadyNow, resetFailedItem, updatePayload, updateEntityId,
  markFailed and generic claim/settle methods. Generic enqueue rejects
  ACTIVITY; raw insertRetained becomes internal test/transaction infrastructure
  and must not supply an alternate producer. All affected-row callers remain
  truthful on zero; held activity deletion/retry actions are disabled.
- Generic repair and stage-entity normalization skip activities. ProfileSyncRepair
  remains a no-op. Generic dependency reads may expose to the same owner a
  verified SYNCED pair only as committed; no orphan or uncertain activity
  can satisfy a parent dependency. Do not loosen other dependency rules.
- Departure/invalidation performs paired holds using the captured departing
  owner before auth invalidation. Preserve existing non-activity hold behavior.
- Owner summaries/attention distinguish activity PENDING, SYNCED and retained
  held dispositions using left joins so missing partners cannot yield “All
  synced.” No global/foreign-owner totals or proof disclosure. Intent-only
  owner-scoped holds must contribute too, without double counting pairs.
- Immediate save scheduling remains initiating-context bound and post-commit;
  manual follow-up retains its initiating lease; periodic work is current-account
  driven. Result.retry can wake a worker, but neither selector admits a reserved,
  held or malformed activity. Do not add auto-reconciliation or replacement IDs.

## 7. Migration and regression evidence required

First pin the current v11 schema and source independently, then implement a
direct synthetic v11 constructor with independent typed expectations and
disposable-path safeguards. Include every old table, nullable/text/numeric
edge cases, ownerless queue work, a reserved NULL-claim hold, and a claimed
SYNCING row. Before upgrade snapshot every historical column of all 15
entity tables. Require an existing file and exact 11→12 callback through
generated Room validation. Immediately compare all old columns/rows before
auth/recovery/intent writes; new linkage must be NULL for every old queue
row and the intent table empty. Compare fresh-v12 schema, indexes, defaults
and keys; close and reopen normally with no second upgrade. This migration
does not itself quarantine or claim historical activity records.

Generated-DAO transaction regressions must cover:

1. Same-owner exact duplicate insert with no state reset; changed content,
   global activity/event collision and different owner produce zero new rows.
2. Second partner insertion failure rolls back the first; second batch
   reservation failure rolls back all preceding pairs.
3. Wrong owner, lease epoch, queue/intent claim, linkage, wire, digest, context
   or any selected history field prevents transport/settlement.
4. A second paired settlement update failure rolls back all earlier outcomes.
   Reordered responses map correctly; omitted rows become uncertain atomically.
5. Missing, duplicate, foreign or contradictory accepted_details holds the
   whole batch. Legacy accepted strings never settle activities.
6. Queue-only/intent-only/mismatched/ownerless legacy rows remain retained
   and non-dispatchable across restart; no proof or claim is manufactured.
   An intent-only orphan followed by generic enqueue of its event ID must
   reject with zero queue inserts and unchanged intent proof, including a
   different incoming owner. A malformed queue partner with null link and
   non-activity type but a retained intent event ID must be excluded from
   generic selection, mutations, reservation, settlement, repair and
   deletion. Assert unchanged full snapshots and positive unaffected
   non-activity controls.
7. Every generic deletion/repair/reset/selection path affects zero activity
   rows even when PENDING/unreserved; non-activity positive controls retain
   their existing behavior and row-count results.
8. Same-owner reauthentication, replacement-owner departure, process reopen
   and all wake-up paths cannot retransmit or release a hold.

## 8. Future implementation files

No files below are authorized to change yet. Exact new filenames are proposed:

- `core/database/AppDatabase.kt`: version/registration and MIGRATION_11_12.
- `data/local/entity/SyncQueueEntity.kt`: nullable linkage.
- New `data/local/entity/QueuedActivityIntentEntity.kt`:
  the specified immutable proof and disposition columns.
- New `data/local/dao/QueuedActivityIntentDao.kt` and
  `data/repository/QueuedActivityStore.kt`: internal primitives and
  paired transactions; no network in a transaction.
- `data/local/dao/SyncQueueDao.kt`, `core/sync/QueueClaim.kt`,
  `core/sync/SyncManager.kt`, `core/sync/DepartingQueueHold.kt`,
  `core/sync/QueueSingleFlight.kt`: activity exclusion, paired integration,
  conservative recovery and claim outcomes.
- `core/sync/SyncWorker.kt` and `data/remote/dto/OperationDtos.kt`:
  no retransmission on wake-up and presence-aware acceptance detail model.
- New activity-specific preparation/wire files under `core/sync/` and an
  activity-only transport declaration under `data/remote/api/`: separately
  reviewed digest/wire implementation, not general canonicalization.
- `ui/home/HomeScreen.kt`, `core/sync/OwnershipContainment.kt` and relevant
  held-status helpers: truthful owner-only accounting and blocked actions.
  `ui/dynamicform/DynamicFormScreen.kt` stays blocked until later enablement.
- New `app/src/ownershipRoomHost/.../QueuedActivityMigrationHostTest.kt`
  and `QueuedActivityStoreRoomHostTest.kt`, plus focused manager/worker
  regressions under `app/src/test/`. Historical test targets and schema
  export destinations require explicit versioning updates, not silent relabeling.

Build, test execution, database creation, migration execution, backend/device
access, commit and push require separate authority for this specification.
`PRODUCTION_RECOVERY_LIVE_NOT_APPROVED` remains closed.
