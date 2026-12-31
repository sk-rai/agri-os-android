# Activity context admission - restricted self-subject design

Design only. Android baseline: `d7b248425fad8858d2bd2049622298a06ef3a65d`.
The local-save core and its accepted 28 host tests are closed. Storage, wire and
dispatch verification remain closed. No code, read request or installation is
authorized by this document. Backend source authority remains the reviewed recovery
commit `ee522f68ce68fa18d88b729accda73160ab24c48`; merge/deployment are not established.

## Goal and scope

Design a trustworthy issuer for ActivityLocalContext plus ActivityLocalContextAdmission
without changing the closed local-save API. A future production composition must obtain
both from the issuer, never supply its own always-true callback or assemble authority
from form/navigation/cache values.

The first supported subject is deliberately narrow: the authenticated FARMER principal's
own server-existing cycle and an explicitly selected server-existing stage. Assisted,
assigned, staff/admin, cross-persona, unlinked and mobile-only subjects are deferred.
Local-only cycles/stages, missing stage selection and queued stage dependencies are
also deferred. The issued dependency list is explicitly empty. No stage is created,
started, repaired or inferred by this boundary.

## Read-only Android observations

- [ActivityLocalSave](../app/src/main/java/com/agrios/app/data/repository/ActivityLocalSave.kt)
  snapshots the context and calls its admission capability before identity allocation.
  Admission must therefore compare frozen values and lease identity, not require the
  same ActivityLocalContext object reference after snapshot().
- [AgriOsApi](../app/src/main/java/com/agrios/app/data/remote/api/AgriOsApi.kt)
  tags getCropCycles optionally, but getCropCycle(id) has no captured-lease parameter.
  Do not change legacy signatures or silently treat an untagged result as bound.
- [CropCycleDtos](../app/src/main/java/com/agrios/app/data/remote/dto/CropCycleDtos.kt)
  has nullable farmer/stage IDs, default status/collections and no explicit tenant or
  farmer-user link. DTO values alone cannot establish the required provenance.
- [AuthInterceptor](../app/src/main/java/com/agrios/app/core/network/AuthInterceptor.kt)
  supports QueueDispatchLease tags, rejects a stale/mismatched coordinator before its
  sole proceed and binds protected 401 handling to that lease. It does not establish
  business-subject authorization by itself.
- [SessionRoutePolicy](../app/src/main/java/com/agrios/app/core/network/SessionRoutePolicy.kt)
  treats cycle detail as protected, unlike reference template GETs.
- [CropCycleCache](../app/src/main/java/com/agrios/app/core/cache/CropCycleCache.kt),
  Home display scopes, navigation IDs, local owner stamps, recommendations and
  [StageReadPolicy](../app/src/main/java/com/agrios/app/ui/cropcycle/StageReadPolicy.kt)
  are not mutation-admission authorities. Viewing and logging policies differ.

Other checkout changes remain unattributed and outside this design.

## Mandatory backend contract gate - unresolved before implementation

Preferred route: one fresh `GET /api/v1/crop-cycles/{id}` under the captured lease.
Do not infer that this route is sufficient from its current Android use or HTTP 200.
WSL must inspect the pinned backend read and queued activity authorization paths and
establish whether this restricted source can prove the following:

1. Authentication resolves the active persisted principal and checks actor/tenant
   header consistency, rather than trusting client-supplied scope alone.
2. For the proposed self FARMER profile, detail access enforces the principal-to-farmer
   user link and tenant ownership, or exposes sufficient explicit same-response facts
   to validate that relationship locally. Tenant-only/read-only access is insufficient.
3. The selected cycle belongs to that authorized farmer and tenant. Identify the exact
   response fields and SQL/authorization predicates supporting each relationship.
4. Every returned stage instance is scoped to that cycle and tenant. Confirm that the
   emitted stage ID is the kind accepted by requested_stage_id in queued activity CREATE,
   not a template/definition ID with a different meaning.
5. Report exact wire names, nesting, presence/nullability, tenant/subject fields, stage
   ID/code uniqueness and canonical status/role spellings. Do not substitute DTO defaults.
6. Explain inactive/archive/revocation and persona restrictions: which facts the read
   exposes or guarantees, which are write-side-only, and which the client cannot prove.

