package us.theworkmans.proseplow.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import us.theworkmans.proseplow.BuildConfig
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.chat.modelDescription
import us.theworkmans.proseplow.chat.modelName
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.speech.SpeechModelSpec
import us.theworkmans.proseplow.ui.SectionTitle

/**
 * About: which version this is, where each model in this build comes from and under which
 * licence, the way to the third-party notices, and the way to the terms that were agreed to.
 *
 * The notices are a screen of their own ([ThirdPartyNoticesScreen]): the app is built with
 * llama.cpp, the C++ runtime and about a hundred libraries, and their licences ask for their
 * notices and texts to accompany every copy. This screen only says so and opens them.
 *
 * @param models the models this build offers.
 * @param onOpenNotices opens the third-party notices.
 * @param onOpenTerms opens the terms that were agreed to, and when.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    models: List<ModelSpec>,
    speechModels: List<SpeechModelSpec> = emptyList(),
    onBack: () -> Unit,
    onOpenNotices: () -> Unit,
    onOpenTerms: () -> Unit,
    onOpenUsbShare: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.section_about)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { innerPadding ->
        SelectionContainer {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.about_version, stringResource(R.string.app_name), BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(stringResource(R.string.about_summary), style = MaterialTheme.typography.bodyMedium)
                DisableSelection {
                    OutlinedButton(onClick = onOpenUsbShare) { Text(stringResource(R.string.usb_share_title)) }
                }

                SectionTitle(stringResource(R.string.about_models))
                if (models.isEmpty()) {
                    Text(stringResource(R.string.about_no_models), style = MaterialTheme.typography.bodyMedium)
                }
                for (model in models) {
                    Column {
                        Text(modelName(model.id), style = MaterialTheme.typography.bodyLarge)
                        modelDescription(model.id)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        // Where the model comes from, as on the model's own page: its card, which a tap opens in the browser.
                        ModelCardLink(model)
                        Text(
                            stringResource(R.string.about_model_licence, model.licence ?: stringResource(R.string.about_licence_not_stated)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (speechModels.isNotEmpty()) {
                    SectionTitle(stringResource(R.string.about_speech_models))
                    for (speech in speechModels) {
                        Column {
                            Text(speechModelName(speech.id), style = MaterialTheme.typography.bodyLarge)
                            speechModelDescription(speech.id)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                            ModelCardLink(speech.sourceRepository)
                            Text(
                                stringResource(R.string.about_model_licence, speech.licence),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                SectionTitle(stringResource(R.string.about_third_party))
                Text(stringResource(R.string.about_third_party_summary), style = MaterialTheme.typography.bodyMedium)
                // The label of a button is not text to select: a long press on it would start a
                // selection instead of doing nothing.
                DisableSelection {
                    OutlinedButton(onClick = onOpenNotices) { Text(stringResource(R.string.about_third_party_open)) }
                    OutlinedButton(onClick = onOpenTerms) { Text(stringResource(R.string.terms_open)) }
                }
            }
        }
    }
}

@Composable
private fun speechModelName(id: String): String = when (id) {
    "whisper-base.en" -> stringResource(R.string.speech_model_name_whisper_base_en)
    "silero-vad" -> stringResource(R.string.speech_model_name_silero_vad)
    "kokoro-82m" -> stringResource(R.string.speech_model_name_kokoro_82m)
    else -> id
}

@Composable
private fun speechModelDescription(id: String): String? = when (id) {
    "whisper-base.en" -> stringResource(R.string.speech_model_description_whisper_base_en)
    "silero-vad" -> stringResource(R.string.speech_model_description_silero_vad)
    "kokoro-82m" -> stringResource(R.string.speech_model_description_kokoro_82m)
    else -> null
}
