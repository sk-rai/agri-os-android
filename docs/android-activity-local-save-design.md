# Activity queue-only local-save core â€” design for review

Documentation only. No implementation or execution is approved by this document.
Android baseline: `a1f08ebe40883243abbd6815ac30c7b3629f8d87`.
Backend contract authority remains `ee522f68ce68fa18d88b729accda73160ab24c48`;
merge, deployment and live interoperability are not established here.

## Purpose and finish line

Connect the already reviewed activity preparation and paired storage behind an
internal, unwired local-save service. Prove one immutable operation can be retained
under its captured lease without duplicate local writes, direct submission or
misleading success feedback after account/session replacement.

The existing queued_activity_intents row IS this slice's local activity-intent record;
sync_queue is its paired outbound event. Do not introduce a second activity entity,
projection, economics cache, Room migration or schema version change. This is not a
server-confirmed activity and must not enter the server activity/finance views.

This is local-save CORE integration, not activity-form enablement. Finish with
reviewed source, focused host evidence and a scoped commit/push. Real scheduling,
transport installation, UI integration and rollout remain separate gates.

## Current source boundaries

- [ActivityWirePreparation](../app/src/main/java/com/agrios/app/core/sync/ActivityWirePreparation.kt)
  prepares frozen wire and proof, but its input explicitly confers no business authority.
- [QueuedActivityStore](../app/src/main/java/com/agrios/app/data/repository/QueuedActivityStore.kt)
  already inserts both records in one lease-guarded Room transaction, rejects changed
  collisions and preserves exact repeats without resetting their disposition/claim.
- [ActivityBatchDispatch](../app/src/main/java/com/agrios/app/core/sync/ActivityBatchDispatch.kt)
  remains unwired; its 31 accepted focused host tests are closed and will not rerun here.
- [DynamicFormScreen](../app/src/main/java/com/agrios/app/ui/dynamicform/DynamicFormScreen.kt)
  currently blocks activity_log at both the submit entry and activity routing boundary.
  Keep both blocks intact. Do not use its generic Map<String, Any?> payload path.
- [ActivitySubmissionCoordinator](../app/src/main/java/com/agrios/app/core/sync/ActivitySubmissionCoordinator.kt)
  uses a direct attempt and IOException fallback. Do not call or modify it here.
- [CropCycleCache](../app/src/main/java/com/agrios/app/core/cache/CropCycleCache.kt)
  stores a global preferences list. It cannot establish account-bound activity context.
- [NewQueueOrigin](../app/src/main/java/com/agrios/app/core/sync/NewQueueOrigin.kt)
  illustrates guarded feedback. Do NOT wrap store.insert in NewQueueOrigin.commit or
  another withCurrentLease block: the store already acquires that non-reentrant mutex.

Other dirty checkout work remains unattributed and outside this proposal.

## Context admission: fail closed, no production issuer

Capture one QueueDispatchLease from the owning database coordinator before preparing
an operation. Never adopt the account active at a later Save invocation.

The save factory requires an explicit context-admission capability, with no permissive
default. An admitted context binds the exact coordinator instance, lease epoch/state,
tenant, actor, farmer, cycle, optional requested stage ID/code, and frozen ordered
dependencies. A bare UUID tuple, navigation extras, first-local-farmer lookup, server
profile cache or global cycle cache is not such a capability.

For this bounded slice, only test composition supplies the context capability, using
independent allowlisted owner/farmer/cycle/stage fixtures. Do not install a production
issuer, route, network read or accept-all adapter. Internal visibility is an API
discipline, not independent evidence of business authorization.

The future form integration must separately establish a trustworthy lease-bound
context source and its freshness policy before enabling activity save. This proposal
does not claim that source exists today. Backend authorization remains authoritative;
local admission cannot promise the server will accept a farmer/cycle/stage operation.

Check current lease and context admission before allocating operation identities.
Final commit admission remains the existing store's exact-lease transaction check.
An old context cannot be rebound after same-account reauthentication or account switch.

## Frozen command and identities

Prepare an immutable command once from typed string/null form fields, admitted context
and the captured lease. Tenant/actor come only from that lease. Farmer/cycle/stage and
dependencies come only from admitted context. Reject context/identity/currency/metadata
keys supplied through the form field map rather than silently overriding them.

Use ActivityWirePreparation with its unchanged ASCII-only default. Do not inject the
fixture NFC mappings into production. Unsupported text or invalid input fails before
storage; no lossy replacement or general Unicode-parity claim is permitted.

