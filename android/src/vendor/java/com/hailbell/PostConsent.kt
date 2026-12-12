package com.hailbell

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

private data class PendingPost(val generation: Int, val check: RequestsConfig.Moderation, val post: (String?) -> Unit)

/** One decision for the captured draft only. Dismissal (including rotation) keeps the draft. */
@Composable
internal fun rememberPostConsent(store: RequestsStore): ((String?) -> Unit) -> Unit {
    var pending by remember { mutableStateOf<PendingPost?>(null) }
    pending?.let { choice ->
        fun finish(revision: String?) {
            pending = null
            if (store.generation == choice.generation && Hailbell.requestsConfig.value?.moderation == choice.check) {
                choice.post(revision)
            }
        }
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(L10n.text("moderationTitle")) },
            text = { Text(L10n.text("moderationMessage", mapOf("provider" to choice.check.provider))) },
            confirmButton = {
                Column {
                    TextButton(onClick = { finish(choice.check.revision) }) { Text(L10n.text("moderationShare")) }
                    TextButton(onClick = { finish(null) }) { Text(L10n.text("moderationManual")) }
                    TextButton(onClick = { pending = null }) { Text(L10n.text("cancel")) }
                }
            },
        )
    }
    return { post ->
        val check = Hailbell.requestsConfig.value?.moderation
        if (check == null) post(null) else pending = PendingPost(store.generation, check, post)
    }
}
