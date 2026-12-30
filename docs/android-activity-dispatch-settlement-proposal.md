# Activity-specific dispatch and settlement proposal

Design/source-plan review only. No implementation or execution is authorized
by this document.

## Authority and closed work

Android baseline: 6a211f4c06739ec2894c9e42d3cff6b6a8578a8c.
Room v12 storage and activity-wire preparation remain closed.

Backend contract: ee522f68ce68fa18d88b729accda73160ab24c48.
WSL reports no relevant scoped drift and no backend implementation prerequisite.
The pinned backend commit is not an ancestor of the locally available main
references. Current remote merge status and deployment remain unestablished.
This slice therefore uses fake transport only.

No normalization broadening, migration, dependency change, production transport,
worker wiring, production quarantine-verifier installation or UI enablement.

## One bounded dispatch operation

1. Acquire the same application-wide queue lock used by generic dispatch.
   Add a lock-only entry point if necessary. It must not consume or mark the
   generic recovery slot as completed.
2. Recheck the captured coordinator, owner, exact session state and epoch after
   acquiring the lock, before any activity queue observation or selection.
   Stale admission is a sanitized no-op. Never select replacement-account work.
3. Select only verified eligible PENDING activity pairs through the existing
   store. Keep activity batches separate from generic and cycle/stage writers.
   Bound this entry point to one batch of at most twenty events; no automatic
   follow-up drain or retry is introduced.
4. Build the batch wrapper by concatenating the exact retained event-wire bytes
   with the literal events wrapper and separators. Do not reserialize event
   content, reconstruct it through Gson DTOs, or replace identities.
   Validate batch size, body and ingress resource limits before reservation.
5. Recheck the initiating lease and reserve the complete batch atomically using
   one fresh durable claim and complete selected snapshots. Any mismatch rolls
   back the entire reservation. Transport cannot start before commit.
6. Record committed claimed snapshots before returning from the short local
   reservation section. Cover that section with bounded local NonCancellable
   handling so cancellation cannot commit a reservation while losing the
   attempt handle. Never hold the session mutex across transport.
7. Recheck cancellation and the initiating lease before the sole fake-transport
   call. Failure after reservation holds the batch even if no call occurred.
   There is no direct-request fallback, HTTP retry or replacement identity.
8. Only HTTP 200 with a completely valid response can reach conditional
   settlement. HTTP status alone grants no success.
9. Validate the entire response before opening settlement. Recheck the exact
   initiating lease inside the existing paired Room transaction.
10. On uncertainty, stale response, cancellation or settlement failure, perform
    captured-attempt maintenance under the queue lock. This maintenance uses
    retained owner/IDs/claim, never the currently logged-in account.

Transport is an internal injected interface accepting immutable request bytes
and the captured runtime lease, and returning status plus bounded response bytes.
No real Retrofit/OkHttp implementation or call site is installed.

## Strict response boundary

Use a separate response reader. Do not broaden the closed wire parser's
version-token-only number policy.

The exact allowed top-level fields are:
accepted, accepted_details, failed, conflicts, total_processed.

Track missing versus present fields. For this current-route profile all five
must be present with their declared non-null types. In particular, missing
accepted_details is not silently replaced with an empty list.

total_processed must be a nonnegative JSON integer, not a string, Boolean,
fraction or exponent spelling. It must not authorize settlement or be confused
with accepted-count or explicit-outcome-count. The proposed closed-batch
consistency policy requires it to equal the number of submitted events:
omitted outcomes do not reduce that number. WSL review must confirm this policy
against logical-event construction before implementation.

Accepted details require all seven non-null string members:
event_id, entity_type, entity_id, activity_id, outcome, intent_version,
intent_sha256. Require exact retained identities and crop_activity spelling,
supported retained version and locally computed lowercase digest. Only
COMMITTED and EXACT_REPLAY qualify.

Failed entries require event_id, error_code and message strings.
detail_code may be absent or null, or a string.
Do not whitelist the illustrative backend error-code list as exhaustive.

Conflict entries require event_id and conflict_type strings.
resolution_strategy may be absent/null or a string.
detail may be absent, meaning empty string, but explicit null rejects.

Reject unknown fields at every response object boundary, wrong types,
duplicate decoded object keys, invalid UTF-8/BOM, unpaired surrogates,
trailing documents and resource-limit violations. Proposed limits reuse the
reviewed ingress ceilings: 2 MiB, depth 32, 100,000 nodes and 262,144 decoded
UTF-8 bytes per string. Any future real transport must bound streaming reads
before constructing the response byte array.

Never persist or display raw server message, detail or exception text.
Persist only fixed local diagnostic categories.

