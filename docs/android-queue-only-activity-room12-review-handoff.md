# Room v12 storage: complete scoped source-review submission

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

Status: incomplete verification checkpoint. The original seventeen-file scope
passed independent source review and the operator subsequently ran the approved
host filters: retained XML records 29 storage passes and one migration failure
during read-only fixture validation, before the Room upgrade. A diagnostic-only
correction now awaits source re-review; no rerun or commit is approved.
The original scope and review checklist below remain as the historical handoff.

The diagnostic correction is confined to `V11ToV12ActivityMigrationHostTest.kt`
and these three notes: this handoff, the source checkpoint and the
[fixture/diagnostic addendum](android-room-schema-baselines/v11/activity-migration-fixture.md).
Review the closed categories and table/ordinal suffixes, unchanged original
comparisons, and unchanged first-failure/close-failure handling. No production
source, fixture input, expected literal or pin changed in this correction.

Review base: `a593e4ce7292dc97df7116d7222822983da50b55`. The checkout contains
unrelated tracked modifications and untracked work. Do not review or stage the
entire checkout as this patch. Nothing here claims a clean worktree or historical
authorship for unrelated files.

## Exact scope

Six tracked-file diffs against the review base:

```text
app/src/main/java/com/agrios/app/core/auth/SessionExpiryCoordinator.kt
app/src/main/java/com/agrios/app/core/database/AppDatabase.kt
app/src/main/java/com/agrios/app/core/sync/OwnershipContainment.kt
app/src/main/java/com/agrios/app/core/sync/SyncManager.kt
app/src/main/java/com/agrios/app/data/local/dao/SyncQueueDao.kt
app/src/main/java/com/agrios/app/data/local/entity/SyncQueueEntity.kt
```

Eleven new files, whose entire contents are part of this submission:

```text
app/src/main/java/com/agrios/app/data/local/dao/QueuedActivityIntentDao.kt
app/src/main/java/com/agrios/app/data/local/entity/QueuedActivityIntentEntity.kt
app/src/main/java/com/agrios/app/data/repository/QueuedActivityStore.kt
app/src/main/java/com/agrios/app/data/repository/QuarantineQueuedActivities.kt
app/src/ownershipRoomHost/java/com/agrios/app/core/sync/QueuedActivityStorageRoomHostTest.kt
app/src/ownershipRoomHost/java/com/agrios/app/core/sync/V11ActivityMigrationExpected.kt
app/src/ownershipRoomHost/java/com/agrios/app/core/sync/V11ToV12ActivityMigrationHostTest.kt
docs/android-room-schema-baselines/v11/activity-migration-cache-rows.json
docs/android-room-schema-baselines/v11/activity-migration-fixture.md
docs/android-queue-only-activity-room12-source-draft.md
docs/android-queue-only-activity-room12-review-handoff.md
```

A normal `git diff` omits untracked files. Review all eleven new files directly,
or include each as an addition with read-only `git diff --no-index` against
`/dev/null` in WSL. Exit code 1 from such a diff means differences, not permission
to stage anything. Do not use `git add` just to make the additions visible.
No changes to `app/build.gradle.kts` belong to this scoped submission.

## Review authority and immutable inputs

Use the accepted
[storage specification](android-queue-only-activity-room12-storage-spec.md) and
[integration proposal](android-queue-only-activity-integration-proposal.md).
The [source checkpoint](android-queue-only-activity-room12-source-draft.md) separates
implemented storage from the unwired production proof/transport/response gates.
The [fixture specification](android-room-schema-baselines/v11/activity-migration-fixture.md)
records construction rules, literal sources, independent expectations and pins.

Read-only dependencies outside this diff include the pinned v11 `11.json`, the
previously reviewed v10 recipe, and `V10FixtureExpected.kt`. None was modified.
The v11 schema remains SHA-256
`03FFC003B041992B61E09569364BAFB66006FA63F1EDD5E774BF7CF7D268CC7B`.
The new cache-row insert input is SHA-256
`22DBA2BFBB66C404E98307803C2874A701F8EE05565A52CB38DDAA01F61F99D7`.

