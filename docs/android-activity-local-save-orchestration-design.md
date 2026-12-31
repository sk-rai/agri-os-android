# Activity local-save orchestration - fake-only design

Design proposal only. Android baseline: 2862c2644b250d23f30a993fe5fb2b4711c2c77b.
Backend read authority: f2554b6378624a6a7cf7ad7626e72f6d582d213f.
Backend merge/deployment/live interoperability remain unestablished.

## Purpose and preserved boundaries

Connect one explicit, frozen form action through context issuance, single-use
preparation and local save. Exercise the composition with fake HTTP and synthetic
persistence/in-memory Room only. No production caller or UI is added by this design.

Closed storage, wire, dispatch, local-save and issuer verification remain closed.
The controller must compose those APIs, not independently reproduce business
normalization, proof verification, ownership, transactions, holds or receipt rules.
No new schema, migration, direct submission, queue drain or backend work is proposed.

Current source authorities:

- [ActivityContextIssuer](../app/src/main/java/com/agrios/app/data/repository/ActivityContextIssuer.kt):
  issue at line 35, invalidate at line 28. It acquires its own fresh lease; the
  controller must additionally bind it to the action's already captured origin.
- [ActivityContextReadApi](../app/src/main/java/com/agrios/app/data/remote/api/ActivityContextReadApi.kt):
  private fake client at line 30 requires a terminal responder. Non-200 bodies are
  discarded before Retrofit buffering, after unchanged protected-401 handling.
- [ActivityLocalSave](../app/src/main/java/com/agrios/app/data/repository/ActivityLocalSave.kt):
  prepare at line 208, save at line 91, retry/reconcile at lines 106-107,
  protected work at line 142 and publish at line 194.
- [SessionExpiryCoordinator](../app/src/main/java/com/agrios/app/core/auth/SessionExpiryCoordinator.kt):
  original state/epoch checks and existing short withCurrentLease guard.

## One operation, one frozen input

Use a per-form, live-process controller, not an application singleton or worker.
Its first explicit start freezes a defensive copy of business fields, canonical
cycle and selected stage-instance IDs, optional expected farmer, coordinator and
captured QueueDispatchLease. An observed form session must agree with that lease.
No caller-supplied farmer, tenant, actor, stage code or default grants authority.

The controller owns one operation identity and one active attempt record. A short
state mutex registers that record BEFORE starting any coroutine or releasing the
first caller. Overlapping calls bind that exact record, not whichever attempt is
current when a mutex or asynchronous operation eventually returns.

Normal start is once-only for this controller. An identical duplicate joins or
returns that existing attempt's result. Different input is rejected as an explicit
input-change/busy condition; it is not ignored and cannot modify a frozen operation.
Terminal failure does not restore IDLE or allow a waiting start call to do new work.
Persisted or uncertain operations cannot be replaced by another controller command.
This is a live-controller guarantee, not global deduplication of independently
created forms, repeated activities on another device or process-restart recovery.

Edits/selection changes and dismissal synchronously invalidate display generation
and hide any feedback. They request cancellation and invalidate the current issuer
outside controller locks. They do not manufacture a replacement operation. A new
activity/form action and its UI policy are outside this slice. No silent reset.

## Pipeline and captured-origin read admission

1. Explicit start registers the frozen action and completion, checks cancellation
   and verifies the captured coordinator/owner/state/epoch and exact FARMER role.
2. Build only the mandatory-terminal fake HTTP client, never an arbitrary client.
   A controller-private ActivityContextReadApi adapter wraps its API. Before every
   delegated get, it requires the issuer's tag to equal the action's original
   coordinator, state and epoch and rechecks the original lease is current.
3. Construct an issuer for this operation and invoke the dedicated context read.
   If replacement occurs before the issuer captures its fresh lease, the wrapper
   rejects that different tag before reaching even the fake HTTP responder.
   The unchanged interceptor supplies the final original-tag admission check.
   Comparing only the returned grant would be too late to enforce this boundary.
4. Require ISSUED and compare the grant origin again to the action's captured
   lease. Require matching explicit cycle/stage selectors and optional farmer.
   Do not loosen the issuer's eleven-field contract or ASCII/code/dependency rules.