## Complete correlation before settlement

Retain arrays until duplicate checks finish; do not collapse them into maps
first. Every outcome/detail ID must belong to this submitted batch.

Require unique accepted IDs, unique detail IDs and exact equality of those
sets. Require unique failed/conflict IDs and disjoint outcome sets.
Reject competing outcomes, details without acceptance, missing acceptance
details, foreign IDs and any identity/version/digest/outcome mismatch.

Invalid response: settle nothing; hold the whole reserved batch.
Otherwise valid omitted event: UNCERTAIN_HELD for that member while verified
outcomes are applied together in the same conditional transaction.
Reordering does not affect correlation.

Accepted members become paired SYNCED; failures become REJECTED_HELD;
conflicts become CONFLICT_HELD. Claims and reservations remain intact.
EXACT_REPLAY does not authorize another transmission.

## Captured-attempt maintenance

Add an internal store entry point for post-reservation uncertainty. It must
not require a still-active login: session replacement must not prevent safe
holding of the original attempt.

Use targeted lookups by original IDs and retained owner, not global scans or
replacement-account queue reads. No foreign content is returned.

- Exact matching in-flight pair: conditionally move to UNCERTAIN_HELD.
- Already consistent terminal/held pair for the same immutable attempt:
  leave unchanged. Never downgrade an INTEGRITY_HELD state or regress a
  valid SYNCED pair after commit/cancellation races.
- Changed snapshot, missing partner or inconsistent claim/proof: quarantine
  safely identifiable original-owner records as INTEGRITY_HELD.
- Never reconstruct a missing partner, assign ownership, restore old content,
  fabricate a claim, clear reservation or rearm PENDING work.
- A claimed attempt found unexpectedly PENDING is an integrity discrepancy,
  not a reason to trust the current PENDING shape and resend it.
- Require full typed snapshots and exactly one affected row per intended
  update. A partial maintenance failure rolls back that maintenance transaction.
  Existing durable reservations must remain; report failure, not success.
- Preserve the primary sanitized failure and add only a fixed secondary
  hold-failure category. Cancellation propagates after short NonCancellable
  maintenance without retaining or logging its raw message.

## Proposed file scope

Modify only:
- app/src/main/java/com/agrios/app/core/sync/QueueSingleFlight.kt
- app/src/main/java/com/agrios/app/data/local/dao/QueuedActivityIntentDao.kt
- app/src/main/java/com/agrios/app/data/repository/QueuedActivityStore.kt
- app/src/main/java/com/agrios/app/data/repository/QuarantineQueuedActivities.kt

Add:
- app/src/main/java/com/agrios/app/core/sync/ActivityBatchDispatch.kt
- app/src/main/java/com/agrios/app/core/sync/ActivityResponseBoundary.kt
- app/src/test/java/com/agrios/app/core/sync/ActivityResponseBoundaryTest.kt
- app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityBatchDispatchRoomHostTest.kt
- tools/prepare-reviewed-activity-dispatch-source.ps1
- docs/android-activity-dispatch-settlement-proposal.md

The operator source-generation script belongs to this same scope if retained.
Existing methods keep their prior behavior; new maintenance is additive.
Do not change AppDatabase schema/version, generic DTOs or API declarations,
SyncManager/Worker routing, normalization defaults, Home or forms.

## Focused regression design

Pure response tests:
- Exact reviewed five-field response, COMMITTED and EXACT_REPLAY.
- All seven acceptance fields; each wrong/missing/null/type case.
- Legitimate failure/conflict optional/default/null distinctions.
- total_processed support and agreed consistency policy.
- Duplicate decoded JSON keys and duplicate array identities before mapping.
- Foreign, missing, contradictory and reordered outcomes.
- Valid omissions versus invalid response; legacy accepted-only response.
- Strict UTF-8, BOM, surrogate, trailing-input and resource boundaries.

New generated-Room/fake-transport integration tests:
- Exact frozen outbound bytes and one activity-only call.
- Whole-batch reservation; no sent prefix on late reservation failure.
- Successful paired settlement, reordered outcomes and valid omissions.
- Malformed response, timeout and non-200 response: durable holds.
- Stale admission after waiting for the queue lock: no queue observation,
  reservation or transport by that invocation.
- Same-user epoch replacement, cross-user/tenant replacement and logout
  during transport: no stale settlement or replacement-account work.
- Cancellation after reservation but before call, during transport, and
  after settlement commit: correct holding or preservation of committed state.
- Changed claim, proof, owner, linkage or snapshot: no false settlement.
- Late settlement/maintenance failures: rollback and primary-error preservation.
- Missing partners and unexpectedly rearmed state: integrity quarantine,
  without fabricated evidence or automatic retransmission.
