# Restricted activity production integration - design only

Android baseline: 755ed0de12384648698587c73cabcdc62a74c88c.
Backend context contract: f2554b6378624a6a7cf7ad7626e72f6d582d213f.
Backend queued CREATE authority remains ee522f68ce68fa18d88b729accda73160ab24c48.
Commit identity is not merge, deployment or live-interoperability evidence.

This proposal does NOT enable production behavior. It specifies how separately
approved application integration could use the reviewed local-save pipeline while
outbound scheduling/transport and stage transitions remain independently blocked.
No source implementation, build, test, database, live GET or Git operation is authorized.

## Objective and explicit first boundary

One explicit Save locally action for a directly owned self-farmer, server-existing
ACTIVE cycle and explicitly selected actual ACTIVE stage instance. Capture one
observed session and immutable draft, obtain fresh restricted context, consume once,
freeze identities/wire and persist only through the reviewed paired local-save store.

The context GET requires connectivity. This is NOT offline-first context admission:
if the fresh read cannot complete, do not queue a speculative activity or trust cache.
Once a command is prepared, explicit same-command local persistence/reconciliation
does not require a new context GET and remains governed by the original lease.
Backend write-time authorization still determines eventual acceptance.

No POST, direct/fallback activity request, batch dispatch, WorkManager schedule,
automatic drain/retry, queue repair, stage creation/transition or Home restore follows
local save. Notice is null, not a disguised scheduler. The user must be told automatic
activity synchronization is not enabled in the first local-save-only integration.

## Current source observations, not new authority

- [DynamicFormScreen](../app/src/main/java/com/agrios/app/ui/dynamicform/DynamicFormScreen.kt),
  lines 338 and 380: both activity action guards remain closed. The generic payload
  path filters null/blank values and calls profile normalization; do not route activity
  wire through it or remove either guard as an integration shortcut.
- [AppNavigation](../app/src/main/java/com/agrios/app/ui/navigation/AppNavigation.kt),
  activity routes near lines 326-399: cycle ID and stage CODE are carried today, not
  an explicit stage-instance UUID. They are insufficient for restricted admission.
- [StageActivitiesScreen](../app/src/main/java/com/agrios/app/ui/cropcycle/StageActivitiesScreen.kt),
  line 151: first-match code lookup and ACTIVE/IN_PROGRESS/STARTED fallback are read
  presentation policy, not selection or permission for this new write boundary.
- [DynamicFormRenderer](../app/src/main/java/com/agrios/app/ui/dynamicform/DynamicFormRenderer.kt),
  number branch near line 137: character filtering can remove a minus/exponent rather
  than reject it. Do not reuse this transformation for activity decimals or GPS.
- [ActivitySaveOrchestrator](../app/src/main/java/com/agrios/app/data/repository/ActivitySaveOrchestrator.kt):
  private constructor and fake() deliberately require terminal fake HTTP. This is
  not a production networking port. Never implement its responder by forwarding HTTP.
- [ActivitySubmissionCoordinator](../app/src/main/java/com/agrios/app/core/sync/ActivitySubmissionCoordinator.kt)
  has the old direct/IOException-fallback path; it is not reused or reactivated.
- [OfflineCropSyncRepository](../app/src/main/java/com/agrios/app/data/repository/OfflineCropSyncRepository.kt)
  generic activity enqueue does not create reviewed immutable proof; do not use it.
- [OwnershipContainment](../app/src/main/java/com/agrios/app/core/sync/OwnershipContainment.kt)
  remains unchanged. Do not globally unblock ACTIVITY, assisted writes or stage actions.

Unrelated dirty checkout changes are neither reviewed nor included by this proposal.

## Production composition requires a separately reviewed seam

Preferred approach: extract the reviewed orchestration algorithm into one internal
ActivitySaveEngine. Keep ActivitySaveOrchestrator.fake as a fake-only facade which
constructs that engine exclusively with the terminal fake client. Add a separate
RestrictedActivitySaveFactory for the real restricted GET and local Room composition.
Do not copy the algorithm into two independently maintained production/fake controllers.
Do not widen fake() with a production flag, arbitrary OkHttpClient or generic URL.

The common engine accepts only a narrow internal context-read session factory, whose
implementations own API construction and closure. Both keep the captured-origin
adapter BEFORE delegated reads. Production construction must be private to the
restricted factory and pinned backend origin. No client override from form values,
remote configuration, navigation, WebView or dependency data is permitted.

The production read client must retain mandatory QueueDispatchLease tagging, original
DAO/coordinator ownership, existing AuthInterceptor/protected-401 handling, no redirects,
no connection retry, no caching/conditional reuse and a 15-second call bound. Non-200
bodies are discarded before Retrofit buffering, after protected-401 handling, as in
the reviewed fake composition. Successful streaming uses the unchanged bounded strict
eleven-field response parser. No general cycle DTO supplies missing authority fields.