5. Invoke ActivityLocalSave.prepare directly, using only that grant's context and
   admission. Retain the returned command in the attempt record before any next
   suspension or cancellation check. Do not wrap preparation in a dispatcher hop
   whose cancelled return could lose a successfully returned command.
6. Recheck cancellation, operation generation and original lease before starting
   command.save(). Retain the exact command before that call; never regenerate IDs.
7. Apply the actual command result or inspect that same command after cancellation.
   The controller never inserts directly, opens an outer Room transaction or holds
   a session/controller lock across prepare, save, HTTP, parsing or awaiting a job.

The fake client is closed in protected cleanup after the read completes/fails;
closing it does not discard a successfully issued runtime admission capability.
The capability's inclusive 60-second monotonic TTL remains measured from request
start and checked at consumption, not extended from controller publication time.
Once prepared, command retry/persistence uses closed local-save rules, not a new read.

## State and explicit follow-up authority

Controller phases describe orchestration, not new durable queue dispositions.

| State | Normal duplicate start | Separately explicit follow-up |
| --- | --- | --- |
| IDLE | First start only | None |
| RESOLVING / PREPARING | Await same attempt | Cancel/invalidate only |
| PREPARED | Await same attempt | Retain exact command if cancellation stops initial save |
| SAVING | Await same attempt | Cancel/invalidate, not another write |
| SAVED_LOCALLY / ALREADY_RETAINED | Return retained result | No new insertion or notice |
| CONTEXT_DENIED / PREPARATION_DENIED | Return same failure | Explicit restart-before-command authority only |
| CANCELLED_BEFORE_COMMAND | Return same cancellation record | Explicit restart-before-command authority only |
| PREPARED_NOT_SAVED | Return same no-write result | Explicit resume of exact command |
| ROLLED_BACK | Return exact failed attempt | command.retry with its retained single-use token |
| OUTCOME_UNCONFIRMED | Return exact uncertain attempt | command.reconcile with retained token, same identities |

Any restart-before-command authority is created only after the prior job actually
finishes, no command was returned, and command.save was never invoked. It permits
one explicit new read/preparation attempt for the same frozen fields and original
lease; duplicates that already joined the old attempt never migrate to it.
Capability consumption may precede a preparation failure. That alone is not a save.
Do not issue this authority merely because a Job was cancelled or a timeout elapsed.

PREPARED_NOT_SAVED applies only when the command exists and save was never invoked.
Explicit resume uses that exact command without another issuer read or identities.
Calling save is not itself proof that the core registered an attempt: cancellation
can reject at its initial checks. Obtain actual core state after the work exits;
only an unchanged PREPARED command with no registered attempt may use explicit resume.
No generic controller retry token may override core tokens.

retry, reconcile, resume and restart are distinct methods with distinct one-use
authority tied to the current operation/attempt and original owner. Register an
explicit follow-up atomically before launching it. Calls with consumed/stale/foreign
authority reject. A normal start or a waiter can never initiate these operations.
Session replacement prohibits all original-owner follow-up. Retained work remains
held according to existing rules; no owner adoption, backfill or identity replacement.

## Cancellation ownership and actual outcomes

Use one explicitly controller-owned supervised job per admitted attempt, plus an
unparented completion containing its sanitized terminal record. Register both before
launch. Cancelling an individual await cancels that wait only, never the shared job,
completion, fake read or another caller. The awaiting coroutine propagates cancellation.
An explicit cancel/dismiss/lifetime-close requests cancellation of the owned job.
There is no automatic launch from construction, observation, timeout or recomposition.

The work coroutine propagates CancellationException after protected terminal
bookkeeping. Its completion records the outcome for other waiters without converting
its own cancellation into apparent success. No raw exception enters feedback.
Failure/fatal control flow must not strand completion waiters; preserve control flow
after bounded local bookkeeping. Do not swallow fatal errors as business rejection.