## Focused checks requested

1. Compare additive DDL, entity fields, nullable legacy linkage and indexes with
   the accepted spec. Confirm no backfill, delete, cascading FK or reconstructed
   proof. Schema constraints and application/transaction checks are distinct.
2. Inspect exact lease/owner guards, defensive copies, independent proof-verifier
   requirement, global collision handling, insert result/affected-row checks,
   full-snapshot reservation and settlement, and rollback of any incomplete pair.
   Verify all dispositions preserve claims/reservations and never auto-rearm.
3. Inspect scoped post-rollback quarantine and its primary/secondary diagnostic
   behavior. Check coordinator callback ordering, startup/departure/invalidation
   transactions and foreground, scheduled and manual drains. A missing production
   proof verifier must fail closed; it must not trust opaque canonical text.
4. Check every generic enqueue/selection/read/mutation/repair/settlement/deletion
   predicate for all three activity identity forms, including a retained intent
   with a different owner or disposition and a corrupted type/link. The retained
   identity check must not adopt ownership or expose proof. Check owner summaries,
   malformed-link accounting, credential absence and existing UI action guards.
5. Review all 29 authored storage cases and their bounded internal matrices, not
   just testcase counts. Inspect synthetic-only proof recognition, raw fault
   injection, unfiltered typed/byte snapshots, non-activity positive controls,
   all selected-column mismatches, late failures, response-field/outcome failures,
   stale sessions, private owner counts and zero fake-API calls in drain tests.
6. Review the one authored migration testcase: pinned direct v11 construction,
   closed SQL/placeholder expansion, independent expectations, all 191 values,
   15 historical tables/17 rows, ownerless/reserved/claimed queue histories,
   version/Room metadata, exact transactional upgrade, generated validation,
   immediate preservation before application writes, NULL links, empty intent
   table, fresh-v12 structured parity and a no-upgrade normal reopen.
7. Check fresh canonical paths, exact sidecars/lock allowlist, existing-file-only
   direct opens, no helper deletion or fallback, sticky callback rejection, the
   helper's internal reopen sequence, confirmed closure, failure retention and
   truthful partial-cleanup reporting. Earlier cases must stay untouched.

At the original source handoff these were 30 authored tests, zero executed tests.
The later first-attempt status is recorded above; it does not validate this new
diagnostic correction. Source consistency and static formatting cannot prove
compilation, generated Room mapping, native TEXT binding, migration correctness
or cleanup. Review findings must not be described as execution approval.

Raw network response parsing (including duplicate IDs before collection/map
construction), cross-language wire/digest parity, actual activity transport and UI
enablement remain separate. This store has no production caller or default proof
verifier. Do not expand this review into those implementations or restart parked
WorkManager, identitycap/native or sync-corpus programmes.

## Requested reviewer result

Author-side static checks: all seventeen scoped files decoded as strict UTF-8,
were LF-only with final LF and no BOM, controls or trailing whitespace; scoped
`git diff --check` passed. Ten relative documentation links resolved. A bounded
private-key/JWT/bearer scan found zero matches. A separate static string comparison
matched the constructor's templates to all fifteen pinned v11 table statements and
twenty-two indexes, without executing SQL. Both retained input pins and the new
cache-row hash matched. These checks are not compilation or runtime evidence.

Return findings by severity with exact source references and whether this scoped
source is ready to request separate guarded host execution approval. Do not edit
files, run builds/tests/SQL, open retained databases/artifacts, access a device or
backend, call APIs, stage, commit or push. Do not rerun accepted claim cases.

Activity submission and stage transitions remain blocked. Home automatic restore
remains disabled. `PRODUCTION_RECOVERY_LIVE_NOT_APPROVED` remains closed.
