package com.agrios.app.core.sync

/** Read-back literals only. Neither the constructor nor its insert parser reads this object. */
internal object V11ActivityMigrationExpected {
    val rows = V10FixtureExpected.rows + mapOf(
        "self_profile_cache_farmer" to listOf(mapOf(
            "tenant_id" to "fixture-tenant", "user_id" to "fixture-a", "farmer_id" to "fixture-cache-farmer",
            "display_name" to "cache:\u00e9:e\u0301:\u0000:\r\n:end", "village_name_manual" to null)),
        "self_profile_cache_parcel" to listOf(mapOf(
            "tenant_id" to "fixture-tenant", "user_id" to "fixture-a", "farmer_id" to "fixture-cache-farmer",
            "parcel_id" to "fixture-cache-parcel", "survey_number" to "", "reported_area_unit" to " ",
            "reported_area" to 1.5)),
        "self_profile_cache_soil" to listOf(mapOf(
            "tenant_id" to "fixture-tenant", "user_id" to "fixture-a", "farmer_id" to "fixture-cache-farmer",
            "parcel_id" to "fixture-cache-parcel", "soil_profile_id" to "fixture-cache-soil",
            "soil_type_code" to null, "ph" to 6.5))
    )
}