Production local persistence uses ActivityLocalRoomPersistence plus QueuedActivityStore
with the accepted ActivityWirePreparation verifier, bound to the application's exact
database/session coordinator. This does not install that verifier into global recovery
or departure/quarantine configuration. No new outer Room transaction/session lock.
The operation's notification is null, so insertion cannot schedule or transmit.

This extraction is a REAL source change to the fake facade, not already-covered
production behavior. It needs independent source review and compatibility evidence.
Historical 42-test acceptance remains historic. Any rerun of those exact methods for
the extraction requires separate approval; never broaden the filter implicitly.
Preserve the historical closed generator and design pins rather than rewriting history.
If behavior cannot be preserved within this seam, stop for a scope decision.

## UI entry and actual stage-instance selector

Prefer a dedicated restricted draft route/screen, not a fork through generic dynamic
form submission. The existing legacy activity_log route stays blocked. A future source
review must freeze its exact new route name, typed selector and modified file scope.

Carry canonical cycleId and stageInstanceId from an explicitly selected actual stage
object. Stage code is a display hint only; no inferred active stage, find-by-code first
match, template/definition UUID or alias can fill a missing instance ID. Reject missing
or malformed selectors locally without a context request. Duplicate instance IDs or
ambiguous read projections disable the restricted action, not pick the first row.

Recommendations may prefill permitted business strings but cannot choose ownership,
stage identity/code, dependencies or dispatch state. Existing stage/cycle read screens
and their assisted visibility are not changed into self-write authorization checks.
Backend context response must independently match the selected cycle/instance, original
tenant/actor, SELF/FARMER/ACTIVE contract and optional expected-farmer selector.

New entry requires an explicitly observed current authenticated FARMER lease. Do not
switch persona, adopt a replacement login or fall back to assigned/admin visibility.
Navigation IDs are selectors, not permissions. A forged/stale route still reaches no
write without the fresh server context and unchanged local lease checks.

Do not pass JWTs, grants, core/controller authority tokens, full payloads or receipts
through route arguments, SavedStateHandle or rememberSaveable. Keep only non-authority
selector IDs where needed; drop session-scoped business prefill/display on replacement.

## Dedicated lexical draft adapter

Use a closed typed raw-string draft model. Never use Map<String, Any?> plus toString(),
Double/Float serialization, profile payload normalization or generic blank filtering.
Unknown fields and wrong runtime types fail before work is admitted. Core preparation
remains authoritative for canonical business strings, decimals, limits and wire shape.

- Bind only the reviewed business payload keys, excluding owner/farmer/cycle/stage,
  activity/event identity, currency, metadata, dependencies and wire/proof overrides.
- Preserve entered numeric text exactly. Keyboard hints are not validators. Do not turn
  -1 into 1, 1e3 into 13, commas into periods or localized digits into ASCII silently.
- Explicitly empty optional controls map to null by a field-specific rule. Free-text
  whitespace, empty strings and null remain distinct; do not trim all strings.
- Do not infer dates after the tap. If today is offered, it must be visible and captured
  in the frozen draft. Freeze all fields for the operation and every later follow-up.
- Currency is locked/displayed as INR; the closed producer inserts it explicitly.
- Dependencies remain empty. No queued stage/cycle creation or implicit stage START.
- No automatic GPS/sensor conversion is introduced. Raw canonical decimal strings may
  be explicitly entered/confirmed; sensor rounding/sign/precision needs separate design.
- ASCII-only normalization remains the default supported profile. Keep unsupported
  Unicode visible with a fixed validation explanation; never strip/transliterate it or
  broaden the fixture-only NFC mappings into general production support.

The dedicated screen must use lexical controls that do not apply the existing numeric
filter. Any reuse of visual components must exclude transforming/boundary behavior.
Schema options, local estimates, recommendations and product labels confer no server
authorization or promise of later traceability/economic acceptance.

## Controller lifecycle, duplicate actions and explicit recovery

Retain one engine/controller per form action in a session-keyed ViewModel/runtime holder,
not a recomposition-created object. Keep its controller-owned job and immutable command
through configuration changes. Cancelling a UI await must not cancel shared work or
launch another attempt. Explicit dismissal invalidates display immediately and requests
owned-job cancellation; protected local work may still commit and must be observed.

No automatic start on mount, observer, account change, timer, reload or recomposition.
First Save locally freezes input before launching. During work the draft is read-only.
New identical taps bind the current registered attempt; old tickets keep their original
attempt. Different inputs cannot replace a prepared/saved/uncertain operation.

Restart-before-command, same-command resume, rollback retry and operation reconciliation
remain distinct explicit actions using the engine's current single-use authority.
Never manufacture permission from UI booleans or directly construct core tokens. Missing
fresh registration/observation blocks authority, not a reason to probe by writing.
Sticky uncertainty survives later cancellation/rollback until INSERTED or exact retained
evidence resolves the SAME identities. No New activity action bypasses unresolved work.

