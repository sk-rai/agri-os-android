# Queue-only activity integration — proposal for review

Design only. Activity submission, direct fallback and stage transitions remain
blocked. Backend authority is commit
`ee522f68ce68fa18d88b729accda73160ab24c48` on
`codex/backend-reviewed-recovery-20261114`. That commit is not evidence of
merge, deployment or compatibility with any running backend. No runtime
digest, schema, endpoint, or executable fixture work is authorized here.
Identitycap/native, sync-corpus and canonical fixture/vector work stay paused.

## Identity and local commit

Capture the form's exact authenticated lease and explicit farmer/cycle/stage
business context before preparing an operation. Never infer the farmer from
the active user or first local record. Require proven context provenance;
cached server projections do not confer mutation authority.

Allocate one activity UUID and one event UUID per prepared intent. Use
`crop_activity`, `CREATE`, client version 1, and set entity ID and
payload activity ID to the same activity UUID. Include explicit farmer and
cycle IDs and requested stage ID/code; absent optional values are intentional.
Preserve dependency order and multiplicity. Never rebuild a submitted intent
under a different session, replace its IDs, or fall back to direct submission.

A future additive migration must provide an owner-bound local activity intent
and immutable canonical text/version/digest associated with its queue row.
Specify exact columns and preservation tests in a separate storage patch.
Legacy activity rows without this proof remain quarantined; no backfill from
current authentication. In one lease-guarded Room transaction, insert the
activity intent and its queue event or neither. Enqueue collision requires
exact owner and retained content equality, never overwrite or owner upgrade.
Schedule bound immediate work only after commit and before suspending UI
feedback. Say “Saved locally / pending sync”; scheduling failure is not
write rejection. UI feedback must still match the originating lease.

## Activity-specific intent digest and wire preservation

Use `crop_activity_intent.v1`, not the paused general sync-event canonical
profile or byte codec. Independently implement the reviewed activity command's
normalization, field set, nulls, limits and serialization after separate
approval. Do not calculate expectations from the backend response.

The digest includes captured tenant and actor, explicit farmer/cycle/activity,
requested stage, every business field in `activity_command.py`, and SYNC
origin event/type/operation/version/dependencies. NFC text, normalized code
fields, canonical UUID/date strings, exact decimal strings, JSON key sorting,
UTF-8 and escaping must match that source. Apply shared request-schema bounds
before enqueue; do not use floating-point form values to recover decimals.
Queued decimal payload values are canonical strings, including quantity,
area, dosage, cost, GPS and duration. Pin the schema's default currency rule.

Crucially, this backend ingress also includes `sync_envelope_canonical`
in the intent. Reproduce `sync_envelope.v1` tagging of the exact received
event: field presence, nulls, string values, boolean values, numeric tokens
and Decimal spelling, sorted object keys, and array order/multiplicity.
The version token must be the positive integer spelling selected locally.
Select a closed, fully specified envelope shape at preparation time; retain
it and transmit without Gson adding, removing or coercing values. Keep
metadata immutable as part of that envelope. Do not put the locally computed
intent digest into the envelope and create a circular binding.

The outer canonical intent uses sorted keys, compact JSON and unescaped
Unicode as specified by Python's serializer; SHA-256 is over its UTF-8 text.
Persist canonical text, version, digest and exact wire representation before
dispatch. Verify serialization parity with independently reviewed synthetic
activity-specific expectations before enabling a producer. This is not
permission to reopen the paused general corpus. If exact wire parity cannot
be established, keep the activity blocked rather than weaken comparison.

## Admission, claims and uncertainty

Reuse whole-batch atomic reservation, immutable owner and content snapshots,
and the exact initiating lease before network admission. Do not route this
activity through the old `ActivitySubmissionCoordinator` direct/fallback
path. For the first slice, use activity-only batches to avoid changing legacy
entity acceptance rules.

After reservation, any timeout, lost response, malformed correlation,
missing detail, session replacement, process interruption or settlement
mismatch leaves the operation `UNCERTAIN_HELD`. Existing reservation and
claim fields must remain intact; a separately reviewed persistence change
must distinguish this disposition durably from ordinary pending work.
Never release, delete, repair or rearm it automatically, including on owner
return, worker restart, new tap or reauthentication. Keep contradictory
evidence without rewriting settled content.

WorkManager `Result.retry()` is not authority to retransmit a claimed row.
Test every periodic/manual/immediate, recovery and repair entry point:
held activity IDs must never be selected again. A stale trigger must never
observe or process a replacement account's queue. Do not introduce an
automatic reconciliation endpoint or treat list absence as proven noncommit.
Manual reconciliation or retransmission is a separate policy decision.

## Correlated acceptance and other outcomes

