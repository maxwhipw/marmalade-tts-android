package app.marmalade.tts.devbench

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import app.marmalade.tts.audio.EffectPreset
import app.marmalade.tts.data.PreviewLines
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.VoiceSampleSet
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.EngineInstaller
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

// -----------------------------------------------------------------------------
// VoiceSampleService — render the APK's audition samples (#204), DEBUG ONLY
// -----------------------------------------------------------------------------
//
// The app renders its own samples, so they are what the app says at its
// defaults: `scripts/voice-samples/render.py` runs this in the headless
// emulator on the build machine. One start does everything, skipping what an
// earlier start of the same run already did (re-runs are cheap):
//
//   adb shell am start-foreground-service \
//     -n app.marmalade.tts.debug/app.marmalade.tts.devbench.VoiceSampleService \
//     --es run <name> [--es only <regex on voice ids>]
//
// `only` limits steps 2 and 3 to those voices (delete their WAVs first to
// render them again); voices.json always lists them all.
//
//  1. writes `files/bench/voice-samples/<run>/voices.json`: every voice of
//     [VoiceSampleSet.voices] with its sample file and [PreviewLines] line;
//  2. installs every engine and voice pack those voices need through the
//     app's own installer (the catalog's downloads, sha256-checked), unless on
//     disk already;
//  3. renders each line through the app's system TTS (a TextToSpeech client
//     bound to this package: the path TalkBack takes, AudioSeal mark
//     included) to `<run>/<engine>/<key>.wav`, keeping WAVs already there.
//     Apps see only the user's aliases (#343), so each voice speaks through
//     one of our own, at 1.0x, dry and with no pause added: Pocket samples at
//     the voice's locked temperature (#232), else the default 0.3. It is one
//     row ([ALIAS_ID]), moved from voice to voice and deleted at the end.
//
// Logs `VoiceSample:` lines; the last one is `done ok=<n> failed=<m> …`.
// -----------------------------------------------------------------------------

@AndroidEntryPoint
class VoiceSampleService : Service() {

