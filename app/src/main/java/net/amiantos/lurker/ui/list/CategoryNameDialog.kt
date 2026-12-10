// Copyright (c) 2026 Brad Root
// SPDX-License-Identifier: MPL-2.0

package net.amiantos.lurker.ui.list

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import net.amiantos.lurkerkit.model.BufferCategory

/**
 * The name of a custom category (lurker#1531): a new one, or a rename. The web's
 * `CategoryNameModal`, lurker-ios's `CategoryNamePrompt`.
 *
 * The button stays off for a name that is empty, unchanged, too long or another category's, read
 * against [categories] as they stand while it's typed.
 *
 * ⚠ A name past the limit is refused with a line under the field, where iOS cuts it as it's typed:
 * rewriting the text under a composing keyboard drops or doubles characters here.
 */
@Composable
internal fun CategoryNameDialog(
    prompt: CategoryPrompt,
    categories: List<BufferCategory>,
    onDismiss: () -> Unit,
    onConfirm: (name: String) -> Unit,
) {
    val renaming = prompt as? CategoryPrompt.Rename
    val placing = (prompt as? CategoryPrompt.Create)?.placingName
    var text by rememberSaveable(prompt, stateSaver = TextFieldValue.Saver) {
        val name = renaming?.name.orEmpty()
        // The old name selected, so typing replaces it.
        mutableStateOf(TextFieldValue(name, selection = TextRange(0, name.length)))
    }
    val check = BufferListModel.checkCategoryName(text.text, categories, renaming)
    val confirm = { if (check.canConfirm) onConfirm(check.name) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    // What the dialog says when the name is free.
    val note = placing?.let { "$it will be moved into it." }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (renaming == null) "New Category" else "Rename Category") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.focusRequester(focus),
                label = { Text("Category name") },
                placeholder = { Text("e.g. Work") },
                supportingText = (check.problem ?: note)?.let { line -> { Text(line) } },
                isError = check.problem != null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Words, autoCorrectEnabled = false, imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { confirm() }),
            )
        },
        confirmButton = {
            TextButton(onClick = confirm, enabled = check.canConfirm) { Text(if (renaming == null) "Create" else "Rename") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
