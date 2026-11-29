# Proposed synthetic v11 fixture for the Room 11-to-12 test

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

The first operator attempt and its retained failure are recorded below. The
current legacy-metadata compatibility revision is for source re-review and has not compiled or
run. No further build, test, SQL or migration execution is authorized by this document.

## Inputs and independent expectations

- Use the [reviewed v11 schema](com.agrios.app.core.database.AppDatabase/11.json),
  SHA-256 `03FFC003B041992B61E09569364BAFB66006FA63F1EDD5E774BF7CF7D268CC7B`,
  reconstructed from `f73d357050477527386a1d1816a9eb9116d7295f`.
  Its Room identity is `677741c8f0e66872bdb863a5ab1dca75`.
- Reuse the literal insert recipe for the twelve unchanged historical tables in
  the [v10 fixture recipe](../v10/synthetic-fixture-recipe.md), SHA-256
  `A8A8E523CC34BE105B5F82E411A56A375A934CFD2313E51D7E92E1BCF4A6FEAA`.
  This reuses literal data, not a v10 database or migration. Construct v11 directly.
- Add the three records in [the cache-row insert input](activity-migration-cache-rows.json),
  SHA-256 `22DBA2BFBB66C404E98307803C2874A701F8EE05565A52CB38DDAA01F61F99D7`.
  Each cache row explicitly specifies every field. The farmer has composed and
  decomposed Unicode, embedded NUL and CR/LF, and a NULL village. The parcel has
  empty survey text, one-space unit text and binary-exact REAL 1.5. The soil has
  NULL type and binary-exact REAL 6.5. Owner-prefixed parent references are coherent.
- The independent read-back literals are in `V11ActivityMigrationExpected.kt`.
  They reuse the previously independent `V10FixtureExpected` for unchanged data
  and separately transcribe the cache records. The insert parser and constructor
  never read those expectations as insert values.

Expected fixture: 15 entity tables, 17 rows, 155 column definitions and 191 stored
values including NULLs. Authentication is inactive with NULL credentials. Retain
the ownerless pending queue row, reserved failed hold with NULL claim, and reserved
in-flight row with its non-NULL claim. These are synthetic retained states, not
evidence of previous transmission or historical deployment.

## Constructor and preservation requirements implemented in source

The constructor verifies all three input pins (normalizing checkout CRLF only),
reconstructs and checks the closed DDL templates against the pinned schema,
claims a new regular file, and uses sqlite4java `open(false)`. Schema, bound values,
one Room identity row and `user_version=11` are committed together. TEXT is bound
as complete UTF-8 bytes and cast to TEXT, preserving bytes after NUL. Foreign keys
are enabled. No application database, old generated database class or destructive
fallback is used.

An existing-file-only `openReadonly()` independently validates metadata, complete
schema inventory, columns/defaults/keys, indexes, foreign keys, row counts and all
191 typed values before Room receives the case. Unfiltered snapshots encode TEXT
through SQLite-side hex bytes and REALs through raw bits; they include every
historical column and queue hold/claim field.

The guarded generated v12 delegate must observe exactly the transactional 11-to-12
upgrade. Callback rejection is sticky across helper retry. The helper's internal
post-upgrade reopen permits v12 only after the verified callback; a pre-existing
v12 file cannot qualify as an upgrade. Immediately afterward, before auth,
recovery, queue or cache application operations, require identical historical
snapshots, three NULL legacy links, and an empty intent table. Compare structured
schema/identity/index/foreign-key shape with fresh generated v12, then close and
normally reopen the existing file while rejecting creation and any repeat upgrade.

Use only a fresh `v11-to-v12-*` child of the explicit approved host root. The exact
allowlist is `synthetic-v11.db`, its `-journal`, `-wal`, `-shm` and `.lck` files.
Reject linked, nonregular or unexpected entries before opens and cleanup. The
helper cache stays inside the case. Database deletion/recovery is forbidden.
Failures preserve the case; close failures remain sanitized secondary diagnostics
unless closure is the sole failure. Cleanup starts only after all validation and
confirmed closure and reports partial cleanup separately.

