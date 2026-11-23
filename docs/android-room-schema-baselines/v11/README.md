# Reviewed Room v11 schema reconstruction

Independent review accepted the [v11 schema](com.agrios.app.core.database.AppDatabase/11.json)
as a pinned synthetic baseline, not a deployed database or migration result.

- Source commit: `f73d357050477527386a1d1816a9eb9116d7295f`.
- Schema SHA-256: `03FFC003B041992B61E09569364BAFB66006FA63F1EDD5E774BF7CF7D268CC7B`.
- Room identity: `677741c8f0e66872bdb863a5ab1dca75`.
- Format 1, database version 11, 15 registered entity tables.
- Export script SHA-256 at review:
  `07268CAB7B0ACD0DFAAA321933687A539555A1CFFBC53C6127CD8FF0A2619417`.

The operator ran the reviewed export script with cached Gradle 8.11.1,
Room 2.6.1, Kotlin 2.0.0, KSP 2.0.0-1.0.24, AGP 8.7.3, installed SDK
35 and JVM target 17. The script used the installed Android Studio JBR
and restored its environment changes afterward. The isolated source archive
disabled Git CRLF conversion for that invocation only. The sole build
configuration addition was the explicit `room.schemaLocation` destination.
The offline task allowlist permitted only KSP and listed resource/manifest
prerequisites, not APK, test, migration or device execution.

The retained isolated export directory is
`app/build/v11-schema-export-84b64166-d8ed-4294-95f3-957045f46e38/`.
Independent review checked all 127 source blobs, the export configuration
and task guard, and schema columns, affinities, nullability, defaults,
keys, indexes and foreign keys. All twelve historical entity definitions
agree with the reviewed v10 export. Identity metadata also agrees with
the retained generated AppDatabase implementation.

Export execution remains operator-reported. No historical deployment
identity, dependency-integrity attestation, migration preservation, or
production readiness follows from this reconstruction. Copy the generated
JSON unchanged, including its original final-newline behavior; verify
its hash before and after retention. Do not regenerate or edit it to make
a future migration pass.

Room v12 implementation and execution remain separately gated.
Activity submission and stage transitions remain blocked.
`PRODUCTION_RECOVERY_LIVE_NOT_APPROVED` remains closed.
