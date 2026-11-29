# Room v12 activity storage: source-only draft

<!-- ROOM12_HOST_EVIDENCE_CLOSEOUT_2026_11_29 -->
## Current closeout status

Independent review accepted the synthetic v11-to-v12 migration host evidence:
one exact testcase, zero failures/errors/skips, and one completion marker.
It records preservation of 191 historical values across 17 rows and 15 tables,
empty intent storage, NULL linkage on all three legacy queue rows, one normal
reopen, and zero retained files from the successful case.

Accepted XML SHA-256:
`EB45A42D40FB729128EEA7A32A04361A9F30C90611D796CF111AA34406DBC02A`

The reviewed compatibility harness SHA-256 is:
`985B17C5C33D40BE2B2E321082CD63A29CCBD81F6B215A2BBFF6082E75B5147F`

Execution flags and 17 unchanged scoped inputs remain operator-reported.
The XML does not establish exact source-to-run linkage or production readiness.
The earlier storage report recorded 29 passes; no storage rerun was required.
Earlier failed cases, reports and source backups remain retained.

Host testing for this storage tranche is closed unless final review identifies
a concrete defect. Remaining closeout is documentation and final commit-scope
review. No commit or push is authorized by evidence acceptance alone.

This is synthetic host migration and normal-reopen evidence, not historical
deployment, device, process-death, power-loss or live-server evidence.
Production activity proof/wire preparation, transport and UI enablement remain
separate work. Activity submission and stage transitions remain blocked.
Home automatic restore remains disabled.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

Historical proposal/review wording below is retained for provenance.
The current status above supersedes earlier statements that the initial run
or compatibility correction had not yet executed.

This remains an incomplete verification checkpoint, not execution or enablement approval.
It implements the schema and storage foundation of the
[reviewed specification](android-queue-only-activity-room12-storage-spec.md).
The original scoped source passed independent source review and the operator then
ran the approved host filters. Retained XML records 29 storage passes and one
migration failure in pre-upgrade read-only validation. The following diagnostic-only
harness correction is uncompiled and unexecuted and requires source re-review.
See the [diagnostic addendum](android-room-schema-baselines/v11/activity-migration-fixture.md).
No successful migration or complete verification is claimed. No APK, device,
backend operation or commit is authorized.

## Implemented boundary

- `AppDatabase` declares v12 and registers the additive 11-to-12 migration.
  The existing tables are not rewritten or backfilled. The new link is nullable,
  its unique index permits legacy NULLs, and the new intent table has no foreign
  keys, defaults, cascades or deletion API.
- The internal store copies mutable wire buffers and batch containers. It
  checks the captured coordinator/state/epoch around each Room transaction.
  Insert, selection, whole-batch reservation and paired settlement require a
  supplied proof verifier. Every reservation and settlement compares both full
  snapshots and requires one affected row per partner. An exact repeated insert
  preserves current disposition and claim rather than rearming work.
- The settlement storage boundary requires explicit correlated details. Duplicate,
  foreign, contradictory or mismatched details conservatively hold the whole
  claimed batch. Valid omissions become uncertain. All terminal/held outcomes
  retain reservation and claim. This is not the network response parser: checking
  the relationship between raw accepted IDs, rejected/conflicted arrays and
  `accepted_details` remains a separate transport integration obligation.
- Generic queue operations exclude a non-NULL link, activity type (trimmed,
  case-insensitive), or any retained intent with the same event ID. The last
  lookup has no owner/disposition filter. Generic enqueue checks this before its
  collision/no-op path. Raw insertion primitives remain infrastructure-only;
  production producers must use the guarded store or generic enqueue wrapper.
- Startup queue recovery invokes the activity quarantine callback before generic
  recovery/repair/selection. Departure and invalidation include activity holds in
  their Room transaction without adopting a replacement login. Summaries count
  exact-owner intent orphans once and do not expose global proof. Activity-linked
  attention rows offer no generic discard action; DAO guards remain authoritative
  for malformed rows whose retained-intent identity is not visible in UI state.

## Source coverage and deliberately unproven boundaries

1. No production activity proof verifier, producer, activity-only wire transport
   or raw response parser is installed. The test verifier recognizes only closed
   synthetic fixtures and proves no cross-language digest parity. Without an
   installed verifier, production quarantine treats retained activity proof as
   unverifiable and uses integrity holds, never automatic retransmission.
2. `QueuedActivityStorageRoomHostTest` now authors 29 cases, including bounded
   matrices for all nineteen selected queue columns and all sixteen intent
   columns, every generic write path and protected identity form, generic read
   exclusion and positive controls, all acceptance-field mismatches expressible
   at the typed storage boundary, competing/foreign outcomes, retry limits,
   duplicate batches and reused claims, owner/tenant/epoch/logout changes, orphan
   and malformed states, immutable repeat retention, ignored/failed inserts,
   whole-batch rollback, post-rollback hold failure, and foreground/scheduled/manual
   recovery ordering with generated Room and a fake API that must receive no call.
   Retained XML for the first attempt records 29 passes; this does not validate
   the new diagnostic code or establish exact source-to-run linkage. Raw HTTP/JSON response parsing, duplicate
   rejected IDs before map construction, and backend digest parity are outside
   this storage-only boundary; no production caller is wired to bypass that gate.
3. `V11ToV12ActivityMigrationHostTest` now authors one separately gated migration
   case. The [fixture specification](android-room-schema-baselines/v11/activity-migration-fixture.md)
   defines direct pinned-v11 construction, independent typed expectations for all
   fifteen historical tables, actual upgrade/generated validation, every retained
   field, NULL legacy links, an empty intent table, fresh-v12 parity and a normal
   reopen before application auth/recovery writes. The source expects 17 rows and
   191 stored values. The first attempt failed while validating its constructed
   fixture read-only, before the Room upgrade; that case remains retained.
   No successful migration result is claimed.
4. Settlement mismatch rolls back, then attempts scoped quarantine under the
   original still-current lease. If that lease is stale or quarantine fails,
   the original durable reservations still prevent retransmission. The primary
   rejection remains primary with a sanitized secondary hold-failure category;
   rejection is never successful settlement. This behavior now has fault-injection
   regression source, not execution evidence.

Historical version-bound v10/v11 tests require their pinned generated code for
historical reruns. Do not run them against current v12 merely by using a broad
class filter. Their accepted evidence is not retroactively evidence for v12.

## Independent review boundary

Review the complete scoped source in the
[review handoff](android-queue-only-activity-room12-review-handoff.md), not as a
build/run request. Inspect the schema, generic exclusion coverage, coordinator
callback/transaction ordering, private proof-verification seam, full-snapshot
updates and both host-test classes. Test completion and generated mappings remain
unverified until a later separately authorized run. All execution and Git commands
remain operator-run. The full queue-only activity integration is not complete.

Activity submission and stage transitions remain blocked. Home automatic restore
remains disabled. Parked programmes and retained artifacts are untouched.
`PRODUCTION_RECOVERY_LIVE_NOT_APPROVED` remains closed.