| Actual boundary reached | Required action |
| --- | --- |
| Before any read | No request, IDs or save |
| During context read | Propagate cancellation, close bodies/client, invalidate grant publication |
| Capability consumed, no command returned | No save occurred; wait for actual preparation exit before explicit restart authority |
| Command returned, save never invoked | Retain PREPARED_NOT_SAVED; no automatic save/resume |
| Save invoked but cancellation observed before protected admission | Recover core's actual no-write result; do not infer it from wall-clock timing |
| Protected save admitted, including waiting for its session mutex | Cancellation may still be followed by commit; wait for retained core outcome |
| Insert returns successfully before cancellation | Preserve receipt and notification-attempt state; never mark rollback or unknown solely for cancellation |
| Persistence throws without successful return | Preserve OUTCOME_UNCONFIRMED unless core supplies explicit rollback proof |
| Existing committed receipt after dismissal/session change | Keep internal result; hide feedback; never delete or retry |

Supply a nonblocking controller-owned phase witness via prepare's existing phase
argument. Record REGISTERED before any optional test suspension, correlated to the
exact controller/core attempt. A call-planned or save-invoked flag is not this witness.
After command.save throws CancellationException, perform protected local bookkeeping
and inspect that exact command after the owned call exits. Only if its actual state
is already terminal (SAVED_LOCALLY, ALREADY_RETAINED, ROLLED_BACK or OUTCOME_UNCONFIRMED)
may the controller call its normal save() to retrieve that finalized outcome under
the original lease. This replay cannot initiate a write because the same attempt
is already complete and no follow-up is admitted concurrently. It is NOT retry or
reconcile. Never call save() as an observation when state is PREPARED or SAVING.
An actually PREPARED command after call exit, without REGISTERED/receipt, remains
PREPARED_NOT_SAVED and needs explicit resume. Any inconsistent/unobservable state,
auth replacement or fatal failure retains the command and any retainedReceipt(),
marks observation unavailable and blocks new writes. Never substitute a command or
claim rollback from missing observations. The core finishes a registered shared
attempt before propagating cancellation; test this composition without changing it.

No extra NonCancellable region spans a network call or full issuer/preparation work.
Only existing core protected persistence and short controller terminal/cleanup work
are protected. An external timeout is an observation limit, not proof of cancellation,
transaction rollback or safe replacement. Dismissal detaches display immediately but
the controller retains its command/job until terminal bookkeeping is observed.
Live-process receipt retention is not process-death durability; that remains deferred.

## Accurate, lease-bound feedback

Feedback is immutable sanitized enums/booleans and fixed text, not grants, JWTs,
canonical payloads, raw errors, retry tokens or retained entity objects.

| Actual outcome | Permitted feedback |
| --- | --- |
| Newly INSERTED / SAVED_LOCALLY | Saved locally; pending sync. Not confirmed by server. |
| ALREADY_RETAINED | Already saved locally. Sync status is not confirmed here. |
| DEFINITELY_ROLLED_BACK | Not saved locally. Explicit retry required. |
| OUTCOME_UNCONFIRMED | Local save outcome not confirmed. Do not create another activity. |
| Context/preparation denied | Unable to save this activity. Nothing was submitted. |
| Cancelled/stale/dismissed | No success projection; preserve internal result |

Pending sync describes the initial local queue intent, not a scheduled job or a
promise of automatic transmission. This slice starts no scheduler/dispatch. Later
status must not be inferred from a historical receipt. In particular, ALREADY_RETAINED
may refer to held or already synchronized work and must never imply PENDING.
Never say submitted, synced, server-confirmed or scheduled based on local success.
Fake notification failure cannot undo a saved receipt or authorize a second insertion.

For a command outcome, use unchanged command.publish(outcome, callback). Inside its
already lease-guarded callback take only the controller's short state lock, compare
exact operation, active attempt and display generation, then publish fixed feedback.
For pre-command failures, use original coordinator.withCurrentLease and then the
controller lock. Never call publish/session APIs while holding the controller lock.
Callbacks must not suspend, reenter commands or invoke arbitrary external code.
No reverse controller-lock -> command/session-lock path is permitted.

Every invalidate/new display generation clears prior feedback immediately. An older
success OR failure cannot overwrite a newer display state. A fake render/read gate
also requires observed owner/state/epoch to match the original lease and coordinator
recovery state to remain admissible. No cached success may reappear after replacement,
even if terminal delivery wins the race with observed auth delivery. Both delivery
orders must be tested. No Compose or full Home lifecycle claim is made in this slice.

## Fake-only composition and side effects