Allocate one activity UUID, one event UUID and one createdAt per successfully frozen
command. Use exactly the resulting ActivityPair on every attempt. Retain defensive
copies of fields, dependencies and bytes. No remapping from later form values, no
Gson rebuilding, no replacement UUID, no floating-point conversion, no dependency
sorting or deduplication. Currency stays explicit INR under the closed wire profile.

Invalid preparation creates no retained operation. Corrected form input may be
explicitly prepared as a new command only when no prior operation was retained and
no prior outcome is uncertain. An uncertain prior operation must not be replaced.

Dependencies are explicit frozen context, never a generic/global stage-queue search.
No stage transition or missing dependency is created or repaired by local save.

## Local transaction and once-only state

One per-command mutex serializes concurrent Save invocations. It is not a global
semantic deduplication guarantee across independent forms or process restarts.

Within a short NonCancellable local section, call the existing store.insert directly
and capture the local receipt before leaving that section. No outer session mutex,
extra Room transaction or shared queue lock is acquired by this core.

- True insertion: both PENDING records committed atomically; capture SAVED_LOCALLY.
- Exact retained repeat: capture ALREADY_RETAINED, without changing either row.
  The retained pair may already be held or synchronized; false does not mean PENDING.
- Actual transaction rollback: retain no successful receipt. Preserve the same frozen
  command for an explicit same-lease retry; never retry automatically.
- Uncertain caller outcome: do not invent success or infer rollback from an exception.
  Keep the frozen IDs/content and return a fixed LOCAL_SAVE_OUTCOME_UNCONFIRMED category.
  Explicit same-lease reconciliation may use the existing exact-repeat insertion
  semantics; it must not replace identity, proof, disposition or claim.
- Commit despite cancellation: retain the committed receipt; cancellation observed by
  the caller does not authorize another write or a replacement operation.

A cached receipt prevents subsequent calls on the same command from performing
storage again. Its publication is still lease-gated; receipt retention does not
authorize showing A's success to B. A stale lease is rejected, not recaptured.

Process loss can discard this per-command memory. No automatic draft restoration or
cross-process UI exactly-once claim is made. Existing retained operations must not be
silently recreated through a new form; that future UI reconciliation is an enablement
prerequisite, not authority to add recovery behavior in this slice.

## Post-commit notification and feedback

There is no production scheduler adapter. A non-suspending, fake-only local-commit
notification seam can prove the intended ordering. It receives the originating runtime
context, never a later current-account replacement. It must not call generic SyncWorker,
WorkManager, ActivityBatchDispatch, HTTP or the old direct/fallback coordinator.

For a newly committed operation, capture its receipt first, mark notification attempted,
then invoke the fake notification at most once before any suspending feedback check.
An exact retained repeat does not notify: it might already be held or synchronized.
Default production behavior remains uninstalled, not an unbound scheduling fallback.

A synchronous notification failure cannot roll back or misreport a committed save.
Keep the receipt and a fixed notification-failure category. Do not repeat storage or
automatically retry notification. Cancellation propagates while preserving the actual
local transaction result. Only short local work belongs in the non-cancellable section.

Any fake feedback callback is short/non-suspending and runs only through the original
coordinator's withCurrentLease after insertion released its own session mutex.
Session change, same-owner new epoch or auth-read failure suppresses feedback;
cancellation propagates. No raw exception, token, key, wire or arbitrary message is
logged or published. Runtime context and receipts have redacted string rendering.

Future UI may say 'Saved locally / pending sync' only with appropriate current state;
this core receipt alone establishes local retention, not current queue disposition.
An exact repeat must instead mean 'Already saved locally; sync status unchanged'.
Never say 'submitted', 'confirmed' or 'synced' from local insertion or notification.
No actual UI text/display is enabled by this slice. Future UI must also enforce its
own command-generation/dismissal and render-time session gates.

## Proposed implementation scope: five files

Add:

1. app/src/main/java/com/agrios/app/data/repository/ActivityLocalSave.kt
   Internal context-admission, immutable command, per-command once-only service,
   redacted receipts and fake-only notification/feedback seams. Includes the narrow
   adapter that delegates real local persistence to the existing QueuedActivityStore.
2. app/src/test/java/com/agrios/app/core/sync/ActivityLocalSaveStateTest.kt
   Pure state/ordering tests with fake context, persistence and notification boundaries.
3. app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityLocalSaveRoomHostTest.kt
   Generated Room/in-memory integration with the real preparation verifier and store.
4. tools/prepare-reviewed-activity-local-save-source.ps1
   Operator-run source authoring only; pinned inputs, backups, no runtime or Git actions.
5. docs/android-activity-local-save-design.md
   This design, future invocation instructions and accepted-evidence closeout.

