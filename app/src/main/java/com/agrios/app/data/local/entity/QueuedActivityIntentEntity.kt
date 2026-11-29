package com.agrios.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** No credentials or runtime lease. Mutation is restricted to the paired store. */
@Entity(tableName = "queued_activity_intents", indices = [
    Index(value = ["event_id"], unique = true),
    Index(value = ["tenant_id", "user_id", "disposition"])
])
internal data class QueuedActivityIntentEntity(
    @PrimaryKey @ColumnInfo(name = "activity_id") val activityId: String,
    @ColumnInfo(name = "event_id") val eventId: String,
    @ColumnInfo(name = "tenant_id") val tenantId: String,
    @ColumnInfo(name = "user_id") val userId: String,
    @ColumnInfo(name = "farmer_id") val farmerId: String,
    @ColumnInfo(name = "crop_cycle_id") val cropCycleId: String,
    @ColumnInfo(name = "requested_stage_id") val requestedStageId: String?,
    @ColumnInfo(name = "requested_stage_code") val requestedStageCode: String?,
    @ColumnInfo(name = "intent_version") val intentVersion: String,
    @ColumnInfo(name = "canonical_intent_text") val canonicalIntentText: String,
    @ColumnInfo(name = "intent_sha256") val intentSha256: String,
    @ColumnInfo(name = "event_wire_utf8") val eventWireUtf8: ByteArray,
    @ColumnInfo(name = "disposition") val disposition: String,
    @ColumnInfo(name = "dispatch_claim_id") val dispatchClaimId: String?,
    @ColumnInfo(name = "diagnostic_code") val diagnosticCode: String?,
    @ColumnInfo(name = "accepted_outcome") val acceptedOutcome: String?
) {
    override fun toString() = "QueuedActivityIntentEntity(REDACTED)"
}