- Repeated invocations never resend held work. A distinct eligible control
  proves that the test is not passing because selection/transport is broken.
- Generic recovery bookkeeping is unchanged by the activity lock-only path.

Expected identities and digests come from prepared known fixtures, never from
the response under validation or a query used to manufacture the expectation.
Use the existing ASCII-only profile; any worksheet NFC mapping stays test-only.

## Approval sequence and stopping point

Review this proposal first. Resolve response-count consistency and maintenance
semantics before source implementation. Then review the complete scoped source
and exact new-class filters before separately approving host execution.
Do not rerun historical/closed Room, wire-preparation or WorkManager experiments.

After accepted focused evidence, update notes, review the exact commit scope,
then separately authorize commit/push. No deployment or UI enablement follows.

PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.
## Authoritative WSL review corrections

This section supersedes any earlier ambiguity about maintenance ownership,
departure quarantine, the response-count review point and cancellation boundaries.
The existing ten-file scope and all execution restrictions remain unchanged.

### One maintenance owner

The new dispatcher exclusively owns captured-attempt maintenance for its dispatch
operation. Add an internal settlement-only seam in QueuedActivityStore that executes
the existing conditional paired settlement transaction but performs no fallback
quarantine. The dispatcher must use that seam, not the existing settle() wrapper.

Preserve the existing settle() behavior for existing callers, including its existing
failure fallback. Share the authoritative settlement transaction implementation
rather than duplicating its predicates. The new dispatch path must never invoke
the legacy globally scanning quarantine before captured-attempt maintenance.

The dispatcher preserves the original sanitized failure as primary. A maintenance
failure is a separate fixed secondary category. Cancellation propagates after the
short protective maintenance section; neither protective holding nor a successful
maintenance transaction is reported as verified sync success.

### Original-owner SQL admission and departure quarantine

Captured-attempt maintenance does not require the initiating lease to remain active.
It operates only on the retained attempt captured after reservation committed.

Every lookup must constrain the original tenant, original user and original retained
record identities in SQL before materializing records. Do not globally select and
then filter in Kotlin. Do not read foreign record content to diagnose a collision.
A lookup returning no original-owner match grants no permission to adopt, reconstruct
or modify a replacement-owner record.

Compare the retained immutable intent, wire/proof linkage, queue identity and original
claim against the captured attempt. Current authentication is not replacement
authority. Apply these dispositions:

- Exact original in-flight pair and claim: conditionally move to UNCERTAIN_HELD.
- Consistent terminal or held pair for the same original attempt: preserve unchanged.
- An integrity hold already produced by departure quarantine: preserve unchanged,
  including when departure ran without a proof verifier. Its preservation does not
  require manufacturing or newly asserting verified proof.
- Changed proof or inconsistent linkage: integrity-quarantine only safely identifiable
  original-owner records; do not overwrite changed retained content.
- Missing partner: never reconstruct a partner, manufacture proof or manufacture a claim.
- Unexpectedly rearmed original pair: integrity-quarantine; never retransmit.
- Foreign-owner record: do not materialize its content or mutate it.

Preserve INTEGRITY_HELD and valid committed SYNCED outcomes. No maintenance path may
clear a reservation, release a claim, restore PENDING eligibility, adopt ownership,
or report a protective integrity hold as successful settlement.

Maintenance writes require conditional current-snapshot predicates and exactly one
affected row per intended update. A mismatch or later failure rolls back the whole
maintenance transaction. Preserve the original failure and report maintenance
failure separately; do not automatically retry transport or maintenance.

### Response count prerequisite

WSL confirmed total_processed must equal this closed producer's submitted unique
activity-event count, including denied events and defensively omitted outcomes.
Reject duplicate submitted event IDs before reservation. Do not silently deduplicate
the batch. total_processed remains only a consistency check, never settlement proof.
This resolves the earlier open review point.

### Cancellation boundaries and commit races

Cancellation-request timing does not establish transaction outcome. The rules below
depend on whether the transaction actually committed or rolled back. A request
arriving inside a NonCancellable reservation section may still permit commit.

Focused regressions must distinguish:

1. Reservation actually rolled back: no committed attempt requires maintenance,
   regardless of when cancellation was requested.
2. Reservation committed despite cancellation, including cancellation requested
   during the NonCancellable reservation section: retain the captured attempt.
   If cancellation is observed before dispatch, suppress transport and protectively
   hold the committed attempt.
3. Cancellation after response arrival and before settlement: protectively hold the
   original reserved attempt; the response alone is not settlement evidence.