The future factory requires the existing mandatory terminal fake HTTP responder.
No public overload accepts a production client, arbitrary Retrofit builder or generic
repository. Synthetic persistence may be injected for state tests; the Room test uses
the unchanged ActivityLocalRoomPersistence and verifier against in-memory Room.
No production database composition or globally installed issuer is introduced.
The read adapter has only GET; notification is absent or a fake recorder, never a
scheduler, worker or dispatch trigger. Neither success nor failure calls direct HTTP
submission, ActivityBatchDispatch, SyncManager, WorkManager or a stage writer.

Existing protected-401 auth invalidation and departure protection remain permitted.
They are not issuer-created activity writes. A stale 401 cannot invalidate a replacement
session. No broad no-write claim may conceal these accepted protective operations.

## Proposed future source scope - five files

1. app/src/main/java/com/agrios/app/data/repository/ActivitySaveOrchestrator.kt
   Fake-only operation lifecycle, bound read adapter, controlled follow-up and feedback.
2. app/src/test/java/com/agrios/app/core/sync/ActivitySaveOrchestratorTest.kt
   Fake HTTP/persistence, deterministic gates, session and cancellation regressions.
3. app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivitySaveOrchestratorRoomHostTest.kt
   In-memory paired storage and exact tuple/identity preservation regressions.
4. tools/prepare-reviewed-activity-orchestration-source.ps1
   Future source-only operator generator; no execution/build/Git actions.
5. docs/android-activity-local-save-orchestration-design.md
   This design, future source notes and separately accepted evidence closeout.

If these guarantees require changing a closed API or expanding scope, stop and return
the specific gap for review. No implementation is authorized by this proposal.

## Required focused regression plan

- Zero constructor/observer requests; one context read, one capability consumption,
  exactly two IDs and one persistence invocation for one successful explicit operation.
- Exact method/path/tag/headers through actual terminal fake HTTP, no sockets/retry,
  replacement before issuer lease capture rejected before responder admission.
- Duplicate starts during resolve, prepare and save join the same attempt. Different
  drafts reject. Context failure, rollback and uncertainty leave waiting callers bound
  to the first result; no implicit restart/read/write/notice follows.
- Capability expiry, invalidation, copied-context admission, failed preparation after
  consumption and original-owner comparison preserve the closed issuer rules.
- Each cancellation row above, including cancelled waiter vs cancelled owned job,
  prepare-return capture, cancellation requested during protected session-lock wait,
  successful insertion followed by cancellation and receipt-notification races.
- Explicit restart-before-command, prepared-command resume, rollback retry and uncertain
  reconciliation are distinct, single-use and same-input/identity. No token substitution,
  replacement account, obsolete waiter or repeated tap can admit another attempt.
- Auth-first/result-first, tenant/user/epoch replacement, dismissal and late success/
  failure suppress feedback. Receipt remains retained internally when feedback rejects.
- Exact SAVED_LOCALLY, ALREADY_RETAINED, ROLLED_BACK and OUTCOME_UNCONFIRMED feedback;
  notification failure does not change saved status or run persistence twice.
- Real coroutine timeout, distinct injected request/storage failure, bounded interleaving
  witnesses and protected gate/job cleanup; no sleep-based inference or indefinite waits.
- In-memory Room: exact original owner/farmer/cycle/stage/code, empty dependencies, two
  immutable IDs and paired PENDING storage after initial save; raw before/after snapshots
  for exact repeat/rollback/uncertainty and unchanged unrelated tables/queue records.
- Retained held/synchronized exact repetitions do not become pending, receive another
  notice or start dispatch. Do not replace precise state assertions with any-held checks.
- Issuer failures produce no business pair; permitted current/stale protected-401
  behavior remains intact. No production scheduling, direct/fallback submission or
  stage-transition hook is invoked.

Method counts, exact file identities and runner safeguards require source review.
Execution remains separately gated: exact new-class filters only, offline synthetic
host setup, retained console/XML/hashes, bounded privacy scans and no automatic retry.
No previously closed suite, migration, emulator/device or backend database is reopened.

## Next gate

Return this design to WSL for independent read-only review before source authoring.
No tests, builds, application modules, database operations or Git mutations are
authorized. No cleanup of earlier retained cases/evidence is authorized.

