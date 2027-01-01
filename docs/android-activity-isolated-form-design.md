# Isolated activity draft form - design only

Android baseline: 773b6260b0e3a63e57604944ff810f96b08727af.
The runtime-seam tranche and accepted 73 host methods are closed. No existing suite
is reopened by this proposal. Backend read authority remains f2554b6378624a6a7cf7ad7626e72f6d582d213f;
deployment, real origin and live interoperability remain unestablished.

## Goal and limits

Design an uninstalled dedicated activity draft surface using the reviewed context,
preparation, save and follow-up protocol through mandatory terminal fake transport.
First author its typed adapter, retained holder and screen with focused host/Room
regressions. Actual composed verification needs a separate isolated instrumentation
source/package proposal, build approval, artifact inspection and execution approval.

No production form route, navigation callback, feature gate, real API or scheduling
is enabled. Do not remove existing activity_log containment or stage-transition guards.
Do not instantiate RestrictedActivitySaveFactory.uninstalled from this slice.
No new backend prerequisite or Room schema change is identified for this fake-only UI.

## Source observations

- [DynamicFormScreen](../app/src/main/java/com/agrios/app/ui/dynamicform/DynamicFormScreen.kt)
  blocks activity at the button and coroutine branches. Its generic payload filtering,
  profile normalization and generic success/pop-back behavior are not reused.
- [DynamicFormRenderer](../app/src/main/java/com/agrios/app/ui/dynamicform/DynamicFormRenderer.kt)
  has mount-time dynamic option requests and numeric character filtering. Reusing the
  whole renderer would violate zero-startup-request and lexical preservation goals.
- [AppNavigation](../app/src/main/java/com/agrios/app/ui/navigation/AppNavigation.kt)
  currently passes stage code, not the actual stage-instance UUID. No lookup-by-code
  fallback can complete missing authority for the new form.
- [ActivitySaveOrchestrator](../app/src/main/java/com/agrios/app/data/repository/ActivitySaveOrchestrator.kt)
  exposes the preserved fake facade, current-attempt duplicate lookup, explicit
  authorize/follow methods, original-lease feedback and waiter cancellation separation.
- [ActivitySaveEngine](../app/src/main/java/com/agrios/app/data/repository/ActivitySaveEngine.kt)
  already owns command/identity lifetime, worker fallback and sticky uncertainty.
  The UI holder must not reproduce those state machines or construct their tokens.
- [RestrictedActivitySaveFactory](../app/src/main/java/com/agrios/app/data/repository/RestrictedActivitySaveFactory.kt)
  supplies mandatory-terminal synthetic Room composition; its real-origin set is empty.
- [Home isolation README](../app/src/homeCardIsolation/README.md) describes an existing
  four-class/ten-case package. Do not add this form to its runner or silently change
  its allowlist, expectations, manifests or historical evidence.

## Typed selection is data, never write permission

Represent selection as canonical cycle UUID, actual stage-instance UUID and optional
expected-farmer UUID. Stage display code/name are hints, not source fields for a write.
Only an explicit actual stage object may produce the instance selector. No first
active row, code-to-ID resolution, template ID, stage order or current-stage inference.

The isolated harness supplies independently specified stage options with unique
canonical instance IDs, explicit cycle binding and a display-session stamp matching
the holder's captured tenant/user/epoch. Reject a missing ID, duplicate ID, mismatched
cycle or wrong/unknown session stamp; never infer the stamp from a current login.
An option cannot adopt ownership by being displayed or selected. Missing/null/aliased
eligibility information does not become ACTIVE by default. The exact SELF/FARMER/
ACTIVE facts still come ONLY from the fresh restricted GET and issuer checks.

Selectors and business hints coming from future routes remain untrusted. A legacy
route carrying only stageCode must show unavailable without requesting context.
Recommendations cannot inject farmer, stage code, dependencies or owner identities.
No local/queued cycle, local stage, assisted/admin subject or stage creation is added.

Production DTO integration is NOT established by synthetic session-stamped fixtures.
A future navigation-source review must show how a tagged read and explicitly selected
instance produce those data selectors without broadening general read authorization.
No production navigation file is changed in the first source slice.

## Closed lexical draft model - 24 business fields