Do not modify closed storage, wire, dispatch, schema, coordinator, network, worker,
navigation, forms, cycle cache or stage-transition code. If these boundaries cannot
be met, return the specific design blocker rather than expanding implementation scope.

## Focused regression requirements

Pure boundary tests:

- Reject stale/wrong coordinator, tenant, actor, epoch and disallowed business context
  before identity allocation or persistence; no later-session adoption.
- Context fields cannot be injected/overridden by a form map; validate scalar strings,
  null/presence and unsupported Unicode without altering the closed preparation policy.
- Frozen inputs and dependencies resist mutation; one stable identity pair/timestamp.
- Concurrent calls on one command perform one successful persistence and at most one
  notification. Invalid preparation and independent commands have explicit distinct rules.
- Commit receipt is retained if cancellation is observed afterward; actual rollback
  has no successful receipt. Explicit retry preserves IDs/content; never auto-retry.
- Receipt capture precedes notification; notification precedes feedback admission.
  Notification failure leaves a saved receipt and does not repeat storage.
- Exact retained repeats preserve outcome and do not notify or promise PENDING.
- Stale success/failure feedback and auth-read failure are suppressed; cancellation
  propagates. Receipt availability is not equivalent to display authorization.

Generated Room tests:

- Successful save creates exactly one intent/queue pair with the frozen bytes, owner,
  payload, dependencies and independently expected digest. No unrelated authoring,
  queue or cache row changes, no dispatch claim, no API or transport call.
- Late insert failure rolls back both partners; an explicit retry reuses frozen IDs.
- Concurrent Save calls on one command leave one pair; notification observes committed
  rows and runs only after successful closure of the local transaction.
- Stale account/epoch before commit rejects all writes. Account replacement after
  commit preserves the durable result and suppresses old feedback.
- Exact-repeat insertion against PENDING, held and SYNCED pairs preserves their full
  retained state and does not schedule/rearm anything. Changed collisions remain private
  failures, with rollback and no replacement identity.
- Cancellation before transaction, actual rollback inside it, commit despite a request
  during NonCancellable work and cancellation after commit have separate outcome assertions.

Use synthetic facts, an in-memory database and fake callbacks only. Declare final
test identities/counts after source review. Exact new-class filters only; do not rerun
closed migration, storage, wire, dispatch, WorkManager or general corpus suites.

## Approval and evidence gates

First review this design, particularly context provenance, uncertain local outcome and
receipt semantics. Then separately approve source-only implementation and source review.
Host execution, documentation closeout and scoped Git actions each remain gated.
No Kotlin, SQL, test execution, provisioning, APK, device, backend or live API work is
authorized by this design. Identitycap/native and the general sync corpus stay paused.

Activity submission, direct fallback, production transport installation, automatic
activity retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Authoritative review clarifications

This section supersedes earlier ambiguity about failure caching, concurrent Save
calls and cancellation before protected local work. The five-file scope and all
enablement restrictions remain unchanged.

### Per-command states and explicit retry authority

Use these distinct states:

| State | Permitted behavior |
| --- | --- |
| PREPARED | One initial save attempt may be admitted |
| SAVING | Concurrent callers join that existing attempt; they do not insert |
| SAVED_LOCALLY | Return the retained receipt without another insertion |
| ALREADY_RETAINED | Return the retained receipt without notification or rearming |
| ROLLED_BACK | No automatic insertion; explicit same-command retry only |
| OUTCOME_UNCONFIRMED | No automatic insertion; explicit same-identity reconciliation only |

Retain failed and uncertain attempt results, not only successful receipts.
A normal Save call must never promote ROLLED_BACK or OUTCOME_UNCONFIRMED into
another persistence attempt.

Each invocation binds to an immutable attempt generation before waiting for its
result. Concurrent callers joining an attempt receive that attempt's recorded
outcome, even if an explicit later retry has already begun. They must not acquire
a mutex after failure and then silently choose to become the next writer.

Use a short state/admission lock and a shared per-attempt completion, or equivalent
generation-safe coordination. Do not rely on mutex waiter fairness or inspect only
the latest state after a long wait. Cancelling one waiter must not cancel the
shared attempt or another caller.

Provide separate explicit retry and reconciliation entry points. Each requires the
expected failed-attempt identity/generation and the original command's current lease.
Consume retry authority once. Concurrent or stale retry requests cannot create
multiple attempts. They either join the specifically admitted attempt or fail
without persistence. Retry/reconciliation keeps the exact original IDs, timestamp,
context, dependencies, payload, wire and proof.

