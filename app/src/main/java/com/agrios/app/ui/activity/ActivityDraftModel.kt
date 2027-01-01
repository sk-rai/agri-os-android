package com.agrios.app.ui.activity

import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.core.sync.QueueDispatchLease
import com.agrios.app.data.local.dao.AuthDao
import java.util.UUID

internal class ActivityDraftRejected : IllegalStateException("ACTIVITY_DRAFT_REJECTED")
internal enum class DraftField(val wire: String, val kind: Kind) {
    TYPE("activity_type", Kind.TYPE), DATE("activity_date", Kind.DATE),
    QUANTITY("quantity", Kind.DECIMAL), AREA("area_applied", Kind.DECIMAL),
    RECOMMENDED("recommended_quantity", Kind.DECIMAL), ACTUAL("actual_quantity", Kind.DECIMAL),
    COST("cost_amount", Kind.DECIMAL), LAT("gps_lat", Kind.DECIMAL), LNG("gps_lng", Kind.DECIMAL), DURATION("duration_hours", Kind.DECIMAL),
    INPUT_CODE("input_code", Kind.CODE), QUANTITY_UNIT("quantity_unit", Kind.CODE), AREA_UNIT("area_unit", Kind.CODE),
    RECOMMENDED_UNIT("recommended_quantity_unit", Kind.CODE), ACTUAL_UNIT("actual_quantity_unit", Kind.CODE),
    PRODUCT_CODE("product_code", Kind.CODE), PACKAGE_SKU("package_sku", Kind.CODE), IRRIGATION("irrigation_source", Kind.CODE),
    INPUT_NAME("input_name", Kind.TEXT), NOTES("notes", Kind.TEXT), REASON("dosage_variance_reason", Kind.TEXT),
    INPUT_RULE("input_rule_id", Kind.ID), PRODUCT("product_id", Kind.ID), PACKAGE("package_id", Kind.ID);
    enum class Kind { TYPE, DATE, DECIMAL, CODE, TEXT, ID }
}
internal sealed class DraftCell {
    object Null : DraftCell()
    class Text(val raw: String) : DraftCell() { override fun toString() = "DraftCell(REDACTED)" }
}
internal fun draftId(raw: String): Boolean = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(raw) &&
    try { UUID.fromString(raw).toString() == raw } catch (_: IllegalArgumentException) { false }
internal fun draftCode(raw: String): Boolean = raw.isNotEmpty() && raw.length <= 50 && raw.all {
    it.code in 1..127 && it !in 'a'..'z' && it != ' '
} && raw.first() !in "\t\n\r\u000b\u000c\u001c\u001d\u001e\u001f" && raw.last() !in "\t\n\r\u000b\u000c\u001c\u001d\u001e\u001f"
internal class ActivityDraftModel private constructor(private val cells: Map<DraftField, DraftCell>) {
    constructor() : this(DraftField.values().associateWith { DraftCell.Null })
    fun cell(field: DraftField): DraftCell = cells.getValue(field)
    fun edit(field: DraftField, value: DraftCell): ActivityDraftModel {
        val copy = cells + (field to value)
        if (copy.any { (_, c) -> c is DraftCell.Text && c.raw.toByteArray(Charsets.UTF_8).size > 262144 }) throw ActivityDraftRejected()
        if (copy.entries.sumOf { (f, c) -> f.wire.length.toLong() + if (c is DraftCell.Text) c.raw.toByteArray(Charsets.UTF_8).size else 0 } > 1048576L) throw ActivityDraftRejected()
        return ActivityDraftModel(copy)
    }
    fun fields(): Map<String, String?> = cells.mapKeys { it.key.wire }.mapValues { (_, c) -> (c as? DraftCell.Text)?.raw }
    fun checked(): Map<String, String?> {
        val fields = fields()
        for ((f, c) in cells) {
            val s = (c as? DraftCell.Text)?.raw
            if (s == null) { if (f in setOf(DraftField.TYPE, DraftField.DATE)) throw ActivityDraftRejected(); continue }
            if (s.any { it.code !in 1..127 }) throw ActivityDraftRejected()
            when (f.kind) {
                DraftField.Kind.ID -> if (!draftId(s)) throw ActivityDraftRejected()
                DraftField.Kind.DECIMAL -> if (s.length > 1024 || !Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?").matches(s) || Regex("-0(?:\\.0+)?").matches(s)) throw ActivityDraftRejected()
                DraftField.Kind.DATE -> if (!Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(s)) throw ActivityDraftRejected()
                DraftField.Kind.TYPE -> if (s !in setOf("FERTILIZER", "PESTICIDE", "IRRIGATION", "LABOR", "MACHINERY", "HARVEST", "SEED", "OTHER")) throw ActivityDraftRejected()
                else -> Unit // Closed preparation owns canonicalization, calendar and numeric bounds.
            }
        }
        return fields
    }
    override fun toString() = "ActivityDraftModel(REDACTED)"
}
internal class DraftStageOption(val instance: String, val cycle: String, val cycleStatus: String,
    val stageStatus: String, val code: String) { override fun toString() = "DraftStageOption(REDACTED)" }
/** Explicit synthetic provenance only. Cannot turn ordinary cached/production DTOs into authority. */
internal class DraftStageBatch private constructor(private val dao: AuthDao, private val coordinator: SessionExpiryCoordinator,
    private val original: QueueDispatchLease, val cycle: String, val expectedFarmer: String?, options: List<DraftStageOption>) {
    private val options = options.toList()
    private val provenance = Any()
    class Selection internal constructor(internal val batch: Any, internal val option: DraftStageOption) {
        override fun toString() = "DraftSelection(REDACTED)"
    }
    fun choose(instance: String, origin: QueueDispatchLease): Selection {
        valid(origin); return Selection(provenance, options.singleOrNull { it.instance == instance } ?: throw ActivityDraftRejected())
    }
    fun selected(selection: Selection, origin: QueueDispatchLease): DraftStageOption {
        valid(origin)
        if (selection.batch !== provenance || options.none { it === selection.option }) throw ActivityDraftRejected()
        return selection.option
    }
    fun instances(origin: QueueDispatchLease): List<String> { valid(origin); return options.map { it.instance } }
    private fun valid(origin: QueueDispatchLease) {
        if (!coordinator.owns(dao) || origin.coordinator !== coordinator || original.coordinator !== coordinator ||
            origin.selected.state != original.selected.state || origin.selected.epoch != original.selected.epoch ||
            coordinator.sessionEpoch.value != original.selected.epoch || original.selected.state.role != "FARMER" ||
            !draftId(cycle) || (expectedFarmer != null && !draftId(expectedFarmer)) || options.isEmpty() ||
            options.map { it.instance }.distinct().size != options.size || options.any {
                !draftId(it.instance) || it.cycle != cycle || it.cycleStatus != "ACTIVE" || it.stageStatus != "ACTIVE" || !draftCode(it.code)
            }) throw ActivityDraftRejected()
    }
    companion object {
        fun synthetic(dao: AuthDao, coordinator: SessionExpiryCoordinator, origin: QueueDispatchLease,
            cycle: String, farmer: String?, options: List<DraftStageOption>): DraftStageBatch =
            DraftStageBatch(dao, coordinator, origin, cycle, farmer, options).also { it.valid(origin) }
    }
    override fun toString() = "DraftStageBatch(REDACTED)"
}