Current guarantees are live-process/controller-local, not process-global deduplication.
ViewModel retention alone does not solve process death, navigation recreation, two
windows or losing an unconfirmed command before the UI acknowledges it. Production
enablement remains BLOCKED until a separately reviewed owner-scoped operation-anchor/
recovery policy establishes how a recreated entry discovers or conservatively blocks
prior unresolved work without reconstructing proof or allocating replacement identities.
Do not silently add a schema, durable capability, global scan, automatic replay or
rememberSaveable command to claim this is solved. This is a rollout prerequisite,
not an authority bypass within the source-only/isolated integration slice.

## Feedback and form completion

Use enum-to-fixed-string mapping, not DynamicFormScreen's generic Saved!/onSuccess path.
No automatic pop-back or field clearing on an unconfirmed/rolled-back/cancelled outcome.

| Operation evidence | Feedback/action |
| --- | --- |
| New INSERTED receipt | Saved locally; pending sync. Not confirmed by server. Automatic activity sync is not enabled. |
| Exact ALREADY_RETAINED | Already saved locally. Sync status is not confirmed here. |
| Definitive no-write, no earlier uncertainty | Not saved locally. Explicit same-operation follow-up only. |
| Any unresolved possible commit | Local save outcome not confirmed. Do not create another activity. |
| Context unavailable or invalid input | Unable to save this activity. Nothing was submitted. |
| Replaced session/dismissed/stale callback | No result panel; retain internal proof/receipt as applicable. |

Pending is an initial local intent, not a scheduled job or current queue-status read.
No receipt is server confirmation; no economics/timeline update may pretend it is.
Local-save failure must not fall through to direct HTTP or generic enqueue.

Every callback AND render/read uses original owner/state/epoch and display generation.
Auth-first and result-first success/failure orders, dismissal, new epoch for same owner
and late notification must all suppress stale feedback. Never expose previous-owner
draft or result after a login change. Existing protected-401 invalidation/departure
protection remains permitted and must not be described as an issuer business write.

## Independent gates - no hidden enablement

Keep separate controls, all default off and requiring their own approval:

| Gate | What it may authorize | What it does not authorize |
| --- | --- | --- |
| Runtime source/composition | Restricted GET + local-save construction, uninstalled | App entry, real calls or outbound activity |
| Isolated form integration | Fake adapters and synthetic Room/UI verification | Production route or backend access |
| Production local-save entry | Separately approved explicit read/local commit only | Scheduling, dispatch, server-confirmed UX |
| Activity outbound transport | Reviewed frozen-wire activity dispatch only | Automatic retries, stage writes, broad recovery |
| Release/rollout | Named reviewed artifact/cohort/environment | Backend deployment by assumption or global gate opening |

Neither a server config flag, generic feature flag nor ordinary FARMER login opens
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED. No production entry is enabled by this document.
Backend endpoint deployment/availability and origin/TLS policy must be established
before any separately approved real GET; do not probe a live service during design.
Stage transitions and direct activity submission remain blocked in every gate above.

## Smallest next implementation proposal - runtime seam only

After independent design acceptance and separate source-only approval, propose exactly:

1. app/src/main/java/com/agrios/app/data/repository/ActivitySaveEngine.kt
   Extracted shared reviewed algorithm and narrow owned context-session factory.
2. app/src/main/java/com/agrios/app/data/repository/ActivitySaveOrchestrator.kt
   Preserve fake-only facade/API and mandatory terminal responder; no production overload.
3. app/src/main/java/com/agrios/app/data/repository/RestrictedActivitySaveFactory.kt
   Private restricted GET construction and exact application DB/coordinator binding;
   no app registration, scheduling notice, UI enablement or network execution.
4. app/src/test/java/com/agrios/app/core/sync/ActivitySaveProductionBoundaryTest.kt
   In-process terminal interception, exact route/tag/headers/limits, no retry/redirect,
   owner/epoch admission and proof that fake construction cannot reach sockets.
5. app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivitySaveProductionRoomHostTest.kt
   Synthetic local composition through the real store, unchanged paired invariants.
6. tools/prepare-reviewed-activity-production-seam-source.ps1
   Future source authoring only; preserve historical generators.
7. docs/android-activity-production-integration-design.md
   This specification and future reviewed source/evidence closeout.

Do not author this source now. If extraction requires more files or behavior changes,
return the exact reason and scope before implementation. Existing test sources remain
unchanged; a separately approved exact 42-method compatibility run would be appropriate
because their implementation target moved. Add new focused boundary/Room methods only
after independent source review freezes identities/counts. Never run broad host suites.

After that seam is closed, propose the isolated dedicated screen/draft adapter/lifecycle
holder and typed stage-instance navigation as their own bounded source lists. Name all
modified UI/navigation files before authoring. No global numeric renderer, profile form,
general cycle DTO, OwnershipContainment, SyncManager or worker redesign is authorized.

## Verification and production exit conditions