Production installation, networking, scheduling, activity UI submission, automatic
retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Authoritative cancellation and outcome review corrections

This section supersedes earlier descriptions of worker completion, explicit-follow-up
observation and operation feedback wherever they differ. It is design only. The same
five-file scope and all closed APIs remain unchanged. Source authoring remains paused
until independent read-only acceptance of these clarifications.

### Completion when a worker never enters

Register a fully initialized attempt record and unparented shared completion before
launching anything. The record includes operation and attempt identity, follow-up kind,
original command/outcome references if present, a cancellation-request flag, an atomic
entry marker and an exactly-once terminal slot. Do not depend on coroutine-body finally
to resolve every registered completion.

Construct the owned worker with LAZY start. Install its independent invokeOnCompletion
fallback BEFORE calling start or otherwise permitting entry. Installing on an already
cancelled job must safely execute the same fallback immediately. Record any cancellation
requested between attempt registration and job attachment, and apply it before start.
No work may start through an attachment path that omits the handler. Merely registering
the attempt must not launch an additional coroutine as a fallback.

The worker marks ENTERED as its first action INSIDE its protected try/finally structure,
before any suspension, HTTP, preparation or persistence. The synchronous completion
handler distinguishes NEVER_ENTERED from ENTERED using atomic per-attempt state:

- NEVER_ENTERED: finalize a fixed cancelled-before-entry attempt result. For an initial
  operation this proves no read/preparation/save occurred. For a follow-up it proves
  only that THIS worker did nothing; preserve the previous command, outcome, core token
  and operation uncertainty. Never relabel the whole operation as no-write.
- ENTERED with an existing terminal record: preserve it unchanged, including receipts.
- ENTERED without a terminal record after job completion: complete with a fixed
  observation-unavailable record retaining the same command/receipt references.
  Do not infer rollback or initiate a query/replay/save from this handler.

Both ordinary terminal bookkeeping and the fallback use one compare-and-set terminal
slot. Only its winner completes the shared deferred. Late losers cannot overwrite any
retained command, receipt, finalized outcome or uncertainty. Every registered waiter
must eventually observe a terminal attempt record even if the worker never executes.
Cancelling a waiter affects that await only and cannot cancel the shared deferred.

The handler is synchronous, bounded and non-suspending: no coroutine Mutex acquisition,
session guard, HTTP, core method, external callback, blocking wait or new job. It must
not depend on a cancelled dispatcher/scope to run. Controller display updates remain
separately generation/session gated; completion is not publication authority.
Cancellation/fatal control flow remains observable on the owned job and is not recast
as business success just because waiters receive a sanitized terminal record.

### Explicit follow-ups: core entry and controller authority are separate

Each resume, retry, reconciliation or restart has its own controller attempt identity
and terminal record. A controller authority is consumed when that explicit request is
registered, not when the core eventually accepts it. It never becomes reusable merely
because the worker was cancelled before entry or before core registration.

Before a core follow-up call, retain the previous exact command, last observed core
outcome and core token as the baseline for that controller attempt. The existing phase
callback must identify which controller attempt is currently invoking the core and
record a FRESH REGISTERED witness for that attempt, before optional test suspension.
Do not reuse a previous attempt's witness, token, SAVING observation or receipt as proof
that a new attempt registered. Serialize follow-ups so two invocations cannot share a
witness window. Ordinary duplicate starts/waiters remain bound to their original record.

The core performs cancellation/lease checks before registering retry/reconcile work.
Cancellation after a call is planned or invoked can therefore leave its previous
terminal outcome AND core retry token intact. The observation rules are:

| Current controller attempt evidence | Required interpretation |
| --- | --- |
| Worker never entered | This follow-up did not run; preserve prior operation evidence |
| Entered, no fresh REGISTERED, previous core outcome/token still current | New core registration not established; retain the prior outcome/token without claiming it is a new result |
| Resume, no fresh REGISTERED, unchanged PREPARED command, no receipt | No save attempt established; preserve exact prepared command for explicit future resume |
| Fresh REGISTERED and actual terminal core state after owned call exits | Observe this attempt's finalized result under the existing original-lease rules |
| Conflicting/missing observations, active SAVING or changed ownership | Preserve references, mark observation unavailable, block new writes |