Use typed nullable cells, not Map<String, Any?>. A cell is explicit Null or Text(raw).
The adapter accepts exactly these known business keys, preserving raw text until the
closed preparation boundary performs its reviewed canonicalization:

| Kind | Fields |
| --- | --- |
| Required choices/text | activity_type, activity_date |
| Decimal text | quantity, area_applied, recommended_quantity, actual_quantity, cost_amount, gps_lat, gps_lng, duration_hours |
| Code/unit text | input_code, quantity_unit, area_unit, recommended_quantity_unit, actual_quantity_unit, product_code, package_sku, irrigation_source |
| Free text | input_name, notes, dosage_variance_reason |
| Optional UUID text | input_rule_id, product_id, package_id |

These are 24 fields. The remaining six frozen payload fields are activity_id,
cost_currency, farmer_id, crop_cycle_id, requested_stage_id and requested_stage_code,
supplied only by the reviewed preparation/context boundary. Currency is displayed
as fixed INR, not editable or injected as a form field. Dependencies are empty.
Reject all owner/user/actor IDs, event IDs, envelope/version/metadata/wire/proof
overrides and unknown field IDs before an operation starts.

Controls preserve entered characters exactly: no trimming, digit filtering, locale
decimal substitution, floating-point conversion, toString coercion or silent truncation.
Negative/exponent/comma/leading-zero text must not be repaired into another value.
Keyboard types are hints only. Activity type values are exact canonical enum keys,
not localized labels. No GPS sensor, location permission or automatic numeric capture.
Calendar defaults, if offered, are visible explicit draft values, never injected
from a later clock tick during Save or follow-up.

Required type/date cells cannot be Null at submission. Optional fields start Null;
an explicit include/clear action controls nullability. Deleting text leaves Text("")
until explicitly cleared to Null. This preserves empty/free-text/whitespace distinction
and avoids generic blank filtering. Unsupported empty numeric/ID values show validation
instead of silently changing to Null. Code normalization remains the core's rule.

Preflight checks structural types, allowed keys, canonical selector/optional UUID
spelling, bounded raw size and the declared ASCII profile. Decimal/date lexical
errors are shown without changing the entered text. Core preparation remains the
authoritative range/calendar/business normalizer; do not call prepare with dummy IDs
or an always-true admission just to validate a form. Unsupported Unicode remains
visible with fixed explanation, not stripped/transliterated or fixture-normalized.

Raw retention is bounded: per-string cap 262144 UTF-8 bytes and aggregate draft cap
1048576 bytes, including field keys. Smaller field-specific limits may be displayed
from the reviewed contract, never silently applied as truncation. Reject an over-limit
edit/paste with a fixed not-accepted error and preserve the prior retained value.
This does not claim to prevent the platform from allocating an incoming IME string.

## Retained holder, not recomposition-owned operations

The holder is a plain runtime retention unit, not an AndroidViewModel that reaches
AgriOsApp or a database singleton. It captures the expected coordinator and original
lease plus an opaque form-instance token. This token is not an activity/event UUID.
Construction/mount/observation allocate no activity IDs and launch no context/save work.

Only named fake-only constructors are proposed:

- Synthetic-persistence construction requires the DAO/coordinator/original lease,
  terminal responder and synthetic persistence; it uses ActivitySaveOrchestrator.fake.
- Synthetic-Room construction requires the explicit in-memory test database and
  terminal responder; it uses RestrictedActivitySaveFactory.synthetic with null notice.

Their private adapter shares the same holder protocol. No public overload accepts
an arbitrary HTTP client, permissive admission callback or production controller.
Host/Room integration tests must run the actual reviewed orchestration, not replace
it with a stub that merely returns successful enums.

A future production ViewModel may retain one holder per session/form action across
configuration changes. That production ViewModel installation is not part of this
first slice. Isolated tests can detach/re-attach the same holder without creating a
new operation. Passing an already-created holder to the composable is mandatory;
do not create it in remember, recomposition, LaunchedEffect or a schema/cache miss.

The holder freezes one defensive draft/selection snapshot synchronously on the first
accepted Save locally event, before launching a UI observer. Its engine owns the
shared attempt. A cancelled or never-entered UI await must not cancel that engine
or cause another start. Observers may re-attach to the EXISTING ticket without any
start/retry/context read. Completion is read observation, not new work authority.
New duplicate taps ask the engine for its current attempt; old observer tickets remain
bound to their original attempts and cannot overwrite a newer presentation generation.