- Runtime seam: unchanged fake facade semantics, generation/authority/cancellation
  behavior and sticky uncertainty; private fixed-origin read construction; no data
  reserialization, direct/fallback POST, schedule, global verifier install or live calls.
- Synthetic composition: exact paired owner/farmer/cycle/stage/code/dependencies,
  unchanged held/committed proof, no duplicate rows/notices, unrelated row preservation.
- Isolated Compose: zero save/context requests on mount/recompose, one explicit tap
  pipeline, duplicate/current-recovered-result behavior, lexical input preservation,
  exact instance selectors, no generic save path, lifecycle and auth/render interleavings.
- Invalid/missing/template stage selectors, duplicate read identities, unsupported
  Unicode and dangerous decimal spelling must reject rather than be repaired silently.
- Before production entry: accepted operation recreation/process-death/multi-window
  policy, explicit deployment/origin evidence, no-scheduler UX acceptance, reviewed
  artifact/gates and separately approved live interoperability plan. These are open
  prerequisites, not claims established by the existing host reports.
- Before outbound enablement: separate transport/scheduling/restart policy and exact
  accepted_details settlement end-to-end evidence. No ambiguous request retransmission.
- Source review, execution approval, retained-evidence acceptance and exact Git scope
  stay separate. Existing tests are not rerun merely to write or review this proposal.

## Handoff

WSL: review this document read-only, particularly the fake/production seam decision,
actual stage-instance provenance, lexical adapter, lifecycle/recreation limitation,
feedback and independent enablement gates. No new backend implementation is requested.
Confirm or revise the proposed next seven-file runtime-seam scope before source approval.

No implementation, test/build, database, emulator/device, backend request, migration,
cleanup, staging, commit or push is authorized by this design-only checkpoint.
Production installation, networking, scheduling, activity submission, automatic
retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Authoritative production-boundary review corrections

This section supersedes earlier recovery, pending-status, origin and transport
descriptions wherever they conflict. It is design only. The proposed seven-file
uninstalled runtime-seam scope remains unchanged; no implementation or execution is
authorized. Shared authentication, origin configuration, generic recovery, storage,
wire, issuer and dispatch sources remain outside that scope.

### Existing verifier-less recovery can hold a valid local save

The store's insertion verifier and global recovery verifier configuration are separate.
Supplying ActivityWirePreparation's verifier to QueuedActivityStore does NOT install
it into recovery/departure processing. Do not imply that valid insertion protects a
pair from the existing conservative recovery classification.

Current path: SyncManager.recoverQueue invokes the registered coordinator's
quarantineActivityQueue callback; AppDatabase.quarantineQueuedActivities opens its
transaction and calls QuarantineQueuedActivities.run without a proof verifier.
The subsequent generic recovery/selection exclusions still prevent activity dispatch.

A newly inserted, valid PENDING pair can therefore become:

| Retained field | Expected after verifier-less recovery |
| --- | --- |
| Intent disposition | INTEGRITY_HELD |
| Intent diagnostic | ACTIVITY_INTEGRITY_HELD |
| Queue status | PENDING remains PENDING |
| Queue dispatch_reserved | true |
| Queue last_error | ACTIVITY_INTEGRITY_HELD |
| Original activity/event/owner identities | Unchanged |
| Original claim identities (null for initial pair) | Unchanged; none manufactured |
| Frozen wire, canonical intent, digest and business linkage | Unchanged |

This is expected fail-closed protective behavior, not proof that the originally
inserted business content was corrupt. Both retained records remain evidence. No
release, deletion, proof reconstruction, claim reset, automatic retry or transmission
is permitted. Repeating the same conservative recovery must be idempotent.

Add a focused synthetic in-memory Room regression to ActivitySaveProductionRoomHostTest:

1. Save a valid pair through the extracted engine/restricted composition using terminal
   fake context HTTP and the real unchanged local Room adapter/verifier. Independently
   verify the initial PENDING/PENDING pair, exact immutable columns, wire and digest.
2. Under the existing application queue boundary, invoke the actual coordinator-to-
   AppDatabase quarantine callback used by recovery, then generic interrupted-row
   recovery. Use synthetic Room only; do not launch a worker, real SyncManager transport
   or any historical suite. No proof verifier is supplied to that recovery callback.
3. Assert the EXACT fields above, both partner rows and unchanged immutable proof,
   original claims, full typed unrelated queue row and unrelated-table snapshots.
   Independently verify the retained immutable proof remains valid despite its hold.
4. Repeat the path; require unchanged full held snapshots and zero dispatch/schedule/
   transport callbacks. No new activity/event IDs, pair or notification is allowed.
5. Preserve the original local receipt as evidence of local save, but never report the
   currently held pair as dispatchable or automatically synchronized.

The original Saved locally receipt is still truthful. Unqualified current Pending sync
is not. The first production-facing primary text must be Saved locally. Not confirmed
by server. Synchronization is not enabled. An actual pending/held indicator may only
reflect a separately lease/owner-scoped current retained-state observation and must
not confer permission to transmit. Without that observation, show status unknown or
the fixed conservative recovery limitation; do not guess from a historical enum name.
The existing fake feedback enum need not be broadened or renamed by extraction.