The proposed initial eligibility subset is exact role FARMER, cycle status ACTIVE and
selected-stage status IN_PROGRESS. This is intentionally narrower than UI viewing
helpers. WSL must confirm those canonical values and relevant restrictions before
implementation. If the backend uses another canonical spelling, revise this design;
do not add runtime aliases, normalize missing statuses or infer the first active stage.

Tenant presence policy must be frozen from that review: require an explicitly emitted
tenant field when the contract emits one. An absent tenant may be supported only if
the reviewed route contract intentionally omits it AND establishes an equivalent exact
tenant-scoped relationship. Absence never means 'copy the current tenant and trust it'.

If the preferred read lacks the self-subject binding, STOP. Return the precise contract
gap and smallest separately approvable alternative; no backend implementation is
authorized here. Do not silently join unrelated cached records or multiple GET results
and claim an atomic authorization snapshot. Do not invent a permission field/token.

## Proposed request and response boundary, conditional on that gate

Use a dedicated internal ActivityContextReadApi with a required non-null @Tag lease,
@Streaming and raw ResponseBody. The only candidate operation is the exact cycle-detail
GET. No POST/PATCH, generic @Url, reference route or fallback is provided.

Check that the supplied coordinator belongs to the intended AuthDao and that the lease
is current before the read. The dedicated client uses the existing interceptor and
backend origin, disables connection retry and all redirects, and has a bounded 15-second
call timeout. Do not reuse the unbound generic read repository or install this client
in the application during the initial fake-transport implementation.

Only an explicit future user action requests context. No constructor, mount,
recomposition, account change, timer, retry or cache miss launches a request.
Selection cycleId/stageId must be canonical UUID strings. They are selectors, not
authority. An optional expected farmer selector must match the validated response,
never supply its farmer identity. No caller-supplied tenant, actor or stage code wins.

Require HTTP 200 and the reviewed exact identity/status fields. Validate selected cycle
ID, farmer relationship and unique selected stage membership, ID and canonical code.
Reject duplicate/ambiguous stage identities/codes, missing/null/mistyped critical
fields, mixed parent relationships and unsupported identity/status variants.

Use a separate presence-aware response reader; do not widen the closed activity-wire
or dispatch parsers, existing DTOs, profile cache or shared clients. Proposed ceilings:
1 MiB per body (declared and unknown-length streams), depth 32, 32,768 nodes counting
both values and member names, 262,144 decoded UTF-8 bytes per string, 1,024 characters
per numeric token. Validate strict UTF-8, scalar strings, BOM, decoded duplicate keys,
trailing input and limits before materializing unbounded content. Unknown display
fields may be ignored only after bounded strict parsing; never promote them to facts.

Stage codes must already be canonical within the accepted ASCII code profile and
length limit. No Unicode normalization extension, alias or display-name substitution.
Missing/denied/invalid responses produce fixed sanitized unavailable/rejection results,
no row writes, issuer receipt or cache-based permission. Cancellation propagates.
Close all response bodies. No payload, header, token or raw exception logging.

## Issuer lifetime and capability consumption

The issuer is a per-form runtime object with a request generation. Starting a new
explicit issue operation invalidates earlier unconsumed capabilities and disqualifies
older responses. Dismissal explicitly invalidates the generation. Cancellation is not
the sole isolation mechanism. No session/issuer mutex is held through HTTP or parsing.

Recheck the exact original coordinator/state/epoch after the response and at publication.
Only then create a redacted, nonserializable bundle containing the validated tuple,
its ActivityLocalContext and a privately created admission callback. Drop raw response
content; retain no JWT copy, credentials, device key, DB row or permission in durable
storage. The existing runtime lease reference is not serialized, logged or scheduled.

Admission must bind the exact owner, coordinator/lease identity, farmer/cycle/stage
ID/code, empty ordered dependencies, issuer generation and capability instance. The
factory's context.snapshot() may copy the value object: value equality alone is NOT
capability issuance, while reference equality of that copied context is not required.
The callback closure supplies the unforgeable issuer-instance/receipt binding.

Use an injected monotonic clock. The proposed maximum issue-to-preparation window is
60 seconds measured from request start, not response arrival or wall clock. Backward
time, invalid elapsed arithmetic, expiry, invalidation and session replacement reject.
Confirm generation and time again after any suspension used to check the lease.

At admission, atomically consume that capability once while checking the original
lease and immutable tuple. Concurrent prepares cannot obtain two grants/identity pairs
from the same capability. Consumption is the local admission linearization point;
later issuer invalidation cannot rewrite that already admitted historical fact.