Disable editing after first accepted submission and reject changed-input events in
the holder immediately, not only after a later disabled recomposition. Preflight
validation failures BEFORE submission remain editable and allocate no IDs. After an
engine attempt, this first slice offers only its approved same-operation follow-ups,
retain/close and fixed explanation. It does not reset/recreate the engine on an error.
Editing an already frozen failed draft or starting a new activity requires a separate
no-write/recreation policy before production use; do not invent reset authority here.

## UI states and explicit follow-ups

Expose fixed, session-gated presentation states rather than engine objects: Editing,
Working, SavedLocal, AlreadyLocal, ExplicitFollowUp, Unconfirmed, Unavailable and
Detached. Raw editable business cells are visible only within the bound session.
Tickets, grants, receipts, core/controller tokens and raw exceptions stay private.
Redact toString/log representations; no payload/selector/header/error logging.

| Operation evidence | Visible behavior |
| --- | --- |
| New saved receipt | Saved locally. Not confirmed by server. Synchronization is not enabled. |
| Exact already retained | Already saved locally. Current synchronization status is not confirmed here. |
| Known no-write/rollback with no earlier uncertainty | Not saved locally; separately explicit allowed follow-up only. |
| Any unresolved possible commit | Local save outcome not confirmed. Do not create another activity. |
| Lost fresh-core observation | Needs review; no retry/reconcile authority is offered. |
| Changed owner/epoch, dismissal, obsolete callback | No draft/result from the previous display generation. |

Do not label current status PENDING from SAVED_PENDING_NOT_CONFIRMED. Existing
verifier-less recovery can hold the pair immediately. No new queue-status observer is
proposed; the screen reports status unknown and no transmission promise. A local
receipt is not server confirmation, economics update or navigation completion.
No automatic pop-back, form clearing, onSuccess or timeline update on any save result.

Buttons for Restart context, Resume local save, Retry local save and Reconcile same
operation must request and consume current engine authority explicitly. Availability
is not inferred from a UI boolean or just the latest rollback enum. The engine decides
whether authority exists; if it rejects, show fixed unavailable/review state. No token
construction, cached token reuse, timer, backoff, connectivity retry or reauth retry.
Operation uncertainty remains sticky and same identities are preserved.

## Session gating and disposal

Observe the original auth scope, coordinator epoch and recovery state. Every action
checks observed session agreement; the engine still performs its actual lease checks.
Publication uses existing guarded feedback plus holder form/attempt/display generation.
At rendering, compare the observed owner/state/epoch and coordinator's current epoch/
admissible recovery phase again, rather than trusting a previously published success.
Auth-first and result-first delivery, including failures, must suppress stale content.

On observed tenant/user/epoch change or dismissal, synchronously hide editable values,
selection and result, advance display generation, then request engine cancellation/
close outside holder locks. Keep internal frozen operation/ticket until its owned
terminal work is observed. Cancellation may follow a committed insert; do not announce
rollback, discard rows, release holds or allocate replacement identities.

No holder lock spans a session/engine call, network, parse, persistence or await.
Feedback callbacks are fixed reductions, non-reentrant and non-suspending. Existing
protected-401 session invalidation and departure protection remain unchanged.
No new display may adopt a closed holder under a replacement account, even same owner
with a new epoch. Unavailable observation is not successful cleanup or no-write proof.

This establishes behavior after OBSERVED session changes, not atomicity of Room auth
emission, the Compose scheduler and every external database mutation. It does not prove
full Home startup or global account replacement timing. Process death, navigation
recreation, multiple forms/windows and lost acknowledgments remain production blockers.
Do not store commands, grants, tickets, authority or JWTs in rememberSaveable,
SavedStateHandle, navigation args or persistent UI preferences to pretend otherwise.

## First proposed source slice - seven files, uninstalled

1. app/src/main/java/com/agrios/app/ui/activity/ActivityDraftModel.kt
   Typed cells, closed 24-field adapter, explicit stage-instance/session selection.