Before ANY production local-save entry, a separately reviewed recovery-policy decision
must address this behavior and its user-facing hold lifecycle. This remains an open
production prerequisite alongside operation recreation/process-death/multi-window
policy. This tranche neither installs a global verifier nor changes generic recovery,
departure maintenance, selection, holds, repair or scheduling. Do not disable protective
recovery merely to keep a new row visibly pending.

### Exact origin agreement with authentication and protected-route policy

Current ApiConfig.BASE_URL is http://10.0.2.2:8000/api/v1/. It is emulator-local
configuration, NOT an approved production origin or proof of safe authenticated TLS.
SessionRoutePolicy matches configured scheme, host, port and base path before the
existing AuthInterceptor applies its backend session/tag behavior.

The restricted production factory must derive its origin from that same configured
authority, not accept a second production URL. Before issuing a call it must require:

- Exact agreement among its base URL and the backend origin used by SessionRoutePolicy:
  scheme, canonical host, effective port and base path. No userinfo, fragment, alternate
  address, path prefix trick, arbitrary @Url or navigation/config-supplied replacement.
- The concrete GET URL has the exact canonical selected cycle path and no unexpected
  query/body; SessionRoutePolicy.backendRequest AND protected both return true.
- The approved production origin/scheme policy is satisfied. Production requires the
  separately reviewed HTTPS origin/TLS configuration. Unapproved hosts, unsupported
  schemes, cleartext emulator addresses and every configuration disagreement fail
  closed BEFORE DNS, socket creation, header forwarding or request transmission.
- Exact original coordinator/DAO/lease admission remains mandatory before delegation
  and before the sole allowed exchange; no anonymous fallback when protection rejects.

Do not place an independent HTTPS address behind an interceptor still recognizing
the emulator HTTP address. Do not modify ApiConfig, SessionRoutePolicy or shared auth
within the runtime-seam scope to make an unapproved address pass. Actual production
origin/flavor/TLS configuration is a separately scoped review and deployment prerequisite.
The uninstalled production factory may legitimately deny all real calls under the
current emulator configuration. That is safer than calling it production-ready.

Emulator HTTP may be used only in an explicitly synthetic/local verification mode
approved separately. The no-socket test construction below may recognize the current
configured address solely because it REQUIRES a terminal fake responder. It must not
expose a production allowCleartext switch, independent address override or runtime flag
which a form, remote config or ordinary caller can use to bypass production admission.

### At most one exchange, no HTTP follow-up replay

Define an admitted context request as one explicit engine issuer read under its
captured operation/lease. At most ONE HTTP request exchange may be transmitted for it.
Creating another Call, retrying a callback or reissuing the GET is not a timeout remedy.
An exact-replay-capable backend does not authorize client retransmission here.

The production client must explicitly disable connection retry, ordinary/SSL redirects,
origin and proxy authenticators, caching/conditional reuse and ambient cookie/credential
fallback. Existing AuthInterceptor remains the sole reviewed captured-session header
source; protected 401 handling is preserved but cannot authenticate-and-resend.

retryOnConnectionFailure(false) alone is insufficient evidence: OkHttp may generate
HTTP follow-ups for response/protocol conditions such as 408, 503 or 421. Require a
private, per-Call exchange admission guard before HTTP headers/body can be sent. Its
first valid visit consumes the one exchange; any second visit, missing/foreign guard
state, changed URL/method/lease or unsupported follow-up fails with a fixed sanitized
failure BEFORE another request is transmitted. It must survive all internal follow-up
paths and cannot be reset through request reconstruction or another client instance.

Install that guard through the same private production construction; no public request
tag or arbitrary client injection can supply/reset its state. Keep original lease
tagging distinct from exchange state. A network interceptor can enforce the before-send
check, but its lifecycle/per-Call binding must be reviewed, not inferred from flag names.
Do not claim that a pre-send HTTP guard prevents every DNS/TCP/TLS connection attempt;
the contract bounds transmitted exchanges, with separate connection/call timeouts.

### Response delivery, read bounds and cleanup

Require a 15-second total Call deadline covering connection, headers and successful
body consumption, plus finite connect/read bounds. Streaming must not leave a successful
body outside the deadline after Retrofit returns its Response. The strict reader's
existing 1 MiB declared/unknown-length decoded-byte cap and depth/node/string/token
ceilings remain unchanged, including compressed/chunked/slow response handling.
No readBytes/unbounded buffering and no reset-per-chunk replacement of the total bound.
Non-200 content is disposed before Retrofit error buffering, after protected-401
handling; no error content becomes permission, logging data or a parser fallback.

