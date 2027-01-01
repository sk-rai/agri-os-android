package com.agrios.app.ui.activity

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Uninstalled surface. Caller retains holder and supplies actual instance choices; no app lookup. */
@Composable
internal fun ActivityDraftScreen(holder: ActivityDraftHolder) {
    val revision by holder.changes.collectAsState()
    @Suppress("UNUSED_VARIABLE") val observedRevision = revision
    val view = holder.view() // Rechecks current owner/epoch; never render a replayed raw draft snapshot.
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Isolated activity draft - synchronization disabled")
        Text(view.message.text)
        val model = view.model
        if (model != null) {
            Text("Currency: INR. Dependencies: none.")
            for (instance in view.instances) {
                Button(onClick = { holder.select(instance) }, enabled = view.editable) { Text("Select stage instance $instance") }
            }
            for (field in DraftField.values()) {
                val cell = model.cell(field)
                val text = (cell as? DraftCell.Text)?.raw
                Text(field.wire)
                if (text == null) {
                    Button(onClick = { holder.edit(field, DraftCell.Text("")) }, enabled = view.editable) { Text("Include") }
                } else {
                    OutlinedTextField(value = text, onValueChange = { holder.edit(field, DraftCell.Text(it)) },
                        enabled = view.editable, label = { Text(field.wire) }, modifier = Modifier.fillMaxWidth())
                    if (field !in setOf(DraftField.TYPE, DraftField.DATE)) {
                        TextButton(onClick = { holder.edit(field, DraftCell.Null) }, enabled = view.editable) { Text("Clear to null") }
                    }
                }
            }
            Button(onClick = { holder.save() }, enabled = view.editable && !view.working && view.selected) { Text("Save locally") }
            if (view.followUps.isNotEmpty() && !view.working) {
                Text("Follow-ups are requests only; the original operation must authorize them.")
                for (action in view.followUps) TextButton(onClick = { holder.follow(action) }) { Text(action.name) }
            }
        }
        TextButton(onClick = { holder.close() }) { Text("Close without deleting retained work") }
    }
}