2. app/src/main/java/com/agrios/app/ui/activity/ActivityDraftHolder.kt
   Fake-only composition, runtime retention, explicit actions and guarded presentation.
3. app/src/main/java/com/agrios/app/ui/activity/ActivityDraftScreen.kt
   Dedicated lexical controls, fixed labels/messages and action callbacks; no app lookup.
4. app/src/test/java/com/agrios/app/core/sync/ActivityDraftHolderTest.kt
   Primitive/holder/fake HTTP and deterministic presentation-lifetime regressions.
5. app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityDraftFormRoomHostTest.kt
   Actual synthetic holder-to-engine/store integration in plain-Application in-memory Room.
6. tools/prepare-reviewed-activity-draft-ui-source.ps1
   Future source-only operator generation; no build/test/Git operation.
7. docs/android-activity-isolated-form-design.md
   This design and future source/evidence notes.

No closed engine/facade/issuer/store/wire/recovery/dispatch/coordinator changes or
old-suite reruns are proposed. No AppNavigation, StageActivitiesScreen, legacy form,
generic renderer, app manifest, build configuration or worker installation in this slice.
If an accepted API cannot support the holder, report the precise gap before expanding.

## Required focused host/Room regressions

- Zero context requests, producer IDs, writes and notifications on construction,
  mount-like observation, repeated render/observer attachment and ordinary draft edits.
- Exact 24-field coverage, no unknown/identity/proof overrides, primitive types, explicit
  Null versus empty/whitespace, defensive copies and bounded edits/pastes. Reject
  unsupported Unicode without normalization or silent mutation.
- Preserve minus/exponent/comma/leading-zero text; validation never repairs it into
  another value. Exact date capture and fixed INR/empty dependencies in persisted proof.
- Actual stage instance versus code/template/missing ID, duplicate IDs, mismatched
  cycle and foreign/unknown session-stamped options. No context read for invalid selectors.
- One explicit Save freezes before async work; rapid duplicates join current work,
  different inputs reject and old completions cannot overwrite recovered success.
- Actual fake transport requires original headers/tag/epoch and only the dedicated GET.
  No direct/fallback submission or scheduling/queue-drain call is installed.
- Explicit follow-ups use current engine authority; consumed/stale/foreign tokens,
  unobserved fresh core state and replacement sessions never trigger another write.
- Known rollback versus sticky uncertainty, committed-then-cancelled receipt,
  failed notification and exact retained outcomes give the fixed accurate messages.
- Cancelled UI waiter, reattached observer, never-entered observation job, detachment,
  repeated disposal and protected-save completion retain original engine identity.
- Auth-first/result-first success AND failure across tenant/user/epoch changes,
  stale 401, dismissal and late callbacks hide prior draft/result before republishing.
- Room: exact immutable pair identities/owner/farmer/cycle/instance/code, empty deps,
  preserved byte proof, no duplicate insert/notice and an independently seeded unrelated
  queue row. Held/synced retained rows do not become pending or eligible to resend.
- Synthetic verifier-less recovery may turn saved rows into INTEGRITY_HELD without
  changing the receipt; holder text must not claim current pending/dispatchable status.
- Bounded deterministic entry/closure witnesses and protected cleanup, not sleep-based
  interleaving assumptions. Source/method counts freeze only after independent review.

Headless tests do not establish composed controls, recomposition, semantics, real
ViewModel configuration retention or device lifecycle. Those require the next gate.

## Later isolated Compose package - separate scope and approval

After the first source slice is accepted, propose a distinct activityDraftIsolation
source set/package, not an extension to the accepted Home ten-case allowlist. Candidate
scope must explicitly include app/build.gradle.kts, new target/test manifests, an exact
class-filter ActivityDraftIsolationRunner, ActivityDraftScreenTest, an isolation README,
its source-authoring script and this design's execution notes. Freeze all exact paths,
package IDs, test identities and task restrictions before authoring those changes.

Use plain android.app.Application with only reviewed ComponentActivity/helper activities,
no production MainActivity, providers/services/receivers/aliases or permissions. Tests
must mount the actual screen and holder with terminal fake transport, synthetic auth
and controlled fixture state; replacing the entire UI boundary with fake success is
insufficient. Inspect merged AND packaged manifests/DEX/case identities and APK hashes
before any separately approved install. Device serial/user selection is explicit later.
No emulator, APK build, install or instrumentation is authorized now.