No normal save replay is allowed to observe a PREPARED/SAVING command. Following
retry/reconcile, a previous terminal outcome may be retained as baseline evidence but
must never be reported as the cancelled new attempt's completion result. If a guarded
normal save() is used to retrieve an already-terminal result, correlate its outcome
identity/attempt/token against the retained baseline and fresh registration witness.
Require a fresh result for a fresh core attempt; otherwise fail observation closed.

After a cancelled non-registered follow-up, the consumed controller authority stays
consumed. Do not manufacture a new core token or automatically launch/rearm anything.
The user must separately request fresh controller authority, after the prior job has
actually completed and the unchanged core outcome/token and original lease have been
checked. That authority may reference the still-valid original core token; this is
NOT reuse of an already-consumed core token. If registration consumed it, only the
new actual core outcome's token can authorize further work. If token validity cannot
be established, deny the request rather than probe by attempting a write.

Cancelling a resume before registration preserves the existing prepared command.
Cancelling retry or reconciliation before registration preserves the previous failed
or uncertain result. After registration, classify the new actual transaction outcome,
but apply the operation-level evidence rules below before feedback or further authority.
No follow-up allocates replacement activity/event IDs or changes frozen content.

### Operation uncertainty outlives an individual attempt's rollback

Maintain TWO distinct layers:

1. Latest controller/core attempt result, including whether the intended core attempt
   registered, its own rollback/receipt, diagnostic and token.
2. Operation-level retained evidence for the same immutable activity/event pair:
   known saved/retained receipt, or unresolved possible earlier persistence.

An unconfirmed save, or unavailable observation after possible persistence, sets an
operation-level unresolved flag. This flag is sticky across cancellation, definite
rollback of a later transaction, session/display invalidation and failed observation.
A later rollback proves only that later transaction did not insert; it cannot negate
an earlier possible commit. A new controller/form or replacement ID cannot clear it.

Only authoritative INSERTED or exact ALREADY_RETAINED evidence from the reviewed
same-identity persistence boundary resolves uncertainty. Preserve the corresponding
receipt and paired proof. A GET success, failed lookup, token, timeout, no fresh
REGISTERED witness, latest-attempt rollback or absence of notification is not resolution.
Receipt-based resolution remains local-storage evidence, never server confirmation.
Once known saved/retained, no additional persistence attempt is permitted by this
controller; duplicates return that result and stale completions cannot regress it.

| Prior operation evidence | Latest attempt evidence | Operation disposition / feedback |
| --- | --- | --- |
| No unresolved persistence | Definitive rollback/no-write | Not saved locally; explicit follow-up only |
| Unresolved possible commit | Cancelled before registration | Still unconfirmed; prior evidence and core token retained |
| Unresolved possible commit | New attempt ROLLED_BACK | Still unconfirmed; distinguish this attempt's rollback |
| Unresolved possible commit | Request/storage/observation failure | Still unconfirmed; no replacement operation |
| Unresolved possible commit | Exact ALREADY_RETAINED | Known already saved locally; no pending-status inference or notice |
| Unresolved possible commit | Authoritative INSERTED | Known saved locally; initial pending intent, not server confirmation |
| Known saved/retained | Cancelled caller or disqualified display | Preserve receipt internally; suppress feedback as required |

In particular, never display Not saved locally while any earlier possible commit
remains unresolved. Use Local save outcome not confirmed. Do not create another
activity. Report the latest rollback only as attempt-specific diagnostic information,
not as a reversal of the operation's possible committed history.

If a failed reconciliation yields a new core ROLLED_BACK outcome/token while operation
uncertainty remains, any later user action is STILL operation-level reconciliation.
The controller maps that explicit intent to the closed core's method required by its
actual latest state: core.reconcile for OUTCOME_UNCONFIRMED, core.retry for ROLLED_BACK.
Use ONLY that state's current token, unchanged command/identities and original lease.
This adapter mapping does not silently retry, change the core's state machine or
claim that earlier uncertainty was resolved. The explicit action must disclose that
it is resolving the same unconfirmed operation; no generic Retry creates a new one.
If the latest core state/token is unavailable, block until separately designed recovery.

### Additional deterministic regression requirements

