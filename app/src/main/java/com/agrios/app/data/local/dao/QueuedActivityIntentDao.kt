package com.agrios.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.agrios.app.data.local.entity.QueuedActivityIntentEntity
import com.agrios.app.data.local.entity.SyncQueueEntity

/** Private transaction primitives. No public producer, repair, deletion or transport API. */
@Dao
internal interface QueuedActivityIntentDao {
    @Query("SELECT * FROM queued_activity_intents WHERE activity_id=:id OR event_id=:event")
    suspend fun collisions(id: String, event: String): List<QueuedActivityIntentEntity>

    @Query("SELECT * FROM sync_queue WHERE event_id=:event OR activity_intent_id=:activity")
    suspend fun queueCollisions(activity: String, event: String): List<SyncQueueEntity>

    @Query("SELECT * FROM queued_activity_intents ORDER BY event_id")
    suspend fun scanIntents(): List<QueuedActivityIntentEntity>

    @Query("""SELECT * FROM sync_queue WHERE activity_intent_id IS NOT NULL
        OR lower(trim(entity_type)) IN ('crop_activity','cropactivity')
        OR EXISTS (SELECT 1 FROM queued_activity_intents i WHERE i.event_id=sync_queue.event_id) ORDER BY event_id""")
    suspend fun scanActivityQueue(): List<SyncQueueEntity>

    @Query("""SELECT COUNT(*) FROM auth_state WHERE id=1 AND is_authenticated=1
        AND reauth_required=0 AND length(trim(jwt))>0 AND tenant_id=:tenant AND user_id=:user""")
    suspend fun activeOwner(tenant: String, user: String): Int

    @Query("""SELECT (SELECT COUNT(*) FROM sync_queue WHERE dispatch_claim_id=:claim)
        + (SELECT COUNT(*) FROM queued_activity_intents WHERE dispatch_claim_id=:claim)""")
    suspend fun retainedClaim(claim: String): Int

    @Insert suspend fun insertIntent(intent: QueuedActivityIntentEntity): Long
    @Insert suspend fun insertQueue(queue: SyncQueueEntity): Long

    // Original-owner admission happens in SQL, before a retained record is materialized.
    @Query("""SELECT * FROM queued_activity_intents WHERE tenant_id=:tenant AND user_id=:user
        AND (activity_id=:activity OR event_id=:event) ORDER BY event_id""")
    suspend fun capturedIntents(tenant: String, user: String, activity: String, event: String): List<QueuedActivityIntentEntity>

    @Query("""SELECT * FROM sync_queue WHERE origin_tenant_id=:tenant AND origin_user_id=:user
        AND (event_id=:event OR activity_intent_id=:activity) ORDER BY event_id""")
    suspend fun capturedQueues(tenant: String, user: String, activity: String, event: String): List<SyncQueueEntity>

    @Query("SELECT * FROM queued_activity_intents WHERE tenant_id=:tenant AND user_id=:user ORDER BY event_id")
    suspend fun ownerIntents(tenant: String, user: String): List<QueuedActivityIntentEntity>

    @Query("""SELECT * FROM sync_queue WHERE origin_tenant_id=:tenant AND origin_user_id=:user AND
        (activity_intent_id IS NOT NULL OR lower(trim(entity_type)) IN ('crop_activity','cropactivity')
        OR EXISTS (SELECT 1 FROM queued_activity_intents i WHERE i.event_id=sync_queue.event_id)) ORDER BY event_id""")
    suspend fun ownerQueues(tenant: String, user: String): List<SyncQueueEntity>

    @Query("SELECT changes()")
    suspend fun lastChangeCount(): Int