The private context-read session owns both Call and response resources. Specify an
atomic ownership/closure registry so cancellation BEFORE delivery, DURING delivery,
BETWEEN callback handoff and reader acquisition, DURING reads, and AFTER parsing all
close the body and cancel/release the owned call/client as appropriate. A body arriving
after session closure must be closed immediately and cannot be published as a grant.
Duplicate/late callbacks must not resume an issuer twice or strand a delivered body.
Do not rely solely on the issuer's body.use after a response has already reached it;
that does not cover a response lost during cancellable delivery.

Cancellation must propagate, not become context success or a retry. Cleanup does not
hold engine/session locks or wrap network acquisition/consumption in NonCancellable.
Only short local cleanup bookkeeping is protected. Bound all verification waits and
retain a fixed cleanup-unconfirmed diagnostic if resource closure cannot be established.
A coroutine/test timeout is not proof that blocking I/O or a JVM was terminated.
No operation may create local activity rows when context delivery/consumption is denied.
Raw bodies, Authorization headers, URLs with secrets and exceptions must not be logged.

### Isolated construction and evidence requirements

Within the SAME RestrictedActivitySaveFactory file, provide a separately named internal
test-only construction requiring the DAO/coordinator and terminal responder together.
It uses the same private origin validation, auth settings, resource/session ownership
and engine composition. The terminal interceptor has NO proceed/socket path. Do not
expose an arbitrary OkHttpClient, Call.Factory, base URL or permissive production mode
as a constructor argument. Existing ActivitySaveOrchestrator.fake remains isolated.

Focused source/configuration/no-socket tests must establish:

- Current emulator HTTP is rejected by production admission before any call/network
  creation; mismatched host/scheme/port/base-path/protected-route cases fail closed.
- Terminal-only synthetic construction still uses exact configured route policy,
  original Authorization/tenant/actor/coordinator/epoch and cannot create a socket.
- Client flags, Authenticator.NONE/proxy-authenticator prohibition, cache prohibition,
  one-Call/per-exchange guard ownership, second-exchange rejection and fixed failures.
- A scripted guard/chain records one permitted before-send action and zero second
  transmissions for simulated redirects/authenticator/408/503/421 follow-ups. Distinct
  operations cannot share/reset one guard; rejected state cannot acquire a new guard.
- Otherwise-valid exact-cap and over-cap success bodies for declared, unknown, chunked
  and decompressed representations; oversized error bodies bypass Retrofit buffering.
- Deterministic delivery/cancellation interleavings: body registration before/after
  closure, callback handoff loss, blocked/slow body read, late/duplicate callback,
  read failure/limit, successful parse and client closure. Require explicit body/call
  ownership witnesses and no capability/save/automatic retry on rejected delivery.
- The exact synthetic verifier-less recovery regression and preserved proof described
  above, without installing a global verifier or opening historical execution gates.

Terminal interception stops before real OkHttp network machinery. Therefore these
tests establish construction, guard logic, ownership and composition, NOT actual
socket-level follow-up behavior or live transport interoperability. A later separately
approved controlled loopback/wire-level verification must count actual exchanges,
exercise supported OkHttp follow-ups and delayed/cancelled/chunked/compressed delivery,
and confirm authentication/origin behavior before any production local-save entry.
No loopback server, socket, backend request or service is authorized now. If later
verification needs dependencies or files outside scope, return the expansion first.

Real production HTTPS origin/deployment, endpoint availability and live interoperability
also remain separate gates; do not substitute synthetic 200 responses as that evidence.
The seven-file runtime seam remains uninstalled and its execution requires its own
source review/approval. No backend implementation, UI, global recovery or outbound
activity transport change is justified by this amendment.

Return this amended design for independent read-only re-review before source authoring.
Production installation, networking, scheduling, activity submission, automatic
retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Uninstalled runtime-seam source checkpoint

Accepted design pin: 6412A5A7E7697E4FE3E97BA2E4D975A2B57464F4DBB30B85011E7B01E3F73198.
Android baseline: 755ed0de12384648698587c73cabcdc62a74c88c.
This checkpoint authors source only; no generator/build/test/database/network/Git
execution is claimed by the source definitions below.

ActivitySaveEngine is a statically reproducible extraction from the pinned accepted
orchestrator. The old top-level result/draft/ticket/authority types and fake facade
signatures remain in ActivitySaveOrchestrator.kt. The same controller algorithm is
used by both facades. Extraction changes context-session ownership/cleanup, not the
authority, cancellation, uncertainty, ID or receipt state machines. Existing 31+11
test sources remain byte-identical. Their future compatibility execution requires
separate approval; their earlier pass does not prove this extraction at runtime.
Historical source generators remain untouched and must not be rerun against targets.

The shared session interface owns its API and cleanup confirmation. An operation-owned
child guardian closes that session on cancellation even while the issuer's IO reader
is blocked; normal protected cleanup cancels/joins it and closes idempotently. A valid
context read with unconfirmed resource cleanup is not allowed to reach preparation.
No protected network acquisition region is introduced.