Once consumed, it cannot prepare another command. If preparation fails or is cancelled
before a command is returned, no persistence was authorized by issuance alone. A future
controller may explicitly obtain new context only after establishing no retained or
uncertain local operation exists. It may not replace a possibly saved operation.

After a command is successfully frozen, its explicit retry/reconciliation uses the
existing same-command rules, original lease and immutable proof; it does not issue a
new context, UUID or activity. Do not change the closed core to add implicit revalidation.

## Freshness and authorization limits

This proves reviewed point-in-time provenance for local preparation, not a server
permission token or guarantee that future submission will be accepted. TTL applies at
capability consumption, not continuously through later save/reconciliation/dispatch.
The closed local-save API does not re-run business admission at physical DB commit.

A future UI controller should resolve, prepare and initially save as one explicit
action rather than retain an editable admitted command indefinitely. Even so, server
farmer links, roles, cycle/stage status or permissions may change after the read.
The existing backend must reauthorize at activity dispatch; local receipt, read success
and issuer capability never bypass its write-side checks or locks.

If a requirement instead demands atomic/current server authorization at local commit
or offline revocation enforcement, this design is insufficient. Stop for a separate
contract decision rather than claim that extra reads, TTL or the session mutex prove it.

No issuer cache, owner adoption, persistent capability or offline cache-only admission.
Process restart discards the issuer and its capabilities. No worker or UI is enabled.

## Candidate implementation scope after contract/design acceptance: seven files

1. app/src/main/java/com/agrios/app/data/repository/ActivityContextIssuer.kt
   Per-form generation, validated tuple, single-use admission capability and expiry.
2. app/src/main/java/com/agrios/app/data/remote/api/ActivityContextReadApi.kt
   Required-tag dedicated read declaration and isolated uninstalled adapter construction.
3. app/src/main/java/com/agrios/app/data/repository/ActivityContextResponseBoundary.kt
   Bounded parsing and exact reviewed relationship/status checks.
4. app/src/test/java/com/agrios/app/core/sync/ActivityContextIssuerTest.kt
   Fake response/clock/session tests and in-process request/tag/header inspection.
5. app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityContextAdmissionRoomHostTest.kt
   Synthetic context admission into the unchanged local-save core and in-memory Room.
6. tools/prepare-reviewed-activity-context-source.ps1
   Future operator-run source authoring only.
7. docs/android-activity-context-admission-design.md
   This proposal, contract decision, future execution instructions and evidence closeout.

Do not modify the closed core/store/wire/dispatch/coordinator/interceptor, generic DTOs,
legacy API signatures, caches, forms, navigation, schema or workers. If the reviewed
backend route cannot meet the gate, revise the proposal before authoring these files.

## Required focused regression design

- Exact route/method/tag and injected captured-lease headers with a fake HTTP boundary;
  redirects/retry prohibited, stale admission never proceeds, no real network in tests.
- Independent synthetic subject facts: authorized own farmer/cycle/stage succeeds;
  other user/tenant/farmer/cycle, ambiguous stage and template-vs-instance mismatch fail.
- Missing/null/defaulted/mistyped IDs, tenant policy, roles/statuses, stage codes,
  duplicate keys/rows, malformed encoding and all parser limits fail without authority.
- Otherwise-valid responses at/over body/string ceilings; reader-level distinguishable
  depth/node failures when schema-valid examples cannot reach those ceilings.
- Account switch, same-owner new epoch, new generation, dismissal and reversed response
  order suppress stale capability publication; auth-read failure fails closed.
- Monotonic expiry/backward-time boundaries, concurrent capability consumption, copied
  context value matching, tuple tampering and cross-issuer capability misuse.
- Exactly one granted capability can prepare one command; denied admission allocates
  no IDs and inserts nothing. No cache/default/stage-dependency/assisted fallback.
- In-memory integration: admitted tuple matches the exact persisted owner/farmer/cycle/
  stage and empty dependencies; stale or disqualified context writes no rows. Issuance
  itself performs no local data writes or scheduling and cannot trigger transport.
- Prepared-command retry/reconciliation remains governed by the unchanged local-save
  core; capability age is not misrepresented as a later commit/dispatch authorization.