4. Settlement actually rolled back: perform captured-attempt maintenance.
5. Settlement committed despite cancellation, including cancellation observed before
   the caller receives the result: preserve the committed SYNCED or other valid
   terminal/held outcome unchanged. Do not regress it to uncertainty.

The implementation must establish actual transaction outcomes through its transaction
boundary and retained-state checks, not infer rollback from cancellation or another
exception observed by the caller. An uncertain caller result requires captured-attempt
maintenance that preserves any valid committed outcome.

Capture committed reservation snapshots inside the short non-cancellable reservation
section so cancellation at the return boundary cannot lose the attempt identity.
Do not hold the session mutex across transport. Maintenance remains short, local and
non-cancellable only for its protective transaction; it does not authorize retries.

### Shared queue lock

The additive lock-only entry point uses the existing application queue mutex.
It neither reads generic recovery bookkeeping for admission decisions nor modifies
that bookkeeping. Do not implement it through runAdmitted() or another operation
that consumes the generic recovery slot.

### Required focused regression additions

Include departure-generated integrity holds without a verifier; valid already-SYNCED
pairs during caller cancellation; foreign-owner identity collisions rejected at SQL
admission; missing partners; unexpectedly rearmed pairs; and evidence that the new
dispatch settlement path never invokes legacy broad quarantine.

Implementation, build, test execution and commit remain separately gated.
Activity submission and stage transitions remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Accepted focused host evidence — closeout

This status supersedes earlier prospective execution wording. It records accepted
evidence without changing the reviewed design, implementation or enablement gates.

Independent read-only WSL review accepted the retained results:

| Suite | Tests | Failures | Errors | Skips |
| --- | ---: | ---: | ---: | ---: |
| ActivityResponseBoundaryTest | 11 | 0 | 0 | 0 |
| ActivityBatchDispatchRoomHostTest | 20 | 0 | 0 | 0 |
| Total | 31 | 0 | 0 | 0 |

Both reports contain the exact reviewed suite, class and method identities.
No further test run is required for this closeout.

Retained local evidence directory, excluded from the commit:

`app/build/activity-dispatch-host-a2ad538b-8acc-4224-91c1-d731b2effe01`

XML SHA-256 identities:

- ActivityResponseBoundaryTest:
  `92AA36A42A70773E0E7D9196D9E240F4692558728C622ED9BBA221B657D07928`
- ActivityBatchDispatchRoomHostTest:
  `91D54607D89D64F9EBC82530E0F9DAA1A345098E9F9A066B8D50693F62ED61AE`

### Original validator failure

Gradle returned exit code 0. The retained console independently records
BUILD SUCCESSFUL and execution of testDebugUnitTest.

The original summary reports NOT_ACCEPTED at XML_VALIDATION because PowerShell
resolved `$suite.Name` to the suite's name attribute. The read-only diagnostic
and WSL review confirmed that `$suite.PSBase.LocalName` is `testsuite`.

This was an evidence-validator defect, not a regression failure. The original
summary remains unchanged. WSL's separate acceptance supplies the evidence verdict;
neither the validator failure nor its diagnosis required a test rerun.

### Integrity, privacy and limits

WSL independently confirmed both XML hashes, the retained invocation and console
consistency. All 19 current input hashes matched the retained pre-run manifest:
ten scoped inputs and nine supporting inputs. These available identities are not
a separate attestation of exact compiler or runtime source-to-binary linkage.

Strict UTF-8 validation and independent bounded credential, database-URL,
bearer-token, JWT and private-key scans passed for the console and both XML reports.

The accepted evidence covers focused host execution, synthetic in-memory Room and
fake transport. It supports the exercised frozen-wire dispatch, strict correlation,
resource limits, paired reservation/settlement, original-owner maintenance,
cancellation/timeout/rollback handling and no-automatic-retransmission safeguards.

It does not establish real HTTP interoperability, backend deployment, physical-device
behavior, process-death recovery for this slice or production readiness.

The pre-closeout design/source-input proposal SHA-256 was
`1B4C04E8566B462E77151F2AFE149B72BB1D14F96EC867EF300E956598579308`.
The retained historical generator continues to pin that input. This documentation-only
append does not authorize generator reuse or require changing its historical pin.

### Commit boundary

The intended commit scope remains the ten reviewed source, test, proposal and
generator files. Exclude build outputs, XML, logs, runner artifacts, backups,
retained cases and all unrelated checkout changes.

Final read-only commit-readiness review and separate staging/commit/push approval
remain required. Activity submission, production transport installation, automatic
activity retransmission and stage-transition rollout remain blocked.

PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.