Compose requirements include zero mount/recomposition requests; exact taps and input
text; immediate working/read-only state; cancellation/dismissal and stale feedback;
explicit authorized follow-up actions; retained same-holder reattachment; unsupported
selector/Unicode rendering; and no generic Saved!/navigation effect. Count assertions
cover HTTP, IDs, persistence and notification, not just visible text.

Production typed navigation wiring is a later explicit list of existing callbacks and
routes, contingent on actual instance selection and owner-safe data delivery. The old
code-only paths stay blocked; no global containment override is authorized.

## Open production prerequisites and next handoff

Real HTTPS origin/deployment, controlled wire-level verification, conservative recovery
policy, process-death/recreated-operation/multi-window handling, safe edit/new-operation
policy and production UI installation remain separately unresolved gates. No outward
activity transport, automatic retransmission or stage transition is enabled by this UI.

WSL: independently review this design read-only, particularly lexical/null semantics,
actual instance selection, fake-only holder construction, duplicate/observer lifetime,
session/render gates, recovery-aware feedback and proposed first seven-file scope.
Return findings before source authoring. No new backend implementation is requested.

No files other than this design are authorized by the writer. No source implementation,
tests/builds, database/network/device operations, cleanup or Git mutations are approved.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Authoritative WSL review corrections - holder admission and publication

This section supersedes any less precise earlier wording. Design only; the seven-file
uninstalled scope and separate Compose gate remain unchanged. No closed API changes.

### Atomic holder-owned explicit follow-up admission

The holder owns one short, synchronous admission gate shared by initial Save,
duplicate Save, explicit follow-ups and disposal. It does not hold that gate while
calling the engine, coordinator, callbacks or suspension points. A follow-up click
atomically captures the exact current terminal result, requested action, original
form/session identity and presentation generation, and installs one pending admission
record BEFORE launching any coroutine. A second click cannot independently authorize
or consume engine authority. Same-action duplicate callers attach to this admission;
different-action callers are rejected. No queued click becomes a later implicit retry.
Initial/duplicate Save cannot bypass a pending follow-up and observe an obsolete ticket.

Use a holder-owned supervised worker, independent of a UI waiter. Install its
exactly-once completion fallback before starting/exposing it; cancellation before
worker entry finalizes the pending admission without engine calls. UI observer
cancellation only detaches that observer. It never cancels this worker or clears
the pending gate. An unentered observer is not evidence that follow-up work failed.

The admission record has explicit phases: queued, authorizing, authority retained,
ticket retained, rejected/never entered, or unresolved. Check cancellation and holder
generation immediately before authorization. authorize() is cancellable and may wait
for the previous engine worker/session guard. If it does not return an authority,
do not call follow(), retry authorize(), or infer a new core result. Preserve the
previous terminal evidence and require a fresh explicit action after known rejection.
If completion is not known, retain unresolved admission and deny further write actions.

Once authorize() returns, retain its opaque authority in the admission record and
perform a non-suspending handoff: recheck disposal/generation, call follow() at most
once, and retain its returned ticket before the next suspension. No dispatcher hop,
ensureActive(), callback or cancellable await occurs between returned authority and
that retained handoff outcome. A cancellation request in this interval does not
promise that follow() was prevented. Track the actual returned ticket or rejection.
If disposal already won admission, abandon the authority, close the engine, and do
not consume it. Do not re-expose abandoned authority on a new holder or account.

Disposal hides presentation immediately, marks the admission closed and then closes
the engine outside holder locks. A follow() already in progress may return a ticket
after disposal: retain it privately and cancel/observe it, never display it or lose
its identity. Engine close and follow may race; actual engine rejection or returned
ticket is authoritative. A thrown/failed attachment with unknown outcome is not
permission to repeat follow(). Preserve uncertainty and deny automatic replacement.

The exactly-once finalizer releases the pending admission only after its outcome and
any returned ticket are retained. It cannot overwrite a later generation or clear
another admission. Lost observation does not grant authority. Core REGISTERED,
rollback, receipt and uncertainty semantics remain exclusively the engine's policy.

### Ticket completion is not guarded feedback publication