Only positive evidence of no committed insertion permits the definite-no-commit
ROLLED_BACK state. Preserve a distinct fixed reason for NO_WRITE_ADMITTED versus
TRANSACTION_ROLLED_BACK: do not claim a transaction rolled back if none began.
If the persistence boundary cannot establish the outcome, use OUTCOME_UNCONFIRMED,
not an inferred rollback based on an exception or cancellation request.

A later explicit successful retry/reconciliation may advance current command state,
but it must not rewrite an earlier attempt's result or move its existing waiters
onto the later attempt.

### Cancellation admission boundary

Check caller cancellation after acquiring the command admission mutex and again
immediately before entering the protected NonCancellable local-save section.

Cancellation observed before protected admission performs no insertion. If an
attempt was already registered, complete its shared outcome with NO_WRITE_ADMITTED
and leave it explicit-retry-gated. Do not strand SAVING or its waiters. Cancellation
before any attempt registration performs no work and creates no retry attempt.

Once protected admission succeeds, cancellation requests do not promise to prevent
a transaction that has not physically started. In particular, store.insert may
wait for its internal session mutex inside NonCancellable and subsequently commit.
The store still independently requires the original lease when it acquires that
mutex; no current-account substitution is permitted.

Classify the actual persistence outcome:

- Actual rollback/no admission: no successful receipt; preserve the fixed reason
  and explicit-retry gate.
- Committed insertion despite cancellation: capture SAVED_LOCALLY and the original
  identity before leaving protected work.
- Exact retained repeat: capture ALREADY_RETAINED without notification.
- Unestablished outcome: retain OUTCOME_UNCONFIRMED and frozen identity; explicit
  reconciliation only, never automatic retry or replacement identity.

Capture the receipt, notification-attempt state and shared attempt outcome before
leaving protected work. Finalization must also occur when a fake notification
throws, including cancellation. A committed receipt must not be replaced by a
rollback result, and no shared completion may remain unresolved.

After finalization, propagate the caller's cancellation. Other non-cancelled
waiters may receive the retained attempt outcome, but any feedback still requires
the original lease. Neither caller cancellation nor a failed notification grants
permission for another insertion or automatic notification attempt.

No session mutex is added around store.insert, and no outer Room transaction or
queue lock is introduced.

### Additional focused regressions

Add source coverage for:

- Concurrent callers sharing a definite rollback: exactly one persistence invocation,
  identical attempt outcome for existing waiters, and no new invocation until an
  explicit retry is admitted.
- Concurrent callers sharing an unconfirmed outcome: exactly one persistence
  invocation until explicit same-identity reconciliation.
- An explicit later retry beginning before an earlier waiter resumes: the earlier
  waiter still observes its original generation's result.
- Concurrent/stale explicit retry tokens: at most one newly admitted attempt.
- Cancellation of a waiter: no cancellation of shared completion or persistence.
- Cancellation observed before protected admission: zero insertion and a completed,
  retry-gated registered attempt rather than a stranded SAVING state.
- Cancellation requested after protected admission while store.insert waits for
  its internal session mutex: the operation may commit if the original lease
  remains current; capture the receipt and propagate cancellation without another write.
- The same wait with an account/epoch replacement: existing store admission rejects
  the stale lease; never adopt the replacement session.
- Actual rollback versus committed insertion despite a cancellation request:
  distinct outcomes based on transaction evidence, not request timing.
- Notification cancellation/failure after commit: durable receipt and resolved
  shared outcome remain intact; no duplicate insertion or notification.

This remains design-only and an unwired local-save core.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Source-only implementation checkpoint

The five-file local-save slice is now authored for independent source review.
This status supersedes earlier design-only progress wording, not its restrictions.
Authored source counts are 16 state methods and 12 Room methods; none has executed.
No generator, compilation, test, database, scheduler, device or backend execution
is established by source generation. No app caller, production context issuer,
notification adapter, transport or UI integration is installed.

Implementation details requiring review:

- Each normal Save snapshots an immutable attempt reference before waiting.
  Shared completions have no caller Job as parent. Terminal failure/uncertainty
  is cached, and explicit retry/reconciliation uses a single-use referential token.
- The command admission mutex is short-lived. The protected local section calls
  store.insert directly, captures receipts before fake notification and finalizes
  shared outcomes before propagating cancellation. Session-lock acquisition inside
  the store remains after protected admission and may commit despite cancellation.
- The Room adapter never interprets a thrown store exception as rollback proof.
  It conservatively records unconfirmed outcomes. DEFINITELY_ROLLED_BACK is a
  typed persistence-boundary result exercised by pure controlled storage tests;
  native rollback and absence of partial rows are independently checked by Room tests.