Extend the response DTO with presence-aware `accepted_details`. Legacy
`accepted` strings alone cannot settle an activity. Require exactly one
accepted ID and detail per accepted event, with no competing failed or
conflict outcome for that event. Rejected and omitted events follow the
whole-response gate below; not every submitted event must be accepted.
Compare detail event ID, entity type, entity ID,
`activity_id`, `intent_version` and lowercase `intent_sha256` with the
locally retained identity and digest. Only `COMMITTED` or `EXACT_REPLAY`
can qualify. EXACT_REPLAY describes backend evidence; it does not authorize
another client transmission.

Reject duplicate, foreign, missing, unsupported or contradictory detail
entries before any settlement. Reordered unique entries may map by exact
event ID. Require the original active owner/lease, claim and full retained
snapshot in the Room settlement transaction; atomically mark the local
activity and its queue row synced only when those conditions hold.
Never adopt the response's digest as the expected value or mark an activity
confirmed because HTTP returned 200.

Correlated explicit rejection/conflict is retained as a non-success outcome,
not automatically requeued; sanitize diagnostics and do not infer absence of
all server-side effects. Rejection diagnostic audit is distinct from a
business activity/economic effect. Missing or uncertain correlation remains
held. Replacement accounts cannot inspect or settle another owner's outcome.

## Detailed decisions proposed for independent review

### Closed producer envelope

Emit exactly eight event members: `event_id`, `entity_type`,
`entity_id`, `operation`, `payload`, `version`, `dependency_ids`,
and `metadata`. Spell UUIDs lowercase with hyphens, entity type exactly
`crop_activity`, operation `CREATE`, version as JSON token `1`,
dependencies as an explicit ordered UUID array, and metadata as an empty
object. No optional event-member omission, alias, timestamp, credential,
or runtime diagnostic is permitted. The batch wrapper contains only
`events`; batch grouping is not part of the retained event identity.

Payload always emits `activity_id`, `farmer_id`, `crop_cycle_id`,
`requested_stage_id`, `requested_stage_code`, `activity_type`,
`activity_date`, `input_code`, `input_name`, `input_rule_id`,
`product_id`, `product_code`, `package_id`, `package_sku`,
`quantity`, `quantity_unit`, `area_applied`, `area_unit`,
`recommended_quantity`, `recommended_quantity_unit`, `actual_quantity`,
`actual_quantity_unit`, `dosage_variance_reason`, `cost_amount`,
`cost_currency`, `gps_lat`, `gps_lng`, `irrigation_source`,
`duration_hours`, and `notes`. Unknown fields reject preparation.
Emit unused optional fields as explicit null. Required identity, type and
date cannot be null. For this producer, emit `cost_currency="INR"`
explicitly; do not offer nullable currency or omit it. The backend's
omitted-currency default and explicit-null distinction remain contract
facts, not two interchangeable wire encodings.

Resolve user-facing code normalization once before freezing the payload.
Freeze the resulting code spelling. Preserve raw free-text Unicode in
the payload/envelope; the separate normalized business intent applies NFC
as required by the backend. Thus composed/decomposed payload text may
normalize to the same business text but still produce different full
intents because their lossless envelopes differ. Do not normalize the
envelope globally. Convert decimal form text directly to exact decimal
values, validate the backend field ranges and precision/scale, then emit
non-exponent strings without insignificant fractional zeros; all signed
zeros emit `"0"`. Do not use Double or Float as an intermediate.

### Serialization contract and expectation review

Use Unicode scalar-value lexicographic key order, matching Python string
ordering, not JVM UTF-16 code-unit order. Reject unpaired surrogates.
Count text limits in Unicode scalar values after the contract's specified
normalization, while also applying request-schema limits at their own
validation stage. Unicode uppercase/whitespace behavior must match the
pinned Python normalization, not device locale or an assumed JVM equivalent.
Any unresolved Unicode-version difference blocks the affected preparation;
do not silently approximate it.

For both canonical JSON layers: no extra whitespace or final LF; escape
quote/backslash, use `\b\f\n\r\t` for those controls and lowercase
four-hex `\u00xx` for other U+0000–U+001F. Leave slash, non-ASCII scalars,
U+2028/U+2029 and supplementary scalars unescaped. Business text rejects
NUL under the backend contract. The wire serializer follows the same JSON
string rules and fixed key order. Version is the only event JSON number;
all business decimals are strings. Its lossless number tag is exactly
`["number","1","1"]`. Lossless object tags sort original keys and retain
raw values; they do not apply business normalization.

Render business decimals by stripping coefficient trailing zeros and
adjusting the exponent, rendering plain notation, collapsing zero, and
checking each field's precision/scale without rounding. Use the backend
field-specific bounds: quantity/area/duration (10,2), recommended/actual
quantity (12,3), cost (12,2), latitude (10,8), longitude (11,8), including
nonnegative and coordinate range checks. Dates are validated calendar
dates in four-digit-year ISO form; no timezone inference.