ActivitySaveTicket.await() may complete BEFORE the engine's publish() runs. Its
result is private operation evidence, not display authorization. Never map a ticket
disposition directly to SavedLocal, AlreadyLocal, NotSaved or Unconfirmed feedback.
Do not treat an immediate null feedback() as definitive failure or cancellation.

The holder retains the result, then observes awaitWorker(ticket) for the SAME attempt
without locks. After worker completion it requests feedback(original observed lease)
through the existing guard, and reduces the returned fixed feedback only if form,
attempt, session and display generations still match. The worker-completion witness
must be explicit; no sleeps, polling loop or repeated start() to wait for publication.
The feedback call also rechecks the session; the holder's final reduction rechecks
disposal/generation so delayed guarded reads cannot republish hidden content.

Null feedback after worker completion means no publishable feedback, not rollback
or successful cleanup. Keep private evidence/tickets; show only fixed unavailable or
review guidance under a still-valid display session. Never infer a saved/not-saved
message from the retained result to compensate for null. An unresolved possible
commit must not become permission to create a replacement activity. Explicit action
availability still requires engine authorize(), not visibility of a feedback enum.
Cancelled workers can retain committed receipts while withholding feedback; hiding
feedback does not discard those receipts or manufacture rollback evidence.

### Exact stage-option provenance and eligibility

Replace the earlier tenant/user/epoch-only display stamp with an opaque, immutable
synthetic stage-option batch bound to the EXACT coordinator object and captured
lease: coordinator reference identity, selected persisted authentication state,
tenant/user/role and epoch. Require coordinator ownership of the supplied auth DAO.
Equal owner strings and epoch from another coordinator do not qualify. Never stamp
untrusted options from whichever session happens to be current at selection time.

The named fake harness constructs this batch from independently specified synthetic
read fixtures under its original captured lease. It explicitly records cycle ID,
cycle status ACTIVE, each actual stage-instance ID, parent cycle ID, stage status
ACTIVE and canonical display code. Missing/null/lowercase/aliased status rejects;
no IN_PROGRESS/STARTED alias or inferred ACTIVE. Reject inactive cycle/stage options,
unknown provenance, foreign coordinator, changed auth state/role/epoch, mismatched
cycle and duplicate instance identities before requesting context. Recheck the batch
binding at selection and Save admission, not only at constructor time. A display
copy must preserve the opaque provenance identity rather than rebuilding authority.

These fixture assertions establish selector provenance only in the isolated harness.
They are not SELF ownership, write permission or a production read attestation.
Fresh restricted GET/issuer validation must independently establish exact eleven-field
SELF/FARMER/ACTIVE context and match the explicitly selected actual instance. Reject
an ambiguous or unavailable server context even if the synthetic option looked valid.
No stage-code lookup, first-active fallback or template identity substitution is added.

### Additional deterministic regression requirements

- Pause one follow-up before authorize; concurrent identical clicks share its one
  admission, competing actions reject, and counts prove one authorize/follow path.
- Cancel before worker entry, during authorize, after returned authority and during
  follow attachment independently. Witness entry/return/ticket capture; no lost gate,
  no repeated follow, no duplicate IDs/reads/writes/notifications. Cancel a UI waiter
  separately and prove holder work survives. Cover disposal at each boundary.
- Pause the engine at BEFORE_FEEDBACK after the ticket completes. Assert that no
  success/failure feedback is displayed, release publication, await worker completion,
  then require the guarded message. Repeat with blocked/failed publication, cancellation,
  account/epoch change and dismissal. No result-to-feedback fallback may pass.
- Race a delayed feedback read with newer attempt/display generation; old reduction
  cannot overwrite current state. A committed receipt with cancelled publication stays
  retained internally without a false not-saved or current-pending claim.
- Supply equal owner/epoch values from distinct coordinators, changed full auth state,
  foreign DAO binding and restamped option copies; require denial before HTTP or IDs.
- Independently vary explicit cycle and stage ACTIVE status, missing/null/aliases,
  parent cycle, duplicate IDs and actual-versus-template IDs. Require valid original
  provenance plus fresh server agreement for the positive path; options alone never
  bypass context issuance. Recheck after a session change between selection and Save.
- Use bounded barriers and protected test cleanup. Counters independently establish
  no fallback request or persistence. None of these headless witnesses establishes
  composed rendering or production navigation provenance; those remain separately gated.