Tests and final method counts require separate source review and exact-class execution
approval. No completed suites, live services, existing databases or devices are reopened.

## Next gate

WSL: perform read-only backend contract verification of the preferred read route and
the queued write authorization path, then review this design. Return exact supporting
predicates/fields or the smallest blocking gap. Do not implement, run services/tests,
query data, merge or deploy. No live access or new backend tranche is authorized.

Android: incorporate the verified contract decision before requesting source-only
implementation approval. Context issuance/installation, scheduling, transport, activity
UI submission, automatic retransmission and stage-transition rollout remain blocked.
Identitycap/native and general sync-corpus work remain paused.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Authoritative backend-contract review corrections

This section supersedes earlier route, status and absolute no-write proposals.
Android implementation remains paused pending a separately approved backend contract.
The candidate seven-file Android scope remains conditional and unchanged.

### Existing cycle-detail GET is insufficient

At backend commit ee522f68ce68fa18d88b729accda73160ab24c48, cycle-detail visibility
uses the union of own_farmer_ids and assigned_farmer_ids. FARMER login role does
not exclude concurrent operational/assignment capabilities.

The response does not distinguish which relationship granted access. Therefore
HTTP 200, tenant scoping, matching selectors and FARMER role cannot establish the
exclusive self-farmer relationship required here.

Do not implement this issuer against the existing cycle-detail GET. Do not change
that endpoint's assisted visibility, infer ownership from role, or silently add
cache/multi-read joins as replacement proof.

### Required restricted eligibility

The corrected first profile requires:

- Authenticated persisted role FARMER.
- Explicitly verified active, non-archived self-farmer relationship:
  Farmer.user_id equals the authenticated principal's user ID, with exact tenant.
- Cycle status ACTIVE.
- Selected stage status ACTIVE, not IN_PROGRESS or a client-side alias.
- Exactly one active stage under the cycle/tenant, using selection semantics
  consistent with the queued CREATE command.
- Requested stage ID is the actual stage-instance UUID.
- Requested stage code exactly matches that instance's canonical code.
- Empty dependencies.

The existing detail response's stage IDs are instance IDs, and its stage query
establishes cycle/tenant parentage. It omits tenant, actor and self-relationship
facts, and does not independently prove every is_active or revocation condition.

Do not hide ambiguous ACTIVE rows by filtering them away and then claiming unique
active-stage cardinality. The backend contract must define lifecycle predicates
and their relationship to the existing CREATE selector explicitly.

### Dedicated read-contract prerequisite

WSL recommends a dedicated read-only endpoint, provisionally:

GET /api/v1/crop-cycles/{cycle_id}/activity-context

This is a proposed contract, not an existing or deployed endpoint.

Before Android source implementation, separately specify and approve its exact
request/response contract and authorization predicates. It must derive tenant,
actor and role from the active persisted principal, require a valid persisted
tenant association, and require the cycle's farmer to be that principal's active,
non-archived self-farmer. Assignment/admin visibility cannot substitute for ownership.

The minimal response must explicitly identify authenticated tenant and actor,
the SELF relationship, farmer, cycle identity/status and the unique eligible
stage-instance identity/code/status. Missing, null, ambiguous or unauthorized
relationships fail closed with sanitized nondisclosing errors.

Freeze schema version, field names/types/presence, lifecycle rules and errors in
the backend specification. Do not invent permission fields, signed capabilities,
replacement activity IDs or changes to CREATE/replay/wire/storage contracts.

This establishes point-in-time eligibility only. Queued CREATE still performs
authoritative write-time validation. Backend merge, deployment and live access
remain separately gated.

### Issuer side effects versus existing session protection

The issuer must create no activity, activity intent, outbound event, persistent
cache permission or scheduling side effect. Issuance itself does not save or dispatch.

This is NOT an absolute ban on existing authenticated-session protection.
Protected HTTP 401 handling may invalidate stored authentication and perform
existing protective departure/queue maintenance through the unchanged interceptor
and coordinator.

Do not bypass that protection to manufacture a no-write result. A stale captured
401 must not invalidate or adopt a replacement session. Tests must distinguish
issuer-created business writes from permitted existing session invalidation and
protective changes to previously retained rows.

### Consumption lock order

Use the existing coordinator's withCurrentLease operation for atomic admission,
with one consistent lock order: session guard, then short issuer-state lock.
Recheck generation, monotonic elapsed time, immutable tuple and single-use state
inside that consumption boundary.