## Execution remains gated

### Retained first attempt and diagnostic-only correction

The first operator-run attempt compiled and produced retained reports: the storage
suite records 29 passes, while the migration testcase records one failure and no
skips. Its fixed primary category is
`V11_V12_READONLY_VALIDATE_FAILED_CASE_RETAINED`, before the generated Room upgrade.
That category does not establish which read-only assertion or operation failed.
The retained case, XML and console log must remain untouched. No migration
preservation result or cleanup success is claimed for that attempt.

The diagnostic-only revision adds closed read-only phase categories for inventory,
open/check, version, Room identity, schema inventory/SQL, columns, foreign keys,
index-list read/match, index columns, foreign-key integrity and snapshot read/value
comparison. Table suffixes are restricted to the fifteen pinned names. Snapshot
mismatch drill-down reports only bounded column ordinals and whether the row count,
row width, storage class or content check failed; it never emits retained values,
SQL, paths, actual database identifiers or raw exception messages. Object-mismatch
drill-down likewise uses only the known source table names.

All original comparisons remain, including complete snapshot equality, complete
schema-object equality and exact index-list metadata equality. No backend-specific
metadata accommodation, expectation change, pin change, schema change or data
repair is included. The shared phase/close handlers still preserve the first
sanitized failure and add only a sanitized close failure as secondary; close-only
failure remains primary. No file lifecycle or cleanup rule changed.

This correction has not compiled or run. Request read-only source re-review first;
any fresh migration-only diagnostic rerun requires separate approval. Do not rerun
the already-passing storage suite or open the failed case as a shortcut.

The proposed class is `V11ToV12ActivityMigrationHostTest`, with exactly one test:
`upgradesExistingV11PreservingEveryHistoricalValueAndReopens`.
It also requires `OWNERSHIP_V11_TO_V12_MIGRATION` to equal
`APPROVED_SYNTHETIC_V11_TO_V12_MIGRATION`. An absent gate is a skip, not a pass.
Any later authorized rerun must additionally use the existing opt-in host source set,
exact class filter, offline runtime configuration, task guard and disabled toolchain
downloads. No rerun is approved by the diagnostic-source correction.

Source is not evidence that these assertions execute or pass. This is synthetic
host migration and normal-reopen coverage only, not process death, device testing
or a deployed-database upgrade. Historical version-bound tests retain their pinned
generated code requirements and must not be run against v12 using broad filters.

Activity submission and stage transitions remain blocked.
`PRODUCTION_RECOVERY_LIVE_NOT_APPROVED` remains closed.

## Proposed legacy index-metadata compatibility correction

This subsequent source-only correction supersedes the earlier diagnostic-only
statement that no metadata accommodation was included. It has not compiled or run.

Read-only inspection of the cached Windows native library found SQLite 3.8.7.
The retained rerun failed at
V11_V12_READONLY_INDEX_LIST_MATCH_GEOGRAPHY_STATES_FAILED_CASE_RETAINED.
No retained database was opened to investigate it.

The correction accepts only the explicit SQLite 3.8.7 profile and its three-column
index_list rows: sequence, name and uniqueness. Unexpected versions, widths,
types or duplicate sequence/name entries fail closed. It does not truncate an
unknown layout or fabricate origin/partial metadata.

Index names, uniqueness and ordered columns remain checked against the pinned
schema. Declared index SQL must match the closed non-partial, non-expression,
implicit-ascending template after removing only backtick quoting, the optional
IF NOT EXISTS clause and whitespace. Implicit primary-key indexes require NULL
creation SQL and their exact reserved names. The original v11 schema-object SQL
comparison remains authoritative.

Fresh/upgraded schema parity now also retains index_info results explicitly,
rather than relying only on potentially unavailable index_xinfo metadata.
Fixture values, pins, transaction boundaries, generated Room validation, snapshot
comparisons, normal reopen, failure retention and cleanup rules are unchanged.

Preserve both failed migration cases and their reports. Independent source review
and separate approval are required before one fresh migration-only rerun.
Activity submission and stage transitions remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.