RestrictedActivitySaveFactory is uninstalled, with no UI/worker/app registration and
null insertion notification. Its production HTTPS-origin approval set is intentionally
EMPTY. Current emulator HTTP therefore cannot open a production read session or call.
No alternate URL, arbitrary client, trust override or runtime enablement switch exists.
Shared ApiConfig/SessionRoutePolicy/auth sources are not changed.

The restricted session privately builds one configured OkHttp client and implements
the existing ActivityContextReadApi using native asynchronous OkHttp plus a raw
retrofit2.Response view. It does NOT use Retrofit's response converter/unsuccessful
body-buffering layer. This construction choice keeps ownership across cancellable
delivery explicit; the declared GET/lease/response contract is unchanged. Non-200
content is discarded after protected-401 handling and before the response view is
handed to the issuer. Successful bytes still use the closed strict response reader.

One internal exchange permit is minted per owned Call, checked before request send,
bound to initial call/URL/method/original lease and exact injected headers. Missing,
changed or consumed state rejects. Redirects, connection retry, authenticators,
proxy credentials, ambient cookies/cache and system proxy fallback are disabled.
The production network interceptor and synthetic terminal path use the same admission
logic; the latter cannot call proceed. Per-session API reuse cannot mint another Call.

Calls and bodies are registered under a short non-suspending ownership lock, never a
session lock. Cancellation/closure rejects and closes late responses; delivery is
single-claimed with prompt-cancellation cleanup. A watchdog bounds header plus body
consumption independently of response handoff. Read sizes are bounded, decoded body
bytes are capped and body/source cleanup failures remain fixed nonsecret metrics.
Unconfirmed cleanup fails admission rather than enabling another request.

The synthetic test factory REQUIRES a terminal responder. Pure route/exchange probes
are not networking/permission factories. Configuration, scripted guard and terminal
response tests are not wire-level proof of actual HTTP follow-up, gzip negotiation,
TLS, cancellation behavior over sockets or deployed backend interoperability.
Those separate gates remain open prerequisites, not claims established by source.

New regression inventory is printed by the generator from its literal sources.
Boundary coverage includes origin denial, route/flag/header agreement, one exchange,
resource/deadline and delivery races, error disposal and strict body caps. Room
coverage includes actual paired storage, cleanup-denied admission, original-session
isolation and the exact existing coordinator/AppDatabase verifier-less recovery path.
That recovery test requires INTEGRITY_HELD with immutable proof preserved, no new
claims/transmission and idempotent repeat protection. It does not install a verifier
globally, release holds or silently alter generic recovery.

Seven-file scope: shared engine, preserved fake facade, uninstalled restricted factory,
new boundary and Room tests, this document and the new operator source generator.
No existing 42-method test sources, schema/storage/wire/issuer/recovery/dispatch/auth,
origin configuration, forms/navigation, workers or historical generators are changed.
No compiled mapping, binary linkage or runtime acceptance is claimed yet.

Next gate: independent WSL read-only source review. Then request separate exact-class
offline execution approval for new methods and the explicit 42-method compatibility
inventory. No broad suite, migration, sockets, backend/service/device or production
configuration operation is authorized. Preserve build output/evidence outside commits.

Production origin/deployment, wire-level verification, recovery-policy decision,
operation recreation/process-death/multi-window handling, UI installation and outbound
synchronization remain separately gated. No production readiness is implied.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

### Authoritative source-review ownership corrections

The session now owns its outstanding delivery continuation. Timeout/closure claims
and rejects an undelivered read exactly once BEFORE potentially blocking cleanup,
independently of a responder/interceptor ever returning. Late/duplicate callbacks
cannot resume it again; their distinct bodies are closed without closing the already
delivered body. Cancellation during a blocked body read has its own regression,
separate from deadline expiration and cancellable header handoff.

Closure initiation and final cleanup publication are distinct. Only the cleanup owner
publishes cleanupComplete after required cancellation/disposal/shutdown actions; a
concurrent close cannot confirm unfinished work. cleanupConfirmed also requires no
known unclosed bodies or cleanup failures. It does not claim thread/JVM termination.
Read admission is stronger: complete consumption of the delivered body, successful
delivery, confirmed cleanup AND no expiry are required. An expired but eventually
clean session cannot authorize preparation or allocate identities.

Production admission tests no longer invoke the potentially network-capable uninstalled
factory. A separate probe executes the SAME production-origin admission and requires
terminal synthetic transport even if that admission regresses. Independent witnesses
count origin admission, client construction and call registration. The current origin
must reject before either construction; this is not a counter on an unused fake engine.

Exchange probes independently reject alien per-call/per-operation guard state and
changed credential, actor and tenant headers. Synthetic callback/delivery and guarded
construction evidence remain distinct from future socket-level follow-up verification.
Verifier-less recovery now independently hashes retained canonical UTF-8 with JDK
SHA-256 before/after both recovery passes, in addition to exact paired proof assertions.
All compatibility test sources and historical generators remain unchanged. No actual
network, build, test, database or production enablement is authorized by this correction.