    @Query("""UPDATE queued_activity_intents SET disposition='IN_FLIGHT',dispatch_claim_id=:claim
        WHERE activity_id=:activity AND event_id=:event AND tenant_id=:tenant AND user_id=:user
        AND disposition='PENDING' AND dispatch_claim_id IS NULL AND EXISTS
        (SELECT 1 FROM auth_state WHERE id=1 AND is_authenticated=1 AND reauth_required=0
        AND length(trim(jwt))>0 AND tenant_id=:tenant AND user_id=:user)""")
    suspend fun reserveIntent(activity: String, event: String, tenant: String, user: String, claim: String): Int

    @Query("""UPDATE sync_queue SET sync_status='SYNCING',dispatch_reserved=1,dispatch_claim_id=:claim
        WHERE event_id=:event AND activity_intent_id=:activity AND entity_id=:activity
        AND entity_type='crop_activity' AND operation='CREATE' AND version=1
        AND origin_tenant_id=:tenant AND origin_user_id=:user
        AND sync_status='PENDING' AND dispatch_reserved=0 AND dispatch_claim_id IS NULL
        AND retry_count<max_retries AND (next_retry_after IS NULL OR next_retry_after<=:now)
        AND EXISTS (SELECT 1 FROM auth_state WHERE id=1 AND is_authenticated=1 AND reauth_required=0
        AND length(trim(jwt))>0 AND tenant_id=:tenant AND user_id=:user)""")
    suspend fun reserveQueue(activity: String, event: String, tenant: String, user: String, claim: String, now: Long): Int

    @Query("""UPDATE queued_activity_intents SET disposition=:next,diagnostic_code=:diagnostic,accepted_outcome=:outcome
        WHERE activity_id=:activity AND event_id=:event AND tenant_id=:tenant AND user_id=:user
        AND disposition='IN_FLIGHT' AND dispatch_claim_id=:claim
        AND EXISTS (SELECT 1 FROM auth_state WHERE id=1 AND is_authenticated=1 AND reauth_required=0
        AND length(trim(jwt))>0 AND tenant_id=:tenant AND user_id=:user)""")
    suspend fun settleIntent(activity: String, event: String, tenant: String, user: String, claim: String,
                             next: String, diagnostic: String?, outcome: String?): Int

    @Query("""UPDATE sync_queue SET sync_status=:status,last_error=:diagnostic
        WHERE event_id=:event AND activity_intent_id=:activity AND entity_id=:activity
        AND entity_type='crop_activity' AND operation='CREATE' AND version=1
        AND origin_tenant_id=:tenant AND origin_user_id=:user
        AND sync_status='SYNCING' AND dispatch_reserved=1 AND dispatch_claim_id=:claim
        AND EXISTS (SELECT 1 FROM auth_state WHERE id=1 AND is_authenticated=1 AND reauth_required=0
        AND length(trim(jwt))>0 AND tenant_id=:tenant AND user_id=:user)""")
    suspend fun settleQueue(activity: String, event: String, tenant: String, user: String,
                            claim: String, status: String, diagnostic: String?): Int

    // These two hold primitives require full snapshot comparisons in the calling Room
    // transaction. No active-auth predicate: startup/departure must never adopt a new login.
    @Query("""UPDATE queued_activity_intents SET disposition=:next,diagnostic_code=:code
        WHERE activity_id=:activity AND event_id=:event AND tenant_id=:tenant AND user_id=:user
        AND disposition=:previous AND dispatch_claim_id IS :claim""")
    suspend fun holdIntent(activity: String, event: String, tenant: String, user: String,
                           previous: String, claim: String?, next: String, code: String): Int

    @Query("""UPDATE sync_queue SET dispatch_reserved=:reserved,last_error=:code
        WHERE event_id=:event AND activity_intent_id IS :activity
        AND origin_tenant_id IS :tenant AND origin_user_id IS :user
        AND sync_status=:status AND dispatch_claim_id IS :claim AND dispatch_reserved=:previousReserved""")
    suspend fun holdQueue(event: String, activity: String?, tenant: String?, user: String?, status: String,
                          claim: String?, previousReserved: Boolean, reserved: Boolean, code: String): Int
}
