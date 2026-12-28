package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.SentencePause

/** Far past any valid name; saved state shares one small transaction (SpeakViewModel.MAX_SAVED_TEXT). */
internal const val MAX_SAVED_NAME = 500

/**
 * The open alias editor as saved state (#449 8-11), so a half-made alias is
 * back when Android closed the app in the background. Plain strings: a saved
 * class would be unreadable, and crash the app, after an update renamed it.
 * The [EditorState.error] is left out; Save says it again.
 */
internal fun EditorState.toSaved(): HashMap<String, String> = hashMapOf(
    "isNew" to isNew.toString(),
    "name" to name.take(MAX_SAVED_NAME),
    "engine" to engine,
    "voiceId" to voiceId,
    "speed" to speed.toString(),
    "sentencePause" to sentencePause.sentenceMs.toString(),
    "primaryOnSave" to primaryOnSave.toString(),
).also { saved ->
    editingId?.let { saved["editingId"] = it }
    originalName?.let { saved["originalName"] = it }
    effectId?.let { saved["effectId"] = it }
    fallbackAliasId?.let { saved["fallbackAliasId"] = it }
    language?.let { saved["language"] = it }
}

/** The open editor [toSaved] kept. */
internal fun editorStateFrom(saved: Map<String, String>) = EditorState(
    isOpen = true,
    isNew = saved["isNew"].toBoolean(),
    editingId = saved["editingId"],
    originalName = saved["originalName"],
    name = saved["name"].orEmpty(),
    engine = saved["engine"].orEmpty(),
    voiceId = saved["voiceId"].orEmpty(),
    speed = saved["speed"]?.toFloatOrNull() ?: 1.0f,
    effectId = saved["effectId"],
    fallbackAliasId = saved["fallbackAliasId"],
    sentencePause = SentencePause.fromMs(saved["sentencePause"]?.toIntOrNull() ?: 0),
    language = saved["language"],
    primaryOnSave = saved["primaryOnSave"].toBoolean(),
)
