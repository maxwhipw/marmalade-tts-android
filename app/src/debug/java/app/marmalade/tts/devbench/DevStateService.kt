package app.marmalade.tts.devbench

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import app.marmalade.tts.audio.SpeechPlayer
import app.marmalade.tts.data.PreviewLines
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.VoiceSampleSet
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.engine.kitten.KittenDirectEngine
import app.marmalade.tts.lang.VoiceChoice
import app.marmalade.tts.perf.DeviceCapability
import app.marmalade.tts.perf.DeviceProbe
import app.marmalade.tts.playback.NarratorControl
import app.marmalade.tts.reader.ArticleBlock
import app.marmalade.tts.reader.ReaderArticle
import app.marmalade.tts.reader.ReaderPlaybackController
import app.marmalade.tts.service.MarmaladeSynthService
import app.marmalade.tts.service.TopAppHold
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// -----------------------------------------------------------------------------
// DevStateService — set the onboarding flag and the device probe, DEBUG ONLY
// -----------------------------------------------------------------------------
//
// Issue #19: onboarding's engine cards on a test phone, for a real probe and a
// forced-slow one, without wiping the app's data. Started from adb (guarded by
// android.permission.DUMP like the bench services):
//
//   adb shell am start-foreground-service \
//     -n app.marmalade.tts.debug/app.marmalade.tts.devbench.DevStateService \
//     --ez onboarded false --ef kittenRtf 0.9
//
// `onboarded` sets the onboarding-complete flag (false shows the wizard on the
// next launch). `kittenRtf` stores that Kitten benchmark RTF, as if the probe
// had measured it; a value <= 0 clears it, so the next probe measures again.
// Each extra is optional. The resulting state is logged under DevState.
//
// Issue #52: `--es speakFile <name> --es voice <voice id>` [`--ef speed <x>`]
// speaks `files/bench/<name>` in that voice through MarmaladeSynthService,
// the in-app path (Narrator, AudioTrack, wake lock, TopAppHold), as the Speak
// screen does: for timing and battery runs of in-app speech from adb.
//
// Issue #54: `--es readFile <name> --es voice <voice id>` [`--ef speed <x>`]
// reads `files/bench/<name>` in the reader instead (one block per blank-line
// paragraph, through ReaderPlaybackController, as the reader screen does), so
// a run can change the reader's speed mid-paragraph (`--ef readerSpeed <x>`)
// or stop everything (`--ez stop true`) like the reader's controls.
// `--es alias <name>` (issue #96) reads it with that alias instead of the bare
// voice (its pause between sentences, effect and speed), as the reader's
// voice sheet does when an alias is picked.
//
// Issue #128: `--ei memPollSeconds <n>` [`--ei memPollEvery <s>`, default 3]
// logs ActivityManager.MemoryInfo every s seconds for n seconds, staying in
// the foreground meanwhile, as `DevState: mem low=… avail=…MB threshold=…MB`,
// then a summary line: how often the phone said lowMemory in ordinary use.
//
// Issue #146: `--ei kittenProbeRuns <n>` [`--ez topApp true`] runs the app's
// own speed probe (DeviceCapability.measureKittenRtf, the Kitten benchmark
// setup and the reader take) n times, clearing the stored result before each
// run so every run measures. Kitten is released first, so run 0 is the cold
// case (as right after a download) and the rest are warm. `topApp` holds the
// reader's TTS session, so it renders on the cores the app in front gets.
// It logs the Tier-1 compute score, each run (`DevState: kittenProbe …`) and
// what the shipped EngineRecommender predicts for every engine from Tier 1
// alone and from the runs' median (`DevState: predict …`), then puts the
// stored measurement back as it was.
//
// Issue #204: `--es preview <voice id>` runs that voice's preview exactly as a
// picker's play button does (SpeechPlayer.preview with its PreviewLines line:
// the APK's audition sample when it has one, else a live render) and logs
// `DevState: preview … start` and `… result=… ms=…` (until playback ended).
// -----------------------------------------------------------------------------

@AndroidEntryPoint
class DevStateService : Service() {