Source authoring remains paused pending independent read-only design re-review.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Source-only implementation inventory - independent review pending

Generated against accepted design SHA-256
6F94FD0667B78749E7432A5FCEB488C62F214AF1D4FC17D8584D42F48EE5C587
and Android baseline 773b6260b0e3a63e57604944ff810f96b08727af.
The retained generator preserves that original design pin. Do not rerun it on existing
targets. Five Kotlin source additions, this design and the generator are the seven-file
review scope. No existing engine, facade, context, storage, coordinator, navigation,
manifest or build configuration was changed. The screen has no installed caller.

The holder retains one admission before authorization, keeps engine objects private,
waits for worker completion before guarded feedback, and withholds replacement authority
after unresolved holder observation. Pending cancellation after authority return does
not imply no engine follow-up. Private completion handles are read-only waiter boundaries.
The named synthetic constructors always require terminal HTTP and explicit synthetic
persistence or a supplied in-memory Room fixture. No real-client injection is exposed.

Stage batches carry exact coordinator/DAO/lease provenance, explicit ACTIVE cycle/stage
values, unique instance identities and cycle binding. They are synthetic selector data,
not a production context issuer or permission attestation. Closed fresh-context checks
still authorize preparation. Raw lexical draft values are not filtered or coerced.

Host and Room method inventories are printed by the source-only generator. They are
authored assertions, NOT executed passes. Independent source review must confirm coverage
and identities before proposing a separate exact-class host runner. Actual Compose
rendering, semantics and device/lifecycle verification remain unestablished and separately
gated. No test or compilation ran while authoring/generating this tranche.

Production enablement, operation recreation, multi-window behavior, production context
origin/deployment, recovery policy and outbound synchronization remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## WSL source-review corrections - independent re-review pending

Terminal finalization commits the finished/unresolved state and guarded message under
one holder lock before notifying presentation observers. Ticket completion still does
not authorize presentation. A collector regression pauses before reduction and requires
its first saved view to be non-working, frozen and free of follow-up controls.

Save is disabled on the frozen screen. The holder still coalesces duplicate programmatic
save observation without mutation. Follow-up candidates are conservative display filters,
not grants: the engine remains the only authorize/follow authority. Successful inserted
or retained results, unresolved holder observation and unavailable fresh-core evidence
expose no follow-ups. Inapplicable requests return without replacing terminal feedback.

Authentication observation failure or completion closes the holder rather than retaining
a formerly valid observation. Cancellation retains normal cancellation semantics. The
display path rechecks provenance, converts concurrent epoch invalidation to detached
presentation and invokes closure only outside holder locks. Named synthetic constructors
expose deterministic attachment, dispatcher and view-boundary witnesses; these install
no production client and alter none of the closed engine/storage APIs.

Additional authored host cases cover terminal collector delivery, inappropriate actions
after inserted/retained success, auth stream failure, a concurrent provenance transition,
disposal during session authorization and ticket attachment, cancellation before initial
holder entry after an engine receipt exists, failed publication and session replacement
during blocked success/failure publication. Room and model sources are unchanged.

These are source assertions only. No compilation, test, instrumentation, database,
network or Git mutation was performed by the correction. The retained generator was
updated statically; its accepted design pin remains unchanged. Do not rerun it.
The seven-file uninstalled scope and separately gated Compose verification are retained.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Fresh-core observation candidate correction - independent re-review pending

Candidate suppression now includes every registered engine result lacking a fresh
latestCoreState, regardless of CANCELLED, PREPARATION_DENIED or other detail spelling.
The existing OBSERVATION_UNAVAILABLE check remains. This only narrows presentation;
the closed engine's authorization remains unchanged and authoritative.

The added regression first establishes a real engine CANCELLED result with registered
true, null latestCoreState and OUTCOME_UNCONFIRMED. A one-shot auth-storage read failure
at the explicit observation boundary prevents fresh core observation without changing
the observed login stream. It verifies engine reconciliation denial, then repeats the
same witnessed path through the actual holder and requires no follow-up candidates,
no replacement message and no persistence. No synthetic ActivitySaveResult is forged.