- Gate between attempt registration and the worker's FIRST body instruction. Cancel
  there and require the independent fallback to finalize exactly once, release all
  duplicate waiters within a bound, propagate cancellation and perform zero fake HTTP,
  preparation, ID allocation, persistence or notification actions.
- Test cancellation before job attachment, already-cancelled lazy job at fallback
  installation, normal completion racing the fallback and cancellation of one waiter.
  Preserve any pre-existing command/outcome/receipt in follow-up variants.
- Independently test resume, retry and reconciliation cancellation (a) after controller
  authority consumption but before core registration, and (b) after a fresh REGISTERED
  witness. Assert exact invocation count, baseline vs new outcome identity, actual core
  token validity, consumed controller authority, original claims/IDs and no auto rearm.
- A later explicit authority request may reference a truly unspent prior core token
  only after the cancelled attempt is complete; old waiting callers do not migrate.
  Reject stale/foreign/spent controller and core tokens, including account replacement.
- Synthetic Room persistence must actually commit the original immutable pair and then
  deliberately report UNCONFIRMED. First prove that pair exists independently. Perform
  explicit reconciliation cancelled before protected admission and another returning
  definite rollback for ITS transaction. Assert operation uncertainty persists, exact
  original rows/IDs remain unchanged, and feedback never claims Not saved locally.
- Finally reconcile the same pair through the real closed Room adapter. Require exact
  ALREADY_RETAINED receipt, independent paired snapshots/proof, no second insertion or
  notification, no context read/ID replacement and uncertainty resolved only then.
- Include an uncertainty case where original persistence did not commit, then later
  authoritative INSERTED resolves it. Distinguish this from assuming every unconfirmed
  result means the pair exists. Use bounded entry witnesses and protected cleanup.

No closed API/source, backend contract, schema, worker or UI change is authorized.
Return this amended design for read-only review. No source authoring or execution yet.
Production installation, networking, scheduling, activity submission, automatic
retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Source-only orchestration checkpoint

The accepted design pin for this historical generator is
0E52D52B0BE6F76BC03046FDE1CB8EC63BD052CD906C14E2AA1F36719070034C.
Android baseline remains 2862c2644b250d23f30a993fe5fb2b4711c2c77b.
This checkpoint authors only the bounded five-file scope; no execution is claimed.

The fake-only controller requires a mandatory terminal HTTP responder and has no
production client/factory, worker, scheduler, UI or direct submission path. It wraps
the closed issuer's read with captured-original-origin admission before delegation.
It composes the unchanged preparation, persistence, receipt and publication APIs.

Each controller owns one frozen operation and supervised lazy attempts. A synchronous
completion handler is installed before start and releases never-entered waiters.
Normal start is once-only; distinct explicit authority methods admit restart, resume,
retry or operation reconciliation. Controller authority consumption and fresh core
REGISTERED witnesses are separate. Lost observations fail closed, not as rollback.

Operation-level uncertainty survives later cancelled/rolled-back reconciliation.
Only INSERTED or exact ALREADY_RETAINED receipt resolves it. The controller maps
reconciliation to the actual current core token/state without replacing identities.
Feedback is fixed, lease/generation-bound and cannot claim submission or server
confirmation. An already-retained operation is not assumed to be pending sync.

Regression sources use terminal fake HTTP, synthetic persistence and in-memory Room
with plain android.app.Application. They are authored methods, not executed evidence.
No compiled binary linkage, backend interoperability, process restart, deployed
contract, Compose lifecycle or production readiness is established by source review.
All completed storage/wire/dispatch/local-save/issuer verification remains closed.

Next gate: independent read-only WSL source review. Execution requires separate
approval with exact new-class filters, offline host guard and retained evidence.
Do not rerun this generator or modify the accepted historical closed generators.
No staging/commit/push is authorized at this checkpoint.

Production installation, networking, scheduling, activity submission, automatic
retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

### Authoritative source-review corrections

New identical start callers bind the currently registered controller attempt, including
recovered success. Tickets already returned to earlier callers remain bound forever to
their original attempts. No duplicate read/write/ID/notification is started by lookup.
This supersedes historical wording that every new start must return first.ticket.

Fresh core registration blocks controller write authority until that exact attempt's
finalized outcome is correlated. Unavailable observation preserves historical outcomes
only for diagnostics and retains the command/uncertainty; it cannot authorize using a
previously consumed token. Both authority creation and admission fail closed. No new
recovery bypass is installed; only valid current evidence could remove that block.