    @Inject lateinit var settings: SettingsRepository
    @Inject lateinit var reader: ReaderPlaybackController
    @Inject lateinit var narrator: NarratorControl
    @Inject lateinit var aliasDao: VoiceAliasDao
    @Inject lateinit var capability: DeviceCapability
    @Inject lateinit var kitten: KittenDirectEngine
    @Inject lateinit var player: SpeechPlayer

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Starts still running. The service stops when the last one ends, so a
     * quick start (a speak) can't stop it under a long one (a memory poll).
     */
    private val running = java.util.concurrent.atomic.AtomicInteger()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        BenchDevice.startForeground(this, NOTIFICATION_ID, "Setting developer state")
        running.incrementAndGet()
        scope.launch {
            try {
                if (intent?.hasExtra(EXTRA_ONBOARDED) == true) {
                    settings.setOnboarded(intent.getBooleanExtra(EXTRA_ONBOARDED, true))
                }
                if (intent?.hasExtra(EXTRA_KITTEN_RTF) == true) {
                    val rtf = intent.getFloatExtra(EXTRA_KITTEN_RTF, 0f).toDouble()
                    if (rtf > 0) {
                        settings.setKittenRtfMeasurement(rtf, System.currentTimeMillis())
                    } else {
                        settings.clearKittenRtfMeasurement()
                    }
                }
                intent?.getStringExtra(EXTRA_SPEAK_FILE)?.let { speak(it, intent) }
                intent?.getStringExtra(EXTRA_READ_FILE)?.let { read(it, intent) }
                intent?.getStringExtra(EXTRA_PREVIEW)?.let { preview(it) }
                if (intent?.hasExtra(EXTRA_READER_SPEED) == true) {
                    val speed = intent.getFloatExtra(EXTRA_READER_SPEED, 1f)
                    reader.setSpeed(speed)
                    Log.i(TAG, "reader speed=$speed")
                }
                if (intent?.getBooleanExtra(EXTRA_STOP, false) == true) {
                    narrator.stop()
                    Log.i(TAG, "stop")
                }
                if (intent?.hasExtra(EXTRA_KITTEN_PROBE_RUNS) == true) {
                    kittenProbe(intent.getIntExtra(EXTRA_KITTEN_PROBE_RUNS, 1), intent.getBooleanExtra(EXTRA_TOP_APP, false))
                }
                if (intent?.hasExtra(EXTRA_MEM_POLL_SECONDS) == true) {
                    pollMemory(intent.getIntExtra(EXTRA_MEM_POLL_SECONDS, 0), intent.getIntExtra(EXTRA_MEM_POLL_EVERY, 3))
                }
                Log.i(
                    TAG,
                    "state onboarded=${settings.onboarded.first()} " +
                        "kittenRtf=${settings.kittenRtfMeasurement.first()?.rtf}",
                )
            } finally {
                if (running.decrementAndGet() == 0) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** Hands `files/bench/[name]` to the synth service as a one-shot, via a cache file (no 10 000-char clamp). */
    private fun speak(name: String, intent: Intent) {
        val text = java.io.File(filesDir, "bench/$name")
        val handoff = java.io.File(cacheDir, "dev-speak.txt")
        text.copyTo(handoff, overwrite = true)
        val speak = Intent(this, MarmaladeSynthService::class.java)
            .setAction(MarmaladeSynthService.ACTION_SPEAK)
            .putExtra(MarmaladeSynthService.EXTRA_TEXT_FILE, handoff.absolutePath)
            .putExtra(MarmaladeSynthService.EXTRA_VOICE, intent.getStringExtra(EXTRA_VOICE))
            .putExtra(MarmaladeSynthService.EXTRA_SPEED, intent.getFloatExtra(EXTRA_SPEED, 1f))
        startForegroundService(speak)
        Log.i(TAG, "speak file=$name voice=${intent.getStringExtra(EXTRA_VOICE)} chars=${text.length()}")
    }

    /** A picker's preview of [voiceId] ([VoiceSampleSet] voices only: their line is known without Room). */
    private suspend fun preview(voiceId: String) {
        val voice = VoiceSampleSet.voices.firstOrNull { it.id == voiceId }
        if (voice == null) {
            Log.e(TAG, "preview voice=$voiceId: not a sampled voice")
            return
        }
        val t0 = android.os.SystemClock.elapsedRealtime()
        Log.i(TAG, "preview voice=$voiceId start")
        val result = player.preview(PreviewLines.lineFor(voice), voiceId)
        Log.i(TAG, "preview voice=$voiceId result=${result.exceptionOrNull() ?: "ok"} ms=${android.os.SystemClock.elapsedRealtime() - t0}")
    }

    /** Reads `files/bench/[name]` in the reader: one paragraph block per blank-line-separated paragraph. */
    private suspend fun read(name: String, intent: Intent) {
        val text = java.io.File(filesDir, "bench/$name").readText()
        val paragraphs = text.split(Regex("\\n\\s*\\n")).map { it.trim().replace(Regex("\\s+"), " ") }.filter { it.isNotEmpty() }
        val alias = intent.getStringExtra(EXTRA_ALIAS)?.let { aliasDao.findByName(it) }
        val voiceId = alias?.voiceId ?: intent.getStringExtra(EXTRA_VOICE) ?: return
        val article = ReaderArticle(
            url = "dev://$name/${System.currentTimeMillis()}",
            title = name,
            byline = null,
            blocks = paragraphs.map { ArticleBlock.Paragraph(it) },
            totalTextChars = paragraphs.sumOf { it.length },
        )
        val choice = alias?.let { VoiceChoice.Alias(it.id, it.voiceId, it.engine, it.speed) }
            ?: VoiceChoice.Installed(voiceId, voiceId.substringBefore(':'))
        reader.open(article, intent.getFloatExtra(EXTRA_SPEED, 1f), choice)
        reader.play()
        Log.i(TAG, "read file=$name voice=$voiceId alias=${alias?.name} pauseMs=${alias?.sentencePauseMs} blocks=${paragraphs.size}")
    }

    /** Runs the app's Kitten speed probe [runs] times and logs it with the predictions it leads to. */
    private suspend fun kittenProbe(runs: Int, topApp: Boolean) {
        val hold = if (topApp) withContext(Dispatchers.Main) { TopAppHold.selfSession(this@DevStateService) } else null
        val stored = settings.kittenRtfMeasurement.first()
        try {
            if (hold != null) kotlinx.coroutines.delay(TOP_APP_SETTLE_MS) // the session binds asynchronously
            val score = capability.computeScore()
            val fastCores = TopAppHold.supported
            Log.i(TAG, BenchSupport.predictionsLine("tier1", DeviceProbe(null, score, fastCores)))
            kitten.release()
            val rtfs = ArrayList<Double>()
            repeat(runs.coerceAtLeast(1)) { run ->
                val loaded = kitten.isLoaded()
                settings.clearKittenRtfMeasurement()
                val rtf = capability.measureKittenRtf()
                Log.i(TAG, "kittenProbe run=$run loadedBefore=$loaded topApp=$topApp rtf=$rtf ${BenchDevice.thermal(this)}")
                rtf?.let(rtfs::add)
                kotlinx.coroutines.delay(PROBE_GAP_MS)
            }
            if (rtfs.isNotEmpty()) {
                Log.i(TAG, BenchSupport.predictionsLine("kitten", DeviceProbe(BenchSupport.median(rtfs), score, fastCores)))
            }
        } finally {
            withContext(NonCancellable) {
                if (stored != null) settings.setKittenRtfMeasurement(stored.rtf, stored.measuredAtMillis) else settings.clearKittenRtfMeasurement()
                hold?.let { withContext(Dispatchers.Main) { it.shutdown() } }
            }
        }
    }

    /** Logs [android.app.ActivityManager.MemoryInfo] every [everySeconds] for [seconds], then how often it was low. */
    private suspend fun pollMemory(seconds: Int, everySeconds: Int) {
        val am = getSystemService(android.app.ActivityManager::class.java)
        var samples = 0
        var low = 0
        var minHeadroomMb = Long.MAX_VALUE
        val end = android.os.SystemClock.elapsedRealtime() + seconds * 1000L
        while (android.os.SystemClock.elapsedRealtime() < end) {
            val info = android.app.ActivityManager.MemoryInfo().also(am::getMemoryInfo)
            samples++
            if (info.lowMemory) low++
            val headroomMb = (info.availMem - info.threshold) / MB
            minHeadroomMb = minOf(minHeadroomMb, headroomMb)
            Log.i(TAG, "mem low=${info.lowMemory} avail=${info.availMem / MB}MB threshold=${info.threshold / MB}MB headroom=${headroomMb}MB")
            kotlinx.coroutines.delay(everySeconds * 1000L)
        }
        Log.i(TAG, "mem summary samples=$samples low=$low minHeadroom=${minHeadroomMb}MB")
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "DevState"
        const val EXTRA_ONBOARDED = "onboarded"
        const val EXTRA_KITTEN_RTF = "kittenRtf"
        const val EXTRA_SPEAK_FILE = "speakFile"
        const val EXTRA_VOICE = "voice"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_ALIAS = "alias"
        const val EXTRA_READ_FILE = "readFile"
        const val EXTRA_PREVIEW = "preview"
        const val EXTRA_READER_SPEED = "readerSpeed"
        const val EXTRA_STOP = "stop"
        const val EXTRA_MEM_POLL_SECONDS = "memPollSeconds"
        const val EXTRA_MEM_POLL_EVERY = "memPollEvery"
        const val EXTRA_KITTEN_PROBE_RUNS = "kittenProbeRuns"
        const val EXTRA_TOP_APP = "topApp"
        const val TOP_APP_SETTLE_MS = 2_000L
        const val PROBE_GAP_MS = 1_000L
        const val MB = 1024L * 1024L
        const val NOTIFICATION_ID = 0xB3
    }
}