Holder, holder regression, retained generator and these notes are the only corrected
files. Model, screen, Room test and closed engine identities remain unchanged. The
generator was synchronized statically and its original accepted design pin preserved.
Authored inventory is 42 holder methods and 11 Room methods; none executed here.
No generator rerun, compilation, tests, databases, networks or Git mutations occurred.
Compose verification and production enablement remain separately gated.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Accepted activity-draft headless evidence closeout

WSL independent retained-evidence review accepted 53/53 focused methods: 42 in
ActivityDraftHolderTest and 11 in ActivityDraftFormRoomHostTest. Both suites have zero
failures, errors and skips. Exact suite, class and source-method identities were
confirmed. The retained invocation selected exactly these two classes; historical
XML reports under prior-xml were excluded from the acceptance decision.

This closeout supersedes earlier pending-review and authored-only status wording as
CURRENT STATUS for the headless tranche. Historical design, correction-time no-run
statements and source inventories remain intact as records of those earlier stages.
The generator is historical source provenance: do not update its original accepted
design pin or rerun it. No generator or Kotlin source changes accompany this closeout.

Retained local evidence directory:
app/build/activity-draft-host-d79e3ec0-c925-4e4e-bdb0-8af1624a101f

| Artifact | SHA-256 |
| --- | --- |
| summary.txt | DA15C5306FE7C8499290A8288B9C1C07C98011BCDDC3861F9300DCCCCEB0A0D1 |
| ActivityDraftHolderTest XML | 16F382730108F45B0AED899106756DB6E9242CFEA24A01C10D4E6C7B1556C7D4 |
| ActivityDraftFormRoomHostTest XML | 5E1A61EAB7118266D0373E0A23E999CEF664E97490AB30689482D3F0B103EF5C |

The reviewer confirmed Gradle exit/console consistency, identical before/after
manifests, all 33 current input hashes matching, strict UTF-8 and clean bounded
privacy scans. Those 33 inputs comprise seven reviewed files, seventeen closed
implementation inputs and nine supporting inputs. The recorded execution was offline,
terminal-fake-only and synthetic/in-memory Room, with task rerunning and build and
configuration caches disabled. The external 900-second wait did not authorize process
termination, automatic correction, retry or cleanup.

Evidence supports the exercised lexical draft model, stage-instance/session provenance,
holder-owned admission and duplicate handling, cancellation and disposition retention,
guarded feedback ordering, observation-failure containment and synthetic paired storage.
It includes the registered-but-unobserved core candidate suppression and conservative
feedback following verifier-less recovery. This is not a new general recovery policy.

Limits are explicit: no Compose rendering, semantics, recomposition, device lifecycle,
production ViewModel/configuration retention, process-death or multi-window behavior
is established. There was no live HTTP/backend/TLS interoperability evidence. Consistent
retained source hashes do not independently attest linkage of compiled artifacts to
those sources. Successful local persistence is not server confirmation, proof of current
PENDING state, permission to retransmit or a production-readiness decision.

No completed engine, wire, issuer, local-save, storage or dispatch suite was reopened.
The dedicated screen remains uninstalled. Production navigation, manifests and build
configuration were not changed by this seven-file source tranche. Separately reviewed
isolated Compose packaging/artifact inspection and separately approved execution remain
necessary before any claim about actual UI rendering or device behavior.

Exact proposed final review/staging scope (not staging authorization):

1. app/src/main/java/com/agrios/app/ui/activity/ActivityDraftModel.kt
2. app/src/main/java/com/agrios/app/ui/activity/ActivityDraftHolder.kt
3. app/src/main/java/com/agrios/app/ui/activity/ActivityDraftScreen.kt
4. app/src/test/java/com/agrios/app/core/sync/ActivityDraftHolderTest.kt
5. app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityDraftFormRoomHostTest.kt
6. docs/android-activity-isolated-form-design.md
7. tools/prepare-reviewed-activity-draft-ui-source.ps1

Exclude all build outputs, retained evidence, XML, console logs, backups, external
operator scripts and unrelated changes. Final independent read-only commit-readiness
review precedes separate staging/commit/push authorization. No rerun is requested.

Production installation, real origin/networking, scheduling, UI submission, automatic
activity retransmission, operation recreation and stage-transition rollout remain
blocked. PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.