The lazy worker's completion fallback remains installed before start/cancellation.
Pending cancellation or explicit start is applied BEFORE exposing the joinable job.
Thus worker observers cannot accidentally start cancelled-before-entry work via join.

Regressions cover duplicates after each successful explicit follow-up, unavailable
fresh-core observation, cancellation with an attachment-time worker joiner, exact
Authorization/coordinator/epoch checks, explicit issuer-capture and rejected-origin
witnesses (not authentication-read counts), stale failure/dismissal in both delivery
orders and full typed preservation of a separately seeded unrelated queue row.
All five files remain source-only and require independent review before execution.

## Accepted focused orchestration host evidence

This closeout supersedes historical source-only, pending-review and unexecuted-test
wording for this five-file tranche. Historical text remains provenance rather than
current execution instructions. No further testing or source correction is requested
by the independent retained-evidence acceptance.

WSL independently accepted exactly 31 ActivitySaveOrchestratorTest methods and
11 ActivitySaveOrchestratorRoomHostTest methods: 42 tests, zero failures, errors
or skips. The accepted review confirmed all 26 current input hashes, identical
before/after manifests and clean bounded privacy scans.

Retained local evidence directory:
app/build/activity-orchestration-host-7b2741c6-5a7d-42ec-932d-f9dce9129bed

Retained SHA-256 identities:

- ActivitySaveOrchestratorTest XML:
  CDE052219D1BB39FD3C1C08858446FAAFF943E28C2D2530011C230DD150BB591
- ActivitySaveOrchestratorRoomHostTest XML:
  9C74F758151F3B34144B2CB5969AAD24133398BBCC41E3AB4022402E72CE528E
- summary.txt:
  958A8F5841C40ABFBB942059A2FACA750977091EB9EF5D02ED961C66CB85FE04

The retained runner summary records Gradle exit code zero, exact-class offline host
execution, unchanged five reviewed/twelve closed/nine supporting inputs, strict UTF-8
and zero bounded privacy matches across console and XML with a 16777216-byte per-file
ceiling. XML test results alone do not establish execution flags or unchanged input
hashes; the separate invocation and manifests are retained for that review.

Evidence supports the exercised fake-only context-to-preparation-to-local-save
composition, frozen input, original-owner admission, duplicate-call binding and
current recovered results, single-use follow-up authorities, lazy-worker cancellation
fallback, fresh core-registration observation, sticky operation uncertainty and
same-identity reconciliation. It also covers lease/generation-bound success and
failure feedback, preserved receipts, and synthetic paired storage with an independently
seeded unrelated queue row. It does not authorize actual submission or scheduling.

Limits: focused synthetic JVM and in-memory Room evidence only, using fake terminal
HTTP and plain android.app.Application. Retained source/method identities are not an
independent attestation of exact compiled-binary/runtime linkage. No production
installation, real HTTP/backend interoperability, full UI/Compose lifecycle, device
behavior, process-death recovery, deployed backend availability or production readiness
is established. No general Unicode parity claim is added.

The historical source generator remains unchanged, including the accepted original
design pin 0E52D52B0BE6F76BC03046FDE1CB8EC63BD052CD906C14E2AA1F36719070034C.
Do not rerun it against existing targets. This post-evidence documentation append is
intentionally separate from its pre-execution documentation template. All previously
closed storage, wire, dispatch, local-save and context-issuer suites remain closed.

Exact final commit-readiness scope:

1. app/src/main/java/com/agrios/app/data/repository/ActivitySaveOrchestrator.kt
2. app/src/test/java/com/agrios/app/core/sync/ActivitySaveOrchestratorTest.kt
3. app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivitySaveOrchestratorRoomHostTest.kt
4. docs/android-activity-local-save-orchestration-design.md
5. tools/prepare-reviewed-activity-orchestration-source.ps1

Next gate: independent read-only final scoped diff and commit-readiness review before
separately authorized staging, commit and push. Exclude app/build, retained console/XML,
evidence, backups and every unrelated checkout change. No cleanup is authorized.

Production installation, networking, scheduling, activity submission, automatic
retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.
