package works.resolve.key.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import works.resolve.key.R

/** Discover services directly so dictation also works without a system voice-input picker. */
@Composable
internal fun DictationButton(enabled: Boolean, onResult: (String) -> Unit) {
    val context = LocalContext.current
    val resources by rememberUpdatedState(LocalResources.current)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val session = remember(context) { DictationSession(context) }
    val currentEnabled by rememberUpdatedState(enabled)
    val currentOnResult by rememberUpdatedState(onResult)
    var providers by remember(context) { mutableStateOf(context.dictationProviders()) }
    var choosing by remember { mutableStateOf(false) }
    var awaitingPermission by remember { mutableStateOf<DictationProvider?>(null) }

    fun canStart() = currentEnabled && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    fun start(provider: DictationProvider) {
        if (!canStart()) return
        session.start(provider.component, { if (canStart()) currentOnResult(it) }) { error ->
            if (canStart()) {
                val message = when (error) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        resources.getString(R.string.dictation_permission)

                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                        resources.getString(R.string.dictation_no_speech)

                    else -> resources.getString(R.string.dictation_failed, provider.label)
                }
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val permission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val provider = awaitingPermission ?: return@rememberLauncherForActivityResult
        awaitingPermission = null
        if (granted) {
            start(provider)
        } else if (canStart()) {
            Toast.makeText(context, R.string.dictation_permission, Toast.LENGTH_SHORT).show()
        }
    }

    fun choose(provider: DictationProvider) {
        choosing = false
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            start(provider)
        } else {
            awaitingPermission = provider
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun reset() {
        choosing = false
        awaitingPermission = null
        session.reset()
    }

    LifecycleStartEffect(session) {
        providers = context.dictationProviders()
        onStopOrDispose { reset() }
    }
    LaunchedEffect(enabled) {
        if (!enabled) reset()
    }

    if (providers.isEmpty() && session.phase == DictationPhase.Idle) return
    val description = when (session.phase) {
        DictationPhase.Idle -> providers.singleOrNull()?.let { provider ->
            stringResource(R.string.dictate_with, provider.label)
        } ?: stringResource(R.string.dictate)

        DictationPhase.Listening -> stringResource(R.string.stop_dictation)

        DictationPhase.Finishing -> stringResource(R.string.cancel_dictation)
    }
    Box {
        IconButton(
            enabled = enabled && awaitingPermission == null,
            onClick = {
                when (session.phase) {
                    DictationPhase.Listening -> session.stop()

                    DictationPhase.Finishing -> session.reset()

                    DictationPhase.Idle -> {
                        providers = context.dictationProviders()
                        when (providers.size) {
                            0 -> Toast.makeText(
                                context,
                                R.string.dictation_unavailable,
                                Toast.LENGTH_SHORT
                            ).show()

                            1 -> choose(providers.single())

                            else -> choosing = true
                        }
                    }
                }
            }
        ) {
            Icon(
                painterResource(R.drawable.ic_mic),
                contentDescription = description,
                tint = if (session.phase == DictationPhase.Idle) {
                    LocalContentColor.current
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
        }
        DropdownMenu(expanded = choosing && enabled, onDismissRequest = { choosing = false }) {
            for (provider in providers) {
                DropdownMenuItem(
                    text = { Text(provider.label) },
                    onClick = { choose(provider) }
                )
            }
        }
    }
}

private data class DictationProvider(val component: ComponentName, val label: String)

private fun Context.dictationProviders(): List<DictationProvider> = packageManager
    .queryIntentServices(
        Intent(RecognitionService.SERVICE_INTERFACE),
        PackageManager.ResolveInfoFlags.of(0)
    )
    .mapNotNull { result ->
        val service = result.serviceInfo?.takeIf { it.exported } ?: return@mapNotNull null
        DictationProvider(
            component = ComponentName(service.packageName, service.name),
            label = result.loadLabel(packageManager).toString()
        )
    }
    .distinctBy { it.component }
    .sortedBy { it.label }

private enum class DictationPhase { Idle, Listening, Finishing }

/** A recognizer belongs to one utterance and ignores late callbacks once it is reset. */
private class DictationSession(private val context: Context) {
    var phase by mutableStateOf(DictationPhase.Idle)
        private set
    private var recognizer: SpeechRecognizer? = null

    fun start(component: ComponentName, onResult: (String) -> Unit, onError: (Int) -> Unit) {
        if (recognizer != null) return
        val active = SpeechRecognizer.createSpeechRecognizer(context, component)
        recognizer = active
        phase = DictationPhase.Listening
        active.setRecognitionListener(object : RecognitionListener {
            override fun onEndOfSpeech() {
                if (recognizer === active) phase = DictationPhase.Finishing
            }

            override fun onResults(results: Bundle) {
                if (recognizer !== active) return
                val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { it.isNotBlank() }
                reset()
                if (text == null) onError(SpeechRecognizer.ERROR_NO_MATCH) else onResult(text)
            }

            override fun onError(error: Int) {
                if (recognizer !== active) return
                reset()
                onError(error)
            }

            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        try {
            active.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
            )
        } catch (_: SecurityException) {
            reset()
            onError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        }
    }

    fun stop() {
        phase = DictationPhase.Finishing
        recognizer?.stopListening()
    }

    fun reset() {
        val previous = recognizer
        recognizer = null
        phase = DictationPhase.Idle
        previous?.destroy()
    }
}