Issuer-only invalidation may take its short state lock, but must not acquire the
session lock while holding it. Release issuer locks before other session checks.
No session or issuer lock spans HTTP or parsing.

Release both locks before invoking the closed ActivityLocalSave.prepare path.
Its admission callback may perform the guarded capability consumption; do not
invoke the whole preparation path while already holding the coordinator mutex.

### Next work and preserved boundaries

WSL/backend: return a design-only specification for the narrow read contract,
including proposed source scope and disposable-test requirements. Implementation
and execution require separate approval; this document does not authorize either.

Android: incorporate the accepted backend contract before resuming source authoring.
Do not reopen completed local-save, storage, wire or dispatch verification.

Production context issuance, scheduling, transport, activity UI submission,
automatic retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Backend prerequisite complete and source-only issuer checkpoint

This section supersedes historical pending-contract and preferred-cycle-detail wording.
Backend authority is f2554b6378624a6a7cf7ad7626e72f6d582d213f on
codex/backend-reviewed-recovery-20261114. The supplied WSL handoff reports independent
acceptance of HTTP-contract and disposable PostgreSQL evidence and verified push.
Backend merge, deployment and live interoperability remain unestablished here.

The sole declared read is GET crop-cycles/{cycle_id}/activity-context. Its successful
v1 response has exactly eleven mandatory non-null string members: context_version,
tenant_id, actor_id, role, relationship, farmer_id, crop_cycle_id, cycle_status,
stage_instance_id, stage_code, stage_status. Require crop_activity_context.v1,
FARMER, SELF, ACTIVE cycle and ACTIVE stage; all five identities are canonical UUIDs.
The backend independently establishes direct self ownership and exactly one ACTIVE
candidate before additional lifecycle filtering. Android never reconstructs that
projection from general cycle detail, caches or assignment visibility.

The issuer checks original lease owner, selected cycle and actual stage-instance UUID,
optional expected farmer, canonical ASCII instance code and empty dependencies.
Every non-200 (including 304) and malformed success denies issuance. Existing protected
401 invalidation/departure behavior remains unchanged; stale 401 cannot adopt or clear
a replacement session. No issuer-created business rows, cache authority or scheduling.

New code is UNWIRED. The dedicated Retrofit declaration has a required lease tag.
The only supplied client factory REQUIRES a terminal fake responder; it never calls
proceed and cannot create a socket. It retains the existing AuthInterceptor and origin,
disables redirects and connection retries and bounds calls at 15 seconds. No production
factory, composition, worker, UI action or automatic request is installed.

Per-form request generation invalidates prior grants on every issue, including invalid
selectors, and on explicit dismissal. Publication and single-use consumption take the
session guard before the issuer monitor; no locks span HTTP/parsing or full local-save
preparation. Consumption compares the frozen tuple after context.snapshot copying.
The 60000ms monotonic window is inclusive, starts before the request and applies only
at issuance/consumption, not later persistence. Backward elapsed time/overflow rejects.
No identity allocation, persistent capability, permission token or implicit retry.

### Source-review corrections before any execution

Fake Retrofit construction now has a private constructor and accepts the DAO,
coordinator and terminal responder together. No overload accepts an arbitrary client.
The outer response interceptor receives the result after unchanged protected-401
handling, discards every non-200 body without reading it and supplies an empty body
before Retrofit's unsuccessful-response buffering. Success streaming limits remain
unchanged. Declared oversized and unknown-length error streams are tested through
the actual fake HTTP/Retrofit boundary with zero-read and closed-source witnesses.

An authentication-storage read failure must deny issuance without transport fallback,
capability publication or issuer-created writes. The successful Room regression
independently checks exact persisted intent columns, JSON payload, frozen wire and
empty dependencies rather than substring presence or proof-verifier agreement alone.
There are now 22 issuer/parser and 10 Room methods authored; none executed here.
The independent response reader caps body bytes at 1048576 for declared and unknown
length streams, depth at 32, nodes at 32768 (values AND member names), decoded strings
at 262144 UTF-8 bytes and number tokens at 1024 characters. Strict UTF-8/scalars,
no BOM, duplicate decoded keys or trailing document. Limits are checked before appending
complete decoded scalars. Because schema-valid fields cannot reach the structural or
string ceilings, isolated reader tests require distinct fixed rejection categories.
Body-cap tests use an otherwise-valid response padded with JSON whitespace.