- The proof verifier uses the unchanged ASCII-only preparation profile. No broader
  normalization capability or global production verifier has been installed.
- The ASCII Room fixture includes literal independent wire/digest expectations from
  a standalone contract calculation without application modules. Their correctness
  remains a source-review item, not a new runtime parity or general Unicode claim.

Only ActivityLocalSaveStateTest and ActivityLocalSaveRoomHostTest are candidates
for separately approved exact-filter offline host execution after source review.
Do not rerun closed storage, wire, dispatch, migration or WorkManager suites.
No staging, commit or push is authorized by this source checkpoint.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Accepted focused local-save host evidence — closeout

Independent read-only WSL review accepted the focused host results below.
This status supersedes earlier prospective execution wording without changing
the reviewed design, implementation scope or enablement restrictions.

| Suite | Tests | Failures | Errors | Skips |
| --- | ---: | ---: | ---: | ---: |
| ActivityLocalSaveStateTest | 16 | 0 | 0 | 0 |
| ActivityLocalSaveRoomHostTest | 12 | 0 | 0 | 0 |
| Total | 28 | 0 | 0 | 0 |

Both XML reports have the exact reviewed suite, class and method identities,
matching the retained expected-method manifest. Gradle completed successfully.
No rerun is required.

### Retained local evidence

Evidence directory, excluded from the commit:

`app/build/activity-local-save-host-d0a68933-2224-4f7b-a5d3-9f91307a57a8`

Accepted SHA-256 identities:

- State XML:
  `499C35B9F73186841BC443DD426E32935D249E1AE02DA0D6F4DB6D3701E76D6B`
- Room XML:
  `FF5DE3D63C9721AE2FA0A6A7AE01BB39070DA577D373B0D8E0C8CCB8A447193F`
- Sanitized summary:
  `CDEF4075A83EC428523924F060FA4494B1BA629B892B5A65E3424AC447E977E3`

WSL independently verified these hashes, console consistency, the retained invocation,
identical before/after input manifests and all 19 current input hashes: five reviewed
files, five closed implementation inputs and nine supporting inputs. Historical
reports under prior-xml were excluded from this run's results.

Strict UTF-8 decoding and independent bounded privacy scans passed for the console
and both focused XML reports. The runner's scan limit was 16 MiB per artifact.

Retained source identity, manifest correspondence and command records corroborate
the recorded run. They are not independent proof of exact source-to-compiled-binary
or runtime-classpath linkage.

### Established scope and limitations

The accepted evidence supports the exercised unwired local-save core:

- Frozen command identity, context admission and defensive input retention.
- Generation-bound concurrent callers and single-use explicit retry/reconciliation.
- Atomic paired local insertion and exact-repeat preservation.
- Conservative unconfirmed-outcome handling without implicit retry.
- Protected cancellation admission, retained receipts and completion finalization.
- Fake-only notification ordering and stale-feedback suppression.

The session-admission interleavings witness persistence entry immediately before
the unchanged Room adapter call. They do not directly instrument the coordinator's
internal mutex.

This is synthetic host and in-memory Room evidence using the reviewed host SQLite
configuration. It does not establish production business-context provenance, general
Unicode-runtime parity, real scheduling or HTTP transport, backend interoperability
or deployment, physical-device behavior, process-death recovery or production readiness.

No production context issuer, scheduler, transport, activity form or stage-transition
integration was installed.

### Historical generator and commit boundary

The historical generator remains unchanged at SHA-256:

`6511CE6FC55636A4A99F760439436CDBE93F63E78D6F3EDD30454E7CE01D2CAD`

Its original accepted design-input pin remains:

`8CDC85CD9C4BFC099A17726936EFCE67A1C123175A6CC4D98CA35EA0D43A1FA9`

The pre-closeout document hash was:

`7DEC03D6EF726781187928079867002BDC203AE2E476F94CF82FACAF6A6A1C0C`

This documentation-only append does not authorize generator reuse or alteration
of its historical pin.

The intended commit scope remains exactly five files:

1. app/src/main/java/com/agrios/app/data/repository/ActivityLocalSave.kt
2. app/src/test/java/com/agrios/app/core/sync/ActivityLocalSaveStateTest.kt
3. app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityLocalSaveRoomHostTest.kt
4. tools/prepare-reviewed-activity-local-save-source.ps1
5. docs/android-activity-local-save-design.md

Exclude build outputs, XML, logs, retained evidence, execution/correction artifacts,
backups and all unrelated checkout changes. Final read-only commit-readiness review
and separate Git approval remain required.

Production context issuance, scheduling, transport, activity UI submission,
automatic activity retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.
