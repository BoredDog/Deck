package com.nav.deck

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mediapipe.tasks.genai.llminference.PromptTemplates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * "Smart polish": Gemma 3 1B on this phone rewrites a quick-add line clean, like Deck on the Mac does with Apple's model
 * (Planner.swift `QuickAdd.polish`). Opt-in; the model file is copied in by the user, never downloaded or bundled.
 */
object SmartPolish {
    private const val MIN_BYTES = 100_000_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Copy progress 0..1 while setting up, else null. */
    var progress by mutableStateOf<Float?>(null)
        private set
    /** Why the last setup failed, for the footer. */
    var problem by mutableStateOf<String?>(null)
    /** Bumped when the model file appears or goes, so the screen re-reads it. */
    var version by mutableStateOf(0)
        private set

    @Volatile private var engine: LlmInference? = null
    @Volatile private var loading = false
    @Volatile private var cpuOnly = false
    /** False after `close`, so a load still in flight then frees its engine instead of keeping it. */
    @Volatile private var wanted = false
    private val lock = Any()

    fun model(ctx: Context) = File(ctx.filesDir, "models/gemma.task")
    fun isOn(ctx: Context) = ctx.getSharedPreferences("deck", 0).getBoolean("smartPolish", false)
    fun ready(ctx: Context) = isOn(ctx) && model(ctx).isFile

    fun setOn(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences("deck", 0).edit().putBoolean("smartPolish", on).apply()
        if (on) warm(ctx) else close()
    }

    /** Loads the model in the background (several seconds the first time), so the first polish isn't the slow one. */
    fun warm(ctx: Context) {
        wanted = true
        if (engine != null || loading || !ready(ctx)) return
        loading = true
        val app = ctx.applicationContext
        scope.launch {
            try {
                val e = open(app, if (cpuOnly) LlmInference.Backend.CPU else LlmInference.Backend.GPU)
                    ?: open(app, LlmInference.Backend.CPU).also { cpuOnly = true }
                synchronized(lock) { if (wanted && ready(app) && engine == null) engine = e else e?.close() }
            } finally { loading = false }
        }
    }

    private fun open(ctx: Context, backend: LlmInference.Backend): LlmInference? = runCatching {
        LlmInference.createFromOptions(
            ctx,
            LlmInference.LlmInferenceOptions.builder().setModelPath(model(ctx).path).setMaxTokens(256).setPreferredBackend(backend).build(),
        )
    }.onFailure { Log.w("SmartPolish", "No $backend engine", it) }.getOrNull()

    /** Frees the model's memory (about 1 GB). The next polish loads it again. */
    fun close() = synchronized(lock) { wanted = false; engine?.close(); engine = null }

    /**
     * The model's one-line rewrite of `raw`, or null: not loaded yet (starts loading), an error, or 3 s gone by.
     * Cancelling the caller cancels the generation.
     */
    suspend fun polish(ctx: Context, raw: String): String? {
        val e = engine ?: run { warm(ctx); return null }
        return runInterruptible(Dispatchers.IO) {
            synchronized(lock) {
                if (engine !== e) return@runInterruptible null
                var session: LlmInferenceSession? = null
                try {
                    session = LlmInferenceSession.createFromOptions(e, sessionOptions)
                    session.addQueryChunk("$INSTRUCTIONS\n\n${raw.trim()}")
                    val future = session.generateResponseAsync()
                    try {
                        clean(future.get(3, TimeUnit.SECONDS))
                    } catch (t: Throwable) {
                        session.cancelGenerateResponseAsync()
                        runCatching { future.get(2, TimeUnit.SECONDS) }   // let it stop before the session closes
                        throw t
                    }
                } catch (t: java.util.concurrent.TimeoutException) {
                    null
                } catch (t: InterruptedException) {
                    throw t
                } catch (t: Throwable) {
                    // The GPU loaded but can't run it: next time, the CPU.
                    Log.w("SmartPolish", "Polish failed", t)
                    if (!cpuOnly) { cpuOnly = true; engine?.close(); engine = null }
                    null
                } finally {
                    runCatching { session?.close() }
                }
            }
        }
    }

    // Gemma 3's own chat format; the instructions go in the user turn because Gemma has no system turn.
    private val sessionOptions by lazy { LlmInferenceSession.LlmInferenceSessionOptions.builder()
        .setTopK(1)   // greedy, like the Mac's samplingMode: .greedy
        .setPromptTemplates(
            PromptTemplates.builder()
                .setUserPrefix("<start_of_turn>user\n").setUserSuffix("<end_of_turn>\n")
                .setModelPrefix("<start_of_turn>model\n").setModelSuffix("<end_of_turn>\n").build(),
        ).build() }

    /** First line, no quotes; and if it echoed the example format "raw -> clean", only the clean part. */
    internal fun clean(out: String): String? =
        out.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?.substringAfterLast("->")?.trim(' ', '"', '“', '”', '`')?.ifEmpty { null }

    // Word for word the Mac's (Planner.swift polishInstructions).
    private val INSTRUCTIONS = """
        You tidy lines typed into a calendar's quick add. Rewrite the line as one clean, correctly spelled English line.
        Keep every day, date, time and duration and every name exactly as meant. Write times like 11:30pm, durations like "for half an hour", and acronyms in capitals. You may add a small linking word such as "with" when the line implies it. Never invent details, never add a day, time, place or person that is not there. Reply with the line only.
        Examples:
        dentist apt fri 3pm -> Dentist appointment Friday 3pm
        call mum tmrw at 5 for 10 mins -> Call Mum tomorrow at 5 for 10 minutes
    """.trimIndent()

    // MARK: setup

    /** Copies the chosen .task file to `model`, streamed, through a temp name so a cut-off copy never looks ready. */
    fun install(ctx: Context, uri: Uri) {
        if (progress != null) return
        val cr = ctx.contentResolver
        val (name, size) = cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0).orEmpty() to (if (it.isNull(1)) 0L else it.getLong(1)) else null
        } ?: ("" to 0L)
        if (!name.endsWith(".task", ignoreCase = true) || size < MIN_BYTES) {
            problem = "That isn't the model. Choose the .task file (over 100 MB)."
            return
        }
        problem = null
        progress = 0f
        val dest = model(ctx)
        val part = File(dest.parentFile, "gemma.task.part")
        scope.launch {
            try {
                dest.parentFile?.mkdirs()
                val input = cr.openInputStream(uri) ?: error("Can't open")
                var done = 0L
                input.use { i ->
                    part.outputStream().use { o ->
                        val buf = ByteArray(1 shl 20)
                        while (true) {
                            val n = i.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            done += n
                            progress = (done.toFloat() / size).coerceAtMost(1f)
                        }
                    }
                }
                // A copy cut short (the file moved, a cloud provider gave up) must never look like the model.
                if (done != size) error("Copied $done of $size bytes")
                close()
                if (!part.renameTo(dest)) error("Can't rename")
                if (isOn(ctx)) warm(ctx)
            } catch (t: Throwable) {
                Log.w("SmartPolish", "Setup failed", t)
                part.delete()
                problem = "Couldn't copy it. Check there's about 600 MB free, then try again."
            } finally {
                progress = null
                version++
            }
        }
    }

    fun remove(ctx: Context) {
        close()
        model(ctx).delete()
        version++
    }
}