    @Inject lateinit var installer: EngineInstaller
    @Inject lateinit var aliases: VoiceAliasDao

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        BenchDevice.startForeground(this, NOTIFICATION_ID, "Rendering voice samples")
        val run = intent?.getStringExtra(EXTRA_RUN)
        val only = intent?.getStringExtra(EXTRA_ONLY)?.let(::Regex)
        scope.launch {
            try {
                if (run.isNullOrBlank()) Log.e(TAG, "done ok=0 failed=0 error=no run name") else render(run, only)
            } catch (t: Throwable) {
                Log.e(TAG, "done ok=0 failed=0 error=$t", t)
            } finally {
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun render(run: String, only: Regex?) {
        val dir = File(filesDir, "bench/voice-samples/$run").apply { mkdirs() }
        val voices = VoiceSampleSet.voices
        val list = JSONArray()
        for (v in voices) {
            list.put(
                JSONObject()
                    .put("id", v.id)
                    .put("engine", v.engine)
                    .put("file", VoiceSampleSet.fileFor(v.id))
                    .put("text", PreviewLines.lineFor(v)),
            )
        }
        File(dir, "voices.json").writeText(list.toString(1))
        Log.i(TAG, "list voices=${voices.size} engines=${voices.map { it.engine }.distinct().size}")

        val todo = voices.filter { only == null || only.containsMatchIn(it.id) }
        installAll(todo.map { it.id })

        val tts = connect()
        try {
            var ok = 0
            var failed = 0
            var skipped = 0
            for (v in todo) {
                val wav = File(dir, VoiceSampleSet.fileFor(v.id).removeSuffix(".opus") + ".wav")
                if (wav.length() > WAV_HEADER) {
                    skipped++
                    continue
                }
                wav.parentFile?.mkdirs()
                val voice = aliasOn(v, tts)
                val error = if (voice == null) "not listed" else synthesize(tts, voice, PreviewLines.lineFor(v), wav)
                if (error == null) ok++ else {
                    failed++
                    wav.delete()
                    Log.e(TAG, "fail ${v.id}: $error")
                }
            }
            Log.i(TAG, "done ok=$ok failed=$failed skipped=$skipped")
        } finally {
            tts.shutdown()
            withContext(NonCancellable) { aliases.delete(ALIAS_ID) }
        }
    }

    /**
     * Our alias, moved onto [v], as [tts] lists it; null when it never does
     * (the voice can't speak here). Its name is new each time: system TTS
     * picks the change up a moment later, and the old name would still find
     * the voice before.
     */
    private suspend fun aliasOn(v: VoiceMeta, tts: TextToSpeech): Voice? {
        val name = "voice sample ${SystemClock.elapsedRealtimeNanos()}"
        aliases.upsert(
            VoiceAlias(
                id = ALIAS_ID, name = name, engine = v.engine, voiceId = v.id, speed = 1f,
                effectPreset = EffectPreset.NONE.name, createdAt = System.currentTimeMillis(),
            ),
        )
        return withTimeoutOrNull(LISTED_MS) {
            var voice: Voice? = null
            while (voice == null) {
                voice = tts.voices.orEmpty().firstOrNull { it.name == name }
                if (voice == null) delay(50)
            }
            voice
        }
    }

    /** Each engine and pack [voiceIds] need, installed the way the Engines screen does. */
    private suspend fun installAll(voiceIds: List<String>) {
        val packs = voiceIds.mapNotNull(VitsVoiceCatalog::packIdOf).distinct()
        val engines = voiceIds.map { it.substringBefore(':') }.distinct() - VitsVoiceCatalog.ENGINE
        for (engine in engines) {
            if (installer.usableOnDisk(engine)) continue
            val t0 = SystemClock.elapsedRealtime()
            val result = installer.install(engine) {}
            Log.i(TAG, "install $engine ${if (result.isSuccess) "ok" else "failed: ${result.exceptionOrNull()}"} ${SystemClock.elapsedRealtime() - t0}ms")
        }
        for (pack in packs) {
            if (installer.packUsableOnDisk(pack)) continue
            val result = installer.installPack(pack) {}
            Log.i(TAG, "install pack $pack ${if (result.isSuccess) "ok" else "failed: ${result.exceptionOrNull()}"}")
        }
    }

    private suspend fun connect(): TextToSpeech = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            var tts: TextToSpeech? = null
            tts = TextToSpeech(this@VoiceSampleService, { status ->
                if (status == TextToSpeech.SUCCESS) cont.resume(tts!!) else cont.cancel(IllegalStateException("TTS init $status"))
            }, packageName)
        }
    }

    /** One line to [wav] in [voice]; null on success, else what went wrong. */
    private fun synthesize(tts: TextToSpeech, voice: Voice, text: String, wav: File): String? {
        if (tts.setVoice(voice) != TextToSpeech.SUCCESS) return "setVoice failed"
        val done = CountDownLatch(1)
        var error: String? = null
        val id = "s${SystemClock.elapsedRealtimeNanos()}"
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) {}
            override fun onDone(utteranceId: String) { if (utteranceId == id) done.countDown() }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String) { onError(utteranceId, TextToSpeech.ERROR) }
            override fun onError(utteranceId: String, errorCode: Int) {
                if (utteranceId == id) {
                    error = "engine error $errorCode"
                    done.countDown()
                }
            }
        })
        val t0 = SystemClock.elapsedRealtime()
        if (tts.synthesizeToFile(text, Bundle(), wav, id) != TextToSpeech.SUCCESS) return "synthesizeToFile refused"
        if (!done.await(TIMEOUT_S, TimeUnit.SECONDS)) return "no result in $TIMEOUT_S s"
        if (error == null) Log.i(TAG, "ok ${wav.parentFile?.name}/${wav.name} ${wav.length()}B ${SystemClock.elapsedRealtime() - t0}ms")
        return error
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "VoiceSample"
        const val EXTRA_RUN = "run"
        const val EXTRA_ONLY = "only"
        const val WAV_HEADER = 44L
        const val ALIAS_ID = "voice-sample-render"
        const val LISTED_MS = 10_000L
        const val TIMEOUT_S = 180L
        const val NOTIFICATION_ID = 0xB4
    }
}