Seven-file review scope remains the five new Kotlin sources, this design and retained
source generator. Closed local-save, Room schema/storage, wire, dispatch, coordinator,
interceptor and generic workers remain unchanged. Source methods are authored evidence
only; no compilation, test execution, generated mapping or runtime result is claimed.
The Room fixture is in-memory and uses plain android.app.Application. Fake service
responses do not independently establish backend authorization or live interoperability.

Next gate: independent read-only WSL source review, then separately approved exact-class
host execution if accepted. Do not run the generator twice or include build/evidence
outputs in commit scope. Keep original design pin in this historical generator even
after future evidence closeout updates this document.

Production issuer installation, networking, scheduling, activity UI submission,
automatic retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

## Accepted focused context-issuer host evidence

This closeout supersedes earlier pending-review, unexecuted-test and next-execution
wording for this seven-file tranche. Historical design and generator text remain
retained as provenance, not current execution instructions. No rerun is required.

WSL independently accepted the retained focused evidence: ActivityContextIssuerTest
executed exactly 22 expected methods and ActivityContextAdmissionRoomHostTest exactly
10 expected methods; total 32 tests, zero failures, errors or skips. The review
confirmed exact suite/class/method identities, successful Gradle execution, identical
before/after manifests, all 25 current input hashes and clean bounded privacy scans.

Retained local evidence directory:
app/build/activity-context-host-d489a792-0cf1-4bad-8197-6070b75d81c1

Retained SHA-256 identities:

- ActivityContextIssuerTest XML:
  A8A2EBAA8AA98AE48F83D35806B6AC30394A04CD471CE66BC988C103F689336E
- ActivityContextAdmissionRoomHostTest XML:
  458AD62670DE7DBF3BC10BBA406A785BAB84AC25BFA7F86C76236E71DCE91CD4
- summary.txt:
  FF26026F039EB3539540F285FAEBDC31089DAB5FA9D49B13AAAA21900D1CA346

The retained invocation records exact-class offline host execution with the host
task guard. The runner reports unchanged seven reviewed, nine closed and nine
supporting inputs, Gradle exit code zero, strict UTF-8 and zero bounded privacy
matches across console and XML (16777216-byte per-file scan ceiling). Invocation
and source manifests are retained evidence; XML alone does not establish flags
or unchanged inputs. WSL reviewed those separate artifacts as part of acceptance.

This supports the exercised strict response boundary, owner/selector binding,
generation invalidation, single-use consumption, monotonic freshness, fake-client
socket isolation, error-body disposal, protected-401 handling and synthetic Room
admission into the unchanged local-save core. Issuance itself is not persistence,
scheduling or permission to submit, and a successful context read is point-in-time
eligibility rather than durable server authorization.

Limits: focused host and in-memory Room evidence only. Retained source hashes and
method correspondence do not independently attest the exact compiled binary/runtime
linkage. No real HTTP/backend interoperability, production issuer installation,
device behavior, process-death recovery, deployed backend contract or production
readiness is established. General Unicode parity remains unresolved; the producer
retains its accepted ASCII-only default and fixture-specific test limitations.

The historical generator is unchanged, including its original design hash pin
03C09A9F5724A946C95DE68F025971E3C9270BCB72706AA26BC1D2247F47F372.
Do not rerun it against existing targets. This documentation-only closeout is not
required to match the generator's historical pre-execution documentation append.

Final commit-readiness scope remains exactly:

1. app/src/main/java/com/agrios/app/data/remote/api/ActivityContextReadApi.kt
2. app/src/main/java/com/agrios/app/data/repository/ActivityContextResponseBoundary.kt
3. app/src/main/java/com/agrios/app/data/repository/ActivityContextIssuer.kt
4. app/src/test/java/com/agrios/app/core/sync/ActivityContextIssuerTest.kt
5. app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityContextAdmissionRoomHostTest.kt
6. docs/android-activity-context-admission-design.md
7. tools/prepare-reviewed-activity-context-source.ps1

Next gate is independent read-only final scoped diff/commit-readiness review.
Staging, commit and push require separate approval. Exclude app/build, XML, console
logs, evidence, backups and unrelated checkout changes. No cleanup is authorized.

Production installation, networking, scheduling, activity UI submission, automatic
retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.
