package us.theworkmans.proseplow.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.core.wikipedia.WikipediaEmail
import us.theworkmans.proseplow.ui.MarkCopiedTextSensitive
import us.theworkmans.proseplow.ui.ProtectWindow
import us.theworkmans.proseplow.ui.discardObscuredTouches
import us.theworkmans.proseplow.ui.plainSelectionMenu

/**
 * Dialog shown when turning on Wikipedia with no contact email configured yet, or when tapping the
 * header-email row under the Wikipedia switch to add, pick, edit or clear the email address.
 *
 * Previously entered addresses live in the app's encrypted settings ([history]) and are offered in
 * an in-app dropdown rather than delegated to external autofill services.
 */
@Composable
fun WikipediaEmailDialog(
    prompt: SettingsViewModel.WikipediaEmailPrompt,
    currentEmail: String,
    history: List<String>,
    onSaveAndEnable: (modelId: String, email: String) -> Unit,
    onEnableWithoutEmail: (modelId: String) -> Unit,
    onSaveEdit: (email: String) -> Unit,
    onClearEmail: () -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember(prompt, currentEmail) {
        mutableStateOf(currentEmail.ifEmpty { history.firstOrNull().orEmpty() })
    }
    var menuOpen by remember(prompt) { mutableStateOf(false) }
    val normalized = WikipediaEmail.normalize(text)
    val isBlank = normalized.isEmpty()
    val isValid = WikipediaEmail.isValid(normalized)
    val showInvalid = !isBlank && !isValid
    val suggestions = remember(normalized, history) {
        if (normalized.isEmpty()) {
            history
        } else {
            val matching = history.filter { it.contains(normalized, ignoreCase = true) && !it.equals(normalized, ignoreCase = true) }
            matching.ifEmpty { history }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.wikipedia_email_dialog_title)) },
        text = {
            ProtectWindow()
            MarkCopiedTextSensitive {
                Column(
                    modifier = Modifier
                        .plainSelectionMenu()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        stringResource(R.string.wikipedia_email_dialog_body),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = text,
                            onValueChange = {
                                text = it
                                if (history.isNotEmpty() && it.isNotEmpty()) menuOpen = true
                            },
                            label = { Text(stringResource(R.string.wikipedia_email_field_label)) },
                            placeholder = { Text(stringResource(R.string.wikipedia_email_field_hint)) },
                            singleLine = true,
                            isError = showInvalid,
                            supportingText = if (showInvalid) {
                                {
                                    Text(
                                        stringResource(R.string.wikipedia_email_invalid),
                                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    )
                                }
                            } else {
                                null
                            },
                            trailingIcon = if (history.isNotEmpty()) {
                                {
                                    IconButton(onClick = { menuOpen = !menuOpen }) {
                                        Icon(
                                            painterResource(R.drawable.ic_expand_more),
                                            contentDescription = stringResource(R.string.wikipedia_email_history_toggle),
                                        )
                                    }
                                }
                            } else {
                                null
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Email,
                                autoCorrectEnabled = false,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (suggestions.isNotEmpty()) {
                            DropdownMenu(
                                expanded = menuOpen,
                                onDismissRequest = { menuOpen = false },
                                properties = PopupProperties(focusable = false),
                                modifier = Modifier.discardObscuredTouches(),
                            ) {
                                ProtectWindow()
                                for (entry in suggestions) {
                                    DropdownMenuItem(
                                        text = { Text(entry) },
                                        onClick = {
                                            text = entry
                                            menuOpen = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when (prompt) {
                is SettingsViewModel.WikipediaEmailPrompt.Enabling -> {
                    TextButton(onClick = { onEnableWithoutEmail(prompt.modelId) }) {
                        Text(stringResource(R.string.wikipedia_email_enable_without))
                    }
                    TextButton(
                        onClick = { onSaveAndEnable(prompt.modelId, normalized) },
                        enabled = isValid,
                    ) {
                        Text(stringResource(R.string.wikipedia_email_save_and_enable))
                    }
                }
                SettingsViewModel.WikipediaEmailPrompt.Editing -> {
                    if (currentEmail.isNotEmpty()) {
                        TextButton(onClick = onClearEmail) {
                            Text(stringResource(R.string.wikipedia_email_clear))
                        }
                    }
                    TextButton(
                        onClick = { onSaveEdit(normalized) },
                        enabled = isBlank || isValid,
                    ) {
                        Text(stringResource(R.string.passphrase_save))
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