## Accepted uninstalled runtime-seam host evidence

This closeout supersedes historical source-only, pending-review and unexecuted-test
wording for this seven-file tranche. Historical text is retained as provenance,
not as a request to rerun completed verification. No further testing is required
for this accepted focused evidence checkpoint.

WSL independently accepted the retained results:

| Suite | Executed | Failures | Errors | Skips |
| --- | --- | --- | --- | --- |
| ActivitySaveProductionBoundaryTest | 23 | 0 | 0 | 0 |
| ActivitySaveProductionRoomHostTest | 8 | 0 | 0 | 0 |
| ActivitySaveOrchestratorTest | 31 | 0 | 0 | 0 |
| ActivitySaveOrchestratorRoomHostTest | 11 | 0 | 0 | 0 |
| Total | 73 | 0 | 0 | 0 |

The 42 existing compatibility methods passed against the extracted engine/fake
facade. Their source files remain unchanged and are not additions to commit scope.
WSL confirmed exact suite/class/method identities, console/exit consistency,
identical before/after manifests, all 32 current input hashes, strict UTF-8 and
clean bounded privacy scans. The console records BUILD SUCCESSFUL in 3m with
26 Gradle tasks executed.

Retained local evidence directory:
app/build/activity-production-seam-host-916fe7fb-5061-45cd-91d0-478c11c28f29

Retained SHA-256 identities:

- summary.txt:
  0E1FDC165D033D290C2F0D679573209FA7BD9C1625D7876B1F4F3B39958BB3AF
- ActivitySaveProductionBoundaryTest XML:
  9DA9206F3590E948634D756A5EA85347CD3D8B3625B4532BFE76A4AFEB62767C
- ActivitySaveProductionRoomHostTest XML:
  97048A3334347C9C9AF76C06A9A97BDBA91FE182E93F3027B77B83D49E4A4C93
- ActivitySaveOrchestratorTest compatibility XML:
  3FF0D3F235D117B9971623800127F23E6CD6747B3439BD79A435333F476C3FC5
- ActivitySaveOrchestratorRoomHostTest compatibility XML:
  391CBDD21F85A9122E407E1CFC26E25168EA3F94D8DA4D87D78034DFAE834B1F

The retained invocation records exact four-class offline execution with disabled
build/configuration caches and the host task guard. The runner reports Gradle exit
code zero, unchanged seven reviewed/two compatibility/fourteen closed/nine supporting
inputs and zero bounded privacy matches across console/XML at a 16777216-byte
per-file ceiling. Previous XML was excluded. XML alone does not establish execution
flags or source preservation; separate invocation/manifests support those checks.

Acceptance covers the exercised terminal-fake request/resource boundaries, ownership
and cancellation handling, synthetic in-memory Room persistence, exact conservative
verifier-less recovery with proof preservation, and extracted-engine compatibility.
The recovery evidence does not release INTEGRITY_HELD records or install a verifier
globally. Local saved receipts remain distinct from current dispatchability and
server confirmation.

Limits: this is focused synthetic host evidence, not socket-level exchange or actual
HTTP follow-up evidence. It establishes no production HTTPS/TLS configuration,
deployed backend availability/interoperability, physical-device behavior, process-death
recovery, independently attested compiled-binary linkage or production readiness.
No loopback server or live API evidence is claimed. General Unicode parity is not
expanded by these results.

The production-origin approval set remains empty and uninstalled. Shared origin/auth
policy, storage/wire/issuer/recovery/dispatch APIs, UI and workers were not enabled.
The historical generator remains unchanged, including its accepted design pin:
6412A5A7E7697E4FE3E97BA2E4D975A2B57464F4DBB30B85011E7B01E3F73198.
Do not rerun it. This post-evidence append is intentionally separate from its
pre-execution documentation template; historical closed generators remain intact.

Exact final commit-readiness scope:

1. app/src/main/java/com/agrios/app/data/repository/ActivitySaveEngine.kt
2. app/src/main/java/com/agrios/app/data/repository/ActivitySaveOrchestrator.kt
3. app/src/main/java/com/agrios/app/data/repository/RestrictedActivitySaveFactory.kt
4. app/src/test/java/com/agrios/app/core/sync/ActivitySaveProductionBoundaryTest.kt
5. app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivitySaveProductionRoomHostTest.kt
6. docs/android-activity-production-integration-design.md
7. tools/prepare-reviewed-activity-production-seam-source.ps1

Next gate: independent final read-only scoped diff/commit-readiness review before
separate staging, commit and push authorization. Exclude app/build, XML, console,
retained evidence, backups, unchanged compatibility sources and unrelated changes.
No cleanup of evidence or earlier retained cases is authorized.

Real origin configuration/deployment, controlled wire-level verification, recovery
policy, operation recreation/process death/multi-window behavior, UI installation
and outbound synchronization remain separate prerequisites and approvals.
Production installation, networking, scheduling, activity submission, automatic
retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.