Before executable implementation, review a small activity-specific
expectation worksheet with literal wire, lossless tagged envelope,
normalized intent text and expected SHA-256. Include supplementary text,
a supplementary key in a standalone serialization test (not a permitted
producer field), composed/decomposed envelope text, quote/control
escapes, negative zero, precision boundaries, ordered repeated
dependencies, and explicit-null versus omitted currency at the backend
contract boundary. Derive expectations independently of the Kotlin
implementation under test. This worksheet is not an extension or restart
of the paused general sync corpus; its authoring remains separately scoped.

### Proposed durable storage and transitions

Propose Room 11→12 with no rewrite or backfill of existing records:
add nullable `activity_intent_id` to `sync_queue`, and create
`queued_activity_intents` with activity UUID primary key, unique event
UUID, non-null tenant/user/farmer/cycle IDs, nullable requested stage ID/code,
intent version/text/SHA-256, exact event-wire UTF-8 stored as BLOB, and a
non-null disposition. Store no credentials, role authority or runtime lease.
The canonical intent and frozen wire contain the full submitted projection;
do not maintain a second independently editable copy of business fields.
Runtime leases authorize operations, not durable ownership.

Allowed dispositions are `PENDING`, `IN_FLIGHT`, `SYNCED`,
`REJECTED_HELD`, `CONFLICT_HELD`, `UNCERTAIN_HELD`, and
`INTEGRITY_HELD`. The local
activity intent and queue linkage are inserted together. Reserve the
whole batch and move PENDING→IN_FLIGHT in one transaction, binding the
same durable queue claim. Never expose a direct intent update DAO.
All writes compare owner, both identities, retained wire/intent/digest,
prior disposition and queue claim/snapshot. Exactly correlated results
settle the queue and intent together: acceptance→SYNCED,
rejection→REJECTED_HELD, conflict→CONFLICT_HELD. Retain reservation/claim
for all outcomes; no automatic state reversal.

On restart, every IN_FLIGHT intent remains non-dispatchable and moves
to UNCERTAIN_HELD without changing wire, IDs or claim. A missing intent,
missing queue partner, mismatched owner/IDs/proof, unrecognized version,
or partially retained acceptance is an INTEGRITY_HELD disposition, never
permission to reconstruct proof or resend. Preserve any readable
evidence, quarantine both partners when identifiable, and expose no
foreign-owner details. If only the queue partner exists, set its reserved
flag and fixed integrity diagnostic without manufacturing a claim or
intent; if only the intent exists, hold that intent. A held orphan is not
an enqueue source. Updates run transactionally without requiring a current
login, use retained ownership only, and cannot release or reassign anything.

Old activity queue rows with null linkage remain non-dispatchable.
Selection must require a valid PENDING pair; lease/claim and proof
checks occur again at reservation and settlement. Existing non-activity
queue behavior is unchanged. A later owner return can see its held
status but cannot release it. Worker retries may service other eligible
work, never retransmit any reserved activity. No deletion or repair
UI is supplied for these held states.

### Whole-response gate

For activity-only batches, validate the complete response before opening
the settlement transaction: every outcome ID must belong to the submitted
batch, each event has at most one outcome, and each accepted event has
exactly one matching detail. A detail without an accepted ID, duplicate
detail, foreign ID, contradictory outcome, wrong identity/version/digest,
or unsupported outcome invalidates the response and holds the entire
activity batch; settle nothing. Omitted events remain UNCERTAIN_HELD.
Otherwise apply all verifiable outcomes together and hold omitted members
in that same conditional transaction. Reordering does not change identity.
No correlated detail is inferred from array position or a legacy string.

## Compatibility, tests and implementation sequence

Before Android enablement, independently confirm backend merge/deployment and
the exact supported contract on the approved target. No live probing is
authorized by this document. Older responses without details must fail closed.

1. Review this proposal against the pinned adapter, ingress, activity command,
   request schema and response model. Review exact local schema and states
   before a separately approved implementation patch.
2. Implement activity-specific typed intent/wire preparation with independent
   expectation review; test decimal precision, defaults, Unicode, null/presence,
   envelope metadata, dependency ordering, and immutable event collisions.
3. Add disposable Room tests for atomic local intent/queue insertion and
   conditional paired settlement, migration preservation and reopen.
4. With fake transport, verify reordered exact acceptance, same-event wrong
   digest/entity/version/owner/claim, absent/duplicate/foreign details,
   partial outcomes, timeout, epoch switch and restart. Verify zero second
   transmission of a held activity across all scheduler and repair paths.
5. Review evidence before a separate UI-enablement decision. Keep direct
   activity and stage mutations blocked. APK/device/live execution and
   deployment require separate approvals.

`PRODUCTION_RECOVERY_LIVE_NOT_APPROVED` remains closed.
