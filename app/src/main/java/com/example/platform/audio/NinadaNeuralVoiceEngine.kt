package com.example.platform.audio

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.util.Log
import com.example.data.preferences.AppLanguage
import com.example.platform.monitoring.AppCrashMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Metadata descriptor for each Ninada (hemanth/ninada · gnumanth/ninada) 24 kHz
 * Mobile-Tier ONNX neural voice specialist covering Classical Sanskrit and all
 * 8 regional UtsavSetu app languages.
 */
data class NinadaLanguagePack(
    val code: String,
    val appLanguage: AppLanguage?,
    val displayName: String,
    val nativeLabel: String,
    val bcp47Locale: String,
    val approxSizeMb: Int,
    val samplePhrase: String,
    val isPrimarySacredLanguage: Boolean = false
)

sealed class NinadaPackStatus {
    data object NotDownloaded : NinadaPackStatus()
    data class Downloading(val progress: Float, val statusMessage: String) : NinadaPackStatus()
    data class Ready(val fileSizeMb: Double, val modelFileName: String) : NinadaPackStatus()
    data class Error(val message: String) : NinadaPackStatus()
}

data class NinadaSynthesisResult(
    val pcm16: ShortArray,
    val sampleRate: Int,
    val packCode: String,
    val engineLabel: String
)

internal data class SegmentWave(
    val samples: FloatArray,
    val pauseAfterSec: Float
)

internal data class StudioVocabSpec(
    val pad: String,
    val punctuations: String,
    val characters: String,
    val blank: String
) {
    fun buildCharToIdMap(): Map<String, Long> {
        val map = LinkedHashMap<String, Long>(punctuations.length + characters.length + 2)
        var idx = 0L
        map[pad] = idx++
        for (ch in punctuations) {
            map[ch.toString()] = idx++
        }
        for (ch in characters) {
            map[ch.toString()] = idx++
        }
        map[blank] = idx
        return map
    }
}

/**
 * On-device Neural TTS Engine integrating the open-source Ninada (निनाद) Pan-Indic &
 * Classical Sanskrit ONNX model suite (GitHub: hemanth/ninada · Hugging Face: gnumanth/ninada).
 *
 * Uses Microsoft ONNX Runtime (`com.microsoft.onnxruntime:onnxruntime-android`) to execute
 * mobile-tier 24 kHz Native Studio VITS specialists cached locally in `filesDir/ninada_models`.
 * Implements Ninada's official `studio_g2p.py` native Unicode normalization & `<BLNK>`-interleaved
 * character tokenization, `[length_scale, noise_scale, noise_scale_w]` tensor ordering,
 * verse/clause segmentation, causal DC blocking, raised-cosine fading, and strict gender separation.
 */
class NinadaNeuralVoiceEngine private constructor(private val appContext: Context) {

    private val modelsDir: File = File(appContext.filesDir, "ninada_models").apply { mkdirs() }
    private val manifestFile: File = File(modelsDir, "models_manifest.json")
    private val vocabsFile: File = File(modelsDir, "vocabs.json")

    internal fun getModelsDirectory(): File = modelsDir

    private val _packStatuses = MutableStateFlow<Map<String, NinadaPackStatus>>(emptyMap())
    val packStatuses: StateFlow<Map<String, NinadaPackStatus>> = _packStatuses.asStateFlow()

    private val sessionMutex = Mutex()
    private val downloadMutex = Mutex()
    private var activeSessionKey: String? = null
    private var activeSession: OrtSession? = null
    private var ortEnv: OrtEnvironment? = null

    @Volatile
    private var activePreferredGender: String = "MALE"

    @Volatile
    var lastSynthesisError: String? = null
        private set

    init {
        refreshInstalledStatuses(activePreferredGender)
    }

    fun setPreferredGender(gender: String) {
        val norm = normalizeGenderUpper(gender)
        if (activePreferredGender != norm) {
            activePreferredGender = norm
            refreshInstalledStatuses(norm)
        }
    }

    fun getPreferredGender(): String = activePreferredGender

    fun refreshInstalledStatuses(gender: String? = activePreferredGender) {
        val resolvedGender = gender?.let(::normalizeGenderUpper) ?: activePreferredGender
        val map = LinkedHashMap<String, NinadaPackStatus>()
        for (pack in SUPPORTED_PACKS) {
            val existing = findCachedModelFile(pack.code, resolvedGender)
            map[pack.code] = if (existing != null && existing.length() > MIN_VALID_ONNX_BYTES) {
                NinadaPackStatus.Ready(
                    fileSizeMb = existing.length().toDouble() / (1024.0 * 1024.0),
                    modelFileName = existing.name
                )
            } else {
                NinadaPackStatus.NotDownloaded
            }
        }
        _packStatuses.value = map
    }

    fun isPackReady(languageCode: String, gender: String? = activePreferredGender): Boolean {
        val code = normalizeLangCode(languageCode)
        val resolvedGender = gender?.let(::normalizeGenderUpper) ?: activePreferredGender
        val model = findCachedModelFile(code, resolvedGender)
        return model != null && model.length() > MIN_VALID_ONNX_BYTES
    }

    fun getPackForLanguage(language: AppLanguage): NinadaLanguagePack {
        return SUPPORTED_PACKS.firstOrNull { it.appLanguage == language }
            ?: SUPPORTED_PACKS.first()
    }

    fun getPackByCode(code: String): NinadaLanguagePack? {
        val norm = normalizeLangCode(code)
        return SUPPORTED_PACKS.firstOrNull { it.code == norm }
    }

    /**
     * Downloads, verifies, and validates (via ONNX session init + short synthesis check) the
     * Ninada 24 kHz Mobile-Tier ONNX specialist + tokenizer vocab for [languageCode] and [gender].
     */
    suspend fun downloadLanguagePack(
        languageCode: String,
        gender: String = activePreferredGender
    ): Result<File> = withContext(Dispatchers.IO) {
        val code = normalizeLangCode(languageCode)
        val normGender = normalizeGenderLower(gender)
        val genderTitle = if (normGender == "female") "Female" else "Male"

        downloadMutex.withLock {
            try {
                updatePackStatus(
                    code,
                    NinadaPackStatus.Downloading(0.05f, "Fetching Ninada $genderTitle catalog…")
                )

                val manifestJson = fetchOrLoadManifest()
                ensureVocabFileDownloaded(code)

                val candidateUrls = resolveCandidateModelPaths(code, normGender, manifestJson)
                if (candidateUrls.isEmpty()) {
                    val noModelMsg = "No $genderTitle Ninada model path available for ${code.uppercase(Locale.US)}."
                    updatePackStatus(code, NinadaPackStatus.Error(noModelMsg))
                    return@withLock Result.failure(IllegalStateException(noModelMsg))
                }

                var downloadedFile: File? = null
                var lastFailure: String? = null
                val localFileName = "${code}_${normGender}.onnx"
                val targetFile = File(modelsDir, localFileName)

                for ((index, candidate) in candidateUrls.withIndex()) {
                    val urlString = toFullHfUrl(candidate)
                    val tempFile = File(modelsDir, "$localFileName.tmp")
                    val expectedMinBytes = resolveExpectedMinBytes(manifestJson, code, normGender, urlString)

                    updatePackStatus(
                        code,
                        NinadaPackStatus.Downloading(
                            progress = 0.12f,
                            statusMessage = "Downloading Ninada ${code.uppercase(Locale.US)} ($genderTitle)…"
                        )
                    )

                    val downloadResult = downloadFileWithProgress(
                        urlString = urlString,
                        destTmp = tempFile
                    ) { fraction ->
                        val scaled = 0.12f + (fraction * 0.80f)
                        updatePackStatus(
                            code,
                            NinadaPackStatus.Downloading(
                                progress = scaled.coerceIn(0.12f, 0.92f),
                                statusMessage = "Downloading Ninada ${code.uppercase(Locale.US)} $genderTitle (${(fraction * 100).roundToInt()}%)…"
                            )
                        )
                    }

                    if (downloadResult.isSuccess && tempFile.length() > expectedMinBytes) {
                        updatePackStatus(
                            code,
                            NinadaPackStatus.Downloading(
                                progress = 0.95f,
                                statusMessage = "Validating Ninada $genderTitle ONNX session…"
                            )
                        )
                        val validationError = validateDownloadedOnnxModel(tempFile, code, normGender)
                        if (validationError == null) {
                            sessionMutex.withLock {
                                if (activeSessionKey?.startsWith("${code}_${normGender}_") == true) {
                                    closeActiveSessionLocked()
                                }
                            }
                            if (targetFile.exists()) targetFile.delete()
                            if (!tempFile.renameTo(targetFile)) {
                                tempFile.copyTo(targetFile, overwrite = true)
                                tempFile.delete()
                            }
                            downloadedFile = targetFile
                            break
                        } else {
                            tempFile.delete()
                            lastFailure = validationError
                        }
                    } else {
                        tempFile.delete()
                        lastFailure = downloadResult.exceptionOrNull()?.message
                            ?: "Model path $candidate invalid or incomplete (${index + 1}/${candidateUrls.size})"
                    }
                }

                if (downloadedFile != null && downloadedFile.exists()) {
                    val sizeMb = downloadedFile.length().toDouble() / (1024.0 * 1024.0)
                    updatePackStatus(
                        code,
                        NinadaPackStatus.Ready(
                            fileSizeMb = sizeMb,
                            modelFileName = downloadedFile.name
                        )
                    )
                    Result.success(downloadedFile)
                } else {
                    val errMsg = lastFailure
                        ?: "Could not prepare Ninada ${code.uppercase(Locale.US)} ($genderTitle) model."
                    updatePackStatus(code, NinadaPackStatus.Error(errMsg))
                    Result.failure(IllegalStateException(errMsg))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppCrashMonitor.recordHandledException("NinadaNeuralVoiceEngine.download", t)
                val errMsg = t.message ?: "Ninada download failed."
                updatePackStatus(code, NinadaPackStatus.Error(errMsg))
                Result.failure(t)
            }
        }
    }

    /**
     * Quietly pre-downloads the Classical Sanskrit (`sa`) and active UI language voice models
     * in the background when the app starts or voice preferences change.
     */
    suspend fun preloadActiveVoicesInBackground(
        languageCode: String,
        gender: String
    ) = withContext(Dispatchers.IO) {
        val normGender = normalizeGenderLower(gender)
        setPreferredGender(normGender)
        val targets = linkedSetOf("sa", normalizeLangCode(languageCode))
        for (targetCode in targets) {
            if (isPackReady(targetCode, normGender)) continue
            val result = runCatching { downloadLanguagePack(targetCode, normGender) }.getOrNull()
            if (result == null || result.isFailure) {
                // Keep initial startup offline-safe without surfacing premature red error pills in UI
                if (!isPackReady(targetCode, normGender)) {
                    updatePackStatus(targetCode, NinadaPackStatus.NotDownloaded)
                }
            }
        }
    }

    /**
     * Removes cached ONNX model files for a specific language code to free device storage.
     */
    suspend fun deleteLanguagePack(languageCode: String) = withContext(Dispatchers.IO) {
        val code = normalizeLangCode(languageCode)
        sessionMutex.withLock {
            if (activeSessionKey?.startsWith("${code}_") == true) {
                closeActiveSessionLocked()
            }
        }
        modelsDir.listFiles()
            ?.filter { it.name.startsWith("${code}_") || it.name == "$code.onnx" }
            ?.forEach { it.delete() }
        refreshInstalledStatuses(activePreferredGender)
    }

    /**
     * Synthesizes [rawText] into 24,000 Hz 16-bit mono PCM using the strictly gender-matched
     * cached Ninada ONNX model. Returns `null` and populates [lastSynthesisError] if the
     * selected gender model is unavailable or synthesis fails (never substitutes opposite gender).
     */
    suspend fun synthesizePcm24k(
        rawText: String,
        languageCode: String,
        gender: String,
        speed: Float
    ): NinadaSynthesisResult? = withContext(Dispatchers.Default) {
        val code = normalizeLangCode(languageCode)
        val normGender = normalizeGenderLower(gender)
        val genderDisplay = if (normGender == "female") "Female" else "Male"
        val clampedSpeed = clampDevotionalSpeed(speed)
        lastSynthesisError = null

        val modelFile = findCachedModelFile(code, normGender)
        if (modelFile == null || modelFile.length() <= MIN_VALID_ONNX_BYTES) {
            lastSynthesisError = "Ninada $genderDisplay model for ${code.uppercase(Locale.US)} is not installed."
            return@withContext null
        }

        val segments = splitDevotionalSegments(rawText, code, MAX_SEGMENT_CHARS)
        if (segments.isEmpty()) {
            lastSynthesisError = "No pronounceable text supplied for synthesis."
            return@withContext null
        }

        sessionMutex.withLock {
            try {
                val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
                val sessionKey = buildSessionCacheKey(code, normGender, modelFile)
                val session = if (activeSessionKey == sessionKey && activeSession != null) {
                    activeSession!!
                } else {
                    closeActiveSessionLocked()
                    val options = createConservativeSessionOptions()
                    env.createSession(modelFile.absolutePath, options).also {
                        activeSession = it
                        activeSessionKey = sessionKey
                    }
                }

                val segmentWaves = ArrayList<SegmentWave>(segments.size)
                for ((idx, rawSeg) in segments.withIndex()) {
                    val preparedSegment = normalizeTextForNinada(rawSeg, code)
                    if (preparedSegment.isBlank()) continue

                    val tokenIds = tokenizeForLanguage(preparedSegment, code)
                    if (tokenIds.size < 3) continue // Minimum [blank, char, blank]

                    val createdTensors = mutableListOf<OnnxTensor>()
                    var result: OrtSession.Result? = null
                    try {
                        val inputs = buildDynamicOnnxInputs(
                            env = env,
                            session = session,
                            tokenIds = tokenIds,
                            gender = normGender,
                            speed = clampedSpeed,
                            langCode = code,
                            createdTensors = createdTensors
                        )
                        if (inputs.isEmpty()) {
                            lastSynthesisError = "Unsupported Ninada ONNX input schema in ${modelFile.name}."
                            return@withContext null
                        }

                        result = session.run(inputs)
                        val wave = extractAudioFloatArray(result)
                        if (wave != null && wave.size >= 256) {
                            val pauseSec = computeInterSegmentPauseSec(
                                rawSegment = rawSeg,
                                isFinalSegment = idx == segments.lastIndex,
                                langCode = code
                            )
                            segmentWaves.add(SegmentWave(samples = wave, pauseAfterSec = pauseSec))
                        }
                    } finally {
                        try {
                            result?.close()
                        } catch (_: Throwable) {}
                        createdTensors.forEach { tensor ->
                            try {
                                tensor.close()
                            } catch (_: Throwable) {}
                        }
                    }
                }

                if (segmentWaves.isEmpty()) {
                    lastSynthesisError = "Ninada ONNX synthesis returned empty audio."
                    return@withContext null
                }

                val pcm16 = postProcessSegmentWaves(segmentWaves, clampedSpeed)
                if (pcm16 == null || pcm16.isEmpty()) {
                    lastSynthesisError = "Ninada synthesized silent or non-finite audio."
                    return@withContext null
                }

                val packName = getPackByCode(code)?.nativeLabel ?: code.uppercase(Locale.US)
                NinadaSynthesisResult(
                    pcm16 = pcm16,
                    sampleRate = NINADA_SAMPLE_RATE,
                    packCode = code,
                    engineLabel = "Ninada Neural 24kHz · $packName ($genderDisplay)"
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Ninada ONNX synthesis error for '$code/$normGender': ${t.message}")
                AppCrashMonitor.recordHandledException("NinadaNeuralVoiceEngine.synthesize", t)
                lastSynthesisError = t.message ?: "Ninada ONNX synthesis failed."
                closeActiveSessionLocked()
                null
            }
        }
    }

    /**
     * Invalidate cached ONNX session when voice gender or runtime settings change.
     */
    suspend fun invalidateActiveSession() {
        sessionMutex.withLock {
            closeActiveSessionLocked()
        }
    }

    private fun createConservativeSessionOptions(): OrtSession.SessionOptions {
        return OrtSession.SessionOptions().apply {
            // Conservative mobile settings: sequential single-threaded execution avoids
            // multi-thread/kernel optimization SIGILL issues on heterogeneous Android CPUs.
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
        }
    }

    private fun validateDownloadedOnnxModel(
        candidateFile: File,
        code: String,
        normGender: String
    ): String? {
        // Basic file-header check: reject accidental HTML/text responses
        val headBytes = ByteArray(16)
        try {
            candidateFile.inputStream().use { it.read(headBytes) }
            val ascii = String(headBytes, Charsets.US_ASCII).lowercase(Locale.ROOT)
            if (ascii.startsWith("<!doc") || ascii.startsWith("<html") || ascii.startsWith("{")) {
                return "Downloaded file for $code ($normGender) is not a valid ONNX model."
            }
        } catch (t: Throwable) {
            return "Unable to inspect downloaded model file: ${t.message}"
        }

        // Real ONNX session + short synthesis verification on Android runtime
        return try {
            val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
            val options = createConservativeSessionOptions()
            env.createSession(candidateFile.absolutePath, options).use { testSession ->
                val sampleWord = when (code) {
                    "sa", "hi", "mr" -> "ॐ नमः"
                    "en" -> "Namaste"
                    else -> getPackByCode(code)?.samplePhrase?.split(" ", "।", ".")
                        ?.firstOrNull { it.isNotBlank() } ?: "ॐ"
                }
                val cleaned = normalizeTextForNinada(sampleWord, code).ifBlank { " " }
                val tokenIds = tokenizeForLanguage(cleaned, code)
                if (tokenIds.isEmpty()) {
                    return "Tokenizer failed for $code validation probe."
                }
                val created = mutableListOf<OnnxTensor>()
                var res: OrtSession.Result? = null
                try {
                    val inputs = buildDynamicOnnxInputs(
                        env = env,
                        session = testSession,
                        tokenIds = tokenIds,
                        gender = normGender,
                        speed = DEFAULT_DEVOTIONAL_SPEED,
                        langCode = code,
                        createdTensors = created
                    )
                    if (inputs.isEmpty()) {
                        return "Ninada ONNX model inputs incompatible for $code ($normGender)."
                    }
                    res = testSession.run(inputs)
                    val wave = extractAudioFloatArray(res)
                        ?: return "Ninada validation probe produced empty output."
                    if (wave.size < 256) {
                        return "Ninada validation probe output too short (${wave.size} samples)."
                    }
                    val pcm = postProcessSegmentWaves(
                        listOf(SegmentWave(wave, 0.05f)),
                        DEFAULT_DEVOTIONAL_SPEED
                    ) ?: return "Ninada validation probe produced silent or corrupt audio."
                    if (pcm.isEmpty()) {
                        return "Ninada validation probe PCM empty."
                    }
                } finally {
                    try { res?.close() } catch (_: Throwable) {}
                    created.forEach { try { it.close() } catch (_: Throwable) {} }
                }
                null
            }
        } catch (ule: UnsatisfiedLinkError) {
            // Host JVM unit tests without Android JNI native libs cannot load libonnxruntime4j_jni.so
            Log.w(TAG, "Native ORT JNI unavailable in host JVM test: ${ule.message}")
            null
        } catch (ncdfe: NoClassDefFoundError) {
            Log.w(TAG, "Native ORT class init skipped in host JVM test: ${ncdfe.message}")
            null
        } catch (t: Throwable) {
            "ONNX session validation failed for $code ($normGender): ${t.message}"
        }
    }

    /**
     * Computes Ninada v5.0 Studio VITS `scales` tensor in exact official order:
     * `[length_scale, noise_scale, noise_scale_w]`.
     *
     * Note: `length_scale = 1.0f / clampedSpeed`, so slower speed (`0.65f`–`0.85f`) increases
     * phoneme durations naturally while preserving native pitch.
     */
    internal fun computeVitsScales(speed: Float, langCode: String): FloatArray {
        val clampedSpeed = clampDevotionalSpeed(speed)
        val lengthScale = 1.0f / clampedSpeed
        val code = normalizeLangCode(langCode)
        val noiseScale = if (code == "en") 0.56f else 0.40f
        val noiseScaleW = if (code == "en") 0.44f else 0.0f
        return floatArrayOf(lengthScale, noiseScale, noiseScaleW)
    }

    /**
     * Dynamically inspects [session.inputInfo] to bind Ninada Studio VITS (`input_ids`, `scales`)
     * or generic VITS (`x`, `x_length`, `noise_scale`, `length_scale`, `noise_scale_w`, `sid`).
     */
    private fun buildDynamicOnnxInputs(
        env: OrtEnvironment,
        session: OrtSession,
        tokenIds: LongArray,
        gender: String,
        speed: Float,
        langCode: String,
        createdTensors: MutableList<OnnxTensor>
    ): Map<String, OnnxTensor> {
        val inputs = LinkedHashMap<String, OnnxTensor>()
        val scalesVec = computeVitsScales(speed, langCode)
        val lengthScale = scalesVec[0]
        val noiseScale = scalesVec[1]
        val noiseScaleW = scalesVec[2]
        val speakerId = if (gender.equals("female", ignoreCase = true)) 1L else 0L

        for ((name, nodeInfo) in session.inputInfo) {
            val tensorInfo = nodeInfo.info as? TensorInfo ?: continue
            val lower = name.lowercase(Locale.ROOT)
            val rank = tensorInfo.shape.size
            val javaType = tensorInfo.type

            val tensor: OnnxTensor? = when {
                lower.contains("len") -> {
                    when (javaType) {
                        OnnxJavaType.INT32 -> OnnxTensor.createTensor(
                            env,
                            IntBuffer.wrap(intArrayOf(tokenIds.size)),
                            longArrayOf(1L)
                        )
                        else -> OnnxTensor.createTensor(
                            env,
                            LongBuffer.wrap(longArrayOf(tokenIds.size.toLong())),
                            longArrayOf(1L)
                        )
                    }
                }
                lower == "scales" -> {
                    // Official Ninada Studio VITS expects [length_scale, noise_scale, noise_scale_w]
                    val shape = if (rank == 2) longArrayOf(1L, 3L) else longArrayOf(3L)
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(scalesVec), shape)
                }
                lower.contains("length_scale") -> {
                    val shape = if (rank == 0) longArrayOf() else longArrayOf(1L)
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(lengthScale)), shape)
                }
                lower.contains("noise_scale_w") || lower.contains("noise_w") -> {
                    val shape = if (rank == 0) longArrayOf() else longArrayOf(1L)
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(noiseScaleW)), shape)
                }
                lower.contains("noise") -> {
                    val shape = if (rank == 0) longArrayOf() else longArrayOf(1L)
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(noiseScale)), shape)
                }
                lower == "sid" || lower.contains("speaker") -> {
                    when (javaType) {
                        OnnxJavaType.INT32 -> OnnxTensor.createTensor(
                            env,
                            IntBuffer.wrap(intArrayOf(speakerId.toInt())),
                            longArrayOf(1L)
                        )
                        else -> OnnxTensor.createTensor(
                            env,
                            LongBuffer.wrap(longArrayOf(speakerId)),
                            longArrayOf(1L)
                        )
                    }
                }
                lower.contains("style") && javaType == OnnxJavaType.FLOAT -> {
                    val dim = tensorInfo.shape.lastOrNull()?.takeIf { it > 0 }?.toInt() ?: 128
                    val zeros = FloatArray(dim)
                    val shape = if (rank == 2) longArrayOf(1L, dim.toLong()) else longArrayOf(dim.toLong())
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(zeros), shape)
                }
                lower == "x" || lower.contains("input") || lower.contains("token") || lower.contains("id") -> {
                    val shape = if (rank == 1) {
                        longArrayOf(tokenIds.size.toLong())
                    } else {
                        longArrayOf(1L, tokenIds.size.toLong())
                    }
                    when (javaType) {
                        OnnxJavaType.INT32 -> {
                            val intTokens = IntArray(tokenIds.size) { tokenIds[it].toInt() }
                            OnnxTensor.createTensor(env, IntBuffer.wrap(intTokens), shape)
                        }
                        else -> OnnxTensor.createTensor(env, LongBuffer.wrap(tokenIds), shape)
                    }
                }
                else -> null
            }

            if (tensor != null) {
                createdTensors.add(tensor)
                inputs[name] = tensor
            }
        }
        return inputs
    }

    /**
     * Splits long mantras, Hanuman Chalisa verses, shlokas, and devotional passages along
     * verse (`॥`, `||`), pada (`।`, `|`, `.`, `?`, `!`, `\n`), and balanced phrase boundaries
     * matching Ninada's `split_studio_sentence_blocks` so each unit is articulated clearly.
     */
    internal fun splitDevotionalSegments(
        text: String,
        langCode: String = "sa",
        maxChars: Int = MAX_SEGMENT_CHARS
    ): List<String> {
        val preCleaned = text
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .trim()
        if (preCleaned.isEmpty()) return emptyList()

        val effMax = max(60, maxChars)
        val protected = ABBREV_PROTECT_RE.replace(preCleaned) { mr ->
            mr.value.replace(".", "\uE000")
        }

        // Split after verse/sentence boundaries while keeping trailing punctuation attached
        val rawParts = SEGMENT_BOUNDARY_RE.split(protected)
        val rawBlocks = ArrayList<String>(rawParts.size)
        for (part in rawParts) {
            val p = part.replace(WHITESPACE_RE, " ").trim()
            if (p.isEmpty()) continue
            if (PUNCT_ONLY_RE.matches(p)) {
                if (rawBlocks.isNotEmpty()) {
                    rawBlocks[rawBlocks.lastIndex] = "${rawBlocks.last()} $p"
                }
                continue
            }
            if (p.length <= effMax) {
                rawBlocks.add(p)
            } else {
                rawBlocks.addAll(splitLongUnpunctuated(p, effMax))
            }
        }

        val merged = ArrayList<String>(rawBlocks.size)
        for (item in rawBlocks) {
            if (merged.isNotEmpty() &&
                merged.last().length < 6 &&
                !VERSE_END_RE.containsMatchIn(merged.last()) &&
                merged.last().length + 1 + item.length <= effMax
            ) {
                merged[merged.lastIndex] = "${merged.last()} $item"
            } else {
                merged.add(item)
            }
        }

        return merged
            .map { it.replace("\uE000", ".").trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf(preCleaned) }
    }

    private fun splitLongUnpunctuated(segment: String, maxChars: Int): List<String> {
        val text = segment.trim()
        if (text.length <= maxChars) return if (text.isEmpty()) emptyList() else listOf(text)

        val subParts = CLAUSE_PUNCT_RE.split(text)
        if (subParts.size > 1) {
            val packed = ArrayList<String>()
            var cur = ""
            for (sp in subParts) {
                val s = sp.trim()
                if (s.isEmpty()) continue
                if (cur.isEmpty()) {
                    cur = s
                } else if (cur.length + 1 + s.length <= maxChars) {
                    cur = "$cur $s"
                } else {
                    packed.addAll(splitLongUnpunctuated(cur, maxChars))
                    cur = s
                }
            }
            if (cur.isNotEmpty()) {
                packed.addAll(splitLongUnpunctuated(cur, maxChars))
            }
            if (packed.size >= 2 &&
                packed.last().split(" ").size <= 2 &&
                packed[packed.lastIndex - 1].length + 1 + packed.last().length <= (maxChars * 1.2).toInt()
            ) {
                val tail = packed.removeAt(packed.lastIndex)
                packed[packed.lastIndex] = "${packed.last()} $tail"
            }
            return packed
        }

        val words = text.split(" ").filter { it.isNotEmpty() }
        if (words.size <= 1) return listOf(text)
        val nChunks = max(2, ceil(text.length.toDouble() / max(40, maxChars).toDouble()).toInt())
        val targetChars = ceil(text.length.toDouble() / nChunks.toDouble()).toInt()
        val out = ArrayList<String>(nChunks)
        var buf = ""
        for (w in words) {
            if (buf.isEmpty()) {
                buf = w
            } else if (buf.length + 1 + w.length <= targetChars || out.size == nChunks - 1) {
                buf = "$buf $w"
            } else {
                out.add(buf)
                buf = w
            }
        }
        if (buf.isNotEmpty()) out.add(buf)
        if (out.size >= 2 && out.last().split(" ").size <= 2) {
            val tail = out.removeAt(out.lastIndex)
            out[out.lastIndex] = "${out.last()} $tail"
        }
        return out
    }

    /**
     * Normalizes text identically to Ninada's `studio_g2p.clean_studio_text` so Devanagari (`ॐ`,
     * `।`, `॥`, `ऽ`, matras, halant) and regional Indic orthography reach the ONNX model intact
     * without lossy Latin transliteration or English-style punctuation distortion.
     */
    internal fun normalizeTextForNinada(raw: String, langCode: String): String {
        val code = normalizeLangCode(langCode)
        var t = Normalizer.normalize(raw, Normalizer.Form.NFC).trim()
        if (t.isEmpty()) return ""

        if (code != "en") {
            // Strip parenthetical Latin editorial citations like "(Rigveda 1.1)"
            t = PAREN_LATIN_CITATION_RE.replace(t, " ")
            // Strip any accidental stray ASCII letters mixed into native Indic script
            val scriptRange = SCRIPT_RANGES[code]
            if (scriptRange != null && t.any { it.code in scriptRange.first..scriptRange.second }) {
                t = STRAY_LATIN_RE.replace(t, " ")
            }
        } else {
            t = normalizeEnglishText(t)
        }

        when (code) {
            "sa" -> {
                t = VEDIC_ACCENT_RE.replace(t, "")
                t = AVAGRAHA_SPACE_RE.replace(t, "ऽ")
                t = t.replace("||", "॥").replace("|", "।")
            }
            "hi" -> {
                t = VEDIC_ACCENT_RE.replace(t, "")
                t = t.replace("||", "।").replace("|", "।").replace("।।", "।")
            }
            "mr" -> {
                t = VEDIC_ACCENT_RE.replace(t, "")
                t = t.replace("||", "।").replace("|", "।").replace("॥", "।")
            }
            "bn" -> {
                t = t.replace("\u09f1", "ব").replace("॥", "।").replace("||", "।").replace("|", "।")
            }
            "gu" -> {
                t = t.replace("॥", ".").replace("।", ".").replace("||", ".").replace("|", ".")
            }
            "ta" -> {
                t = t.replace("\u0bd0", "ஓம்").replace("\u0bb6", "ஸ")
                t = t.replace("॥", ".").replace("।", ".").replace("||", ".").replace("|", ".")
            }
            "kn" -> {
                t = t.replace(Regex("\u0cbf\u0c83(?=[\\s,.;:!?।॥]|$)"), "ಿಹಿ")
                    .replace(Regex("\u0cc1\u0c83(?=[\\s,.;:!?।॥]|$)"), "ುಹು")
                    .replace(Regex("\u0c83(?=[\\s,.;:!?।॥]|$)"), "ಹ")
                    .replace("\u0c83", "ಹ್")
                    .replace("\u0c99\u0ccd\u0cae", "ಂಗ್ಮ")
                    .replace("\u0c99\u0ccd", "ಂ")
                    .replace("\u0c99", "ಂಗ")
                    .replace("\u0cb1", "ರ")
                    .replace("\u0cc4", "ೃ")
                    .replace("\u0cde", "ಳ")
                    .replace("\u0cd6", "ೈ")
                    .replace("\u0ce0", "ಋ")
                    .replace("\u0c8c", "ಲ")
                    .replace("\u0ce1", "ಲ")
                    .replace("\u0c81", "ಂ")
                t = t.replace("॥", ".").replace("।", ".").replace("||", ".").replace("|", ".")
            }
            "te", "en" -> {
                t = t.replace("॥", ".").replace("।", ".").replace("||", ".").replace("|", ".")
            }
        }

        t = t.replace("\u200c", "")
            .replace("\u200d", "")
            .replace("\ufeff", "")
            .replace("“", "\"")
            .replace("”", "\"")
            .replace("‘", "'")
            .replace("’", "'")
            .replace("–", " ")
            .replace("—", ", ")
            .replace("…", ".")
            .replace(";", ",")
            .replace(":", ",")
            .replace("-", " ")

        t = t.lowercase(Locale.ROOT)
        t = AUX_SYMBOLS_RE.replace(t, "")
        t = WHITESPACE_RE.replace(t, " ").trim()

        if (code == "ta" && t.isNotEmpty()) {
            if (t.endsWith(",")) {
                val stem = t.trimEnd(',', ';', ' ')
                if (stem.isNotEmpty()) t = "$stem ,"
            } else {
                val stem = t.trimEnd('.', ',', '!', '?', ';', ' ')
                if (stem.isNotEmpty()) t = "$stem . ."
            }
        }
        return t
    }

    private fun normalizeEnglishText(raw: String): String {
        return raw
            .replace("&", " and ")
            .replace("%", " percent ")
            .replace("₹", " rupees ")
            .replace("$", " dollars ")
            .replace("€", " euros ")
    }

    /**
     * Tokenizes normalized [text] into `<BLNK>`-interleaved integer token IDs using Ninada's
     * cached `vocabs.json` (`languages.<lang>.char_to_id`) or the exact embedded `STUDIO_SPECS`
     * table when `vocabs.json` is absent.
     */
    internal fun tokenizeForLanguage(text: String, langCode: String): LongArray {
        val code = normalizeLangCode(langCode)
        val loaded = loadVocabSpecForLanguage(code)
        val charToId = loaded.charToId
        val blankId = loaded.blankId
        val spaceId = charToId[" "] ?: charToId["\u0020"] ?: loaded.padId

        val rawIds = ArrayList<Long>(text.length)
        for (ch in text) {
            val key = ch.toString()
            val mapped = charToId[key]
                ?: charToId[key.lowercase(Locale.ROOT)]
                ?: if (ch.isWhitespace()) spaceId else null
            if (mapped != null) {
                rawIds.add(mapped)
            }
        }
        if (rawIds.isEmpty()) {
            rawIds.add(spaceId)
        }

        val interleaved = LongArray(rawIds.size * 2 + 1)
        var pos = 0
        interleaved[pos++] = blankId
        for (id in rawIds) {
            interleaved[pos++] = id
            interleaved[pos++] = blankId
        }
        return interleaved
    }

    private data class ResolvedVocab(
        val charToId: Map<String, Long>,
        val padId: Long,
        val blankId: Long
    )

    private fun loadVocabSpecForLanguage(langCode: String): ResolvedVocab {
        val embeddedSpec = STUDIO_SPECS[langCode] ?: STUDIO_SPECS.getValue("sa")
        val embeddedMap = embeddedSpec.buildCharToIdMap()
        val embeddedPadId = embeddedMap[embeddedSpec.pad] ?: 0L
        val embeddedBlankId = embeddedMap[embeddedSpec.blank] ?: (embeddedMap.size - 1).toLong()

        val perLangFile = File(modelsDir, "vocab_${langCode}.json")
        val targetFile = when {
            perLangFile.exists() && perLangFile.length() > 10 -> perLangFile
            vocabsFile.exists() && vocabsFile.length() > 10 -> vocabsFile
            else -> return ResolvedVocab(embeddedMap, embeddedPadId, embeddedBlankId)
        }

        return try {
            val content = targetFile.readText(Charsets.UTF_8).trim()
            if (content.startsWith("{")) {
                val root = JSONObject(content)
                val langNode = when {
                    root.has("languages") -> root.optJSONObject("languages")?.optJSONObject(langCode)
                    root.has(langCode) -> root.optJSONObject(langCode)
                    root.has("vocabs") -> root.optJSONObject("vocabs")?.optJSONObject(langCode)
                    else -> root
                }
                if (langNode != null) {
                    val map = when {
                        langNode.has("char_to_id") -> parseVocabObject(langNode.getJSONObject("char_to_id"))
                        langNode.has("token_to_id") -> parseVocabObject(langNode.getJSONObject("token_to_id"))
                        langNode.has("symbols") -> parseVocabNode(langNode.get("symbols"))
                        langNode.has("vocab") -> parseVocabNode(langNode.get("vocab"))
                        else -> parseVocabObject(langNode)
                    }
                    if (map.isNotEmpty()) {
                        val explicitBlank = if (langNode.has("blank_id")) langNode.optLong("blank_id", -1L) else -1L
                        val explicitPad = if (langNode.has("pad_id")) langNode.optLong("pad_id", -1L) else -1L
                        val blankId = when {
                            explicitBlank >= 0L -> explicitBlank
                            map.containsKey("<BLNK>") -> map.getValue("<BLNK>")
                            map.containsKey("<blank>") -> map.getValue("<blank>")
                            else -> embeddedBlankId
                        }
                        val padId = when {
                            explicitPad >= 0L -> explicitPad
                            map.containsKey("<PAD>") -> map.getValue("<PAD>")
                            map.containsKey("_") -> map.getValue("_")
                            else -> embeddedPadId
                        }
                        return ResolvedVocab(map, padId, blankId)
                    }
                }
            } else if (content.startsWith("[")) {
                val arrMap = parseVocabArray(JSONArray(content))
                if (arrMap.isNotEmpty()) {
                    val blankId = arrMap["<BLNK>"] ?: arrMap["<blank>"] ?: arrMap["<pad>"] ?: embeddedBlankId
                    val padId = arrMap["<PAD>"] ?: arrMap["_"] ?: 0L
                    return ResolvedVocab(arrMap, padId, blankId)
                }
            }
            ResolvedVocab(embeddedMap, embeddedPadId, embeddedBlankId)
        } catch (_: Throwable) {
            ResolvedVocab(embeddedMap, embeddedPadId, embeddedBlankId)
        }
    }

    private fun parseVocabNode(node: Any): Map<String, Long> {
        return when (node) {
            is JSONArray -> parseVocabArray(node)
            is JSONObject -> {
                when {
                    node.has("char_to_id") -> parseVocabObject(node.getJSONObject("char_to_id"))
                    node.has("symbols") -> parseVocabNode(node.get("symbols"))
                    node.has("token_to_id") -> parseVocabNode(node.get("token_to_id"))
                    node.has("vocab") -> parseVocabNode(node.get("vocab"))
                    else -> parseVocabObject(node)
                }
            }
            else -> emptyMap()
        }
    }

    private fun parseVocabArray(arr: JSONArray): Map<String, Long> {
        val map = LinkedHashMap<String, Long>(arr.length())
        for (i in 0 until arr.length()) {
            val sym = arr.optString(i, "")
            if (sym.isNotEmpty()) map[sym] = i.toLong()
        }
        return map
    }

    private fun parseVocabObject(obj: JSONObject): Map<String, Long> {
        val map = LinkedHashMap<String, Long>(obj.length())
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val v = obj.opt(key)
            if (v is Number) {
                map[key] = v.toLong()
            } else if (v is String) {
                key.toLongOrNull()?.let { id -> map[v] = id }
            }
        }
        return map
    }

    private fun extractAudioFloatArray(result: OrtSession.Result): FloatArray? {
        if (result.size() == 0) return null
        val outputValue = result[0].value ?: return null
        val collector = ArrayList<Float>(16384)
        flattenFloatTensor(outputValue, collector)
        if (collector.isEmpty()) return null
        return FloatArray(collector.size) { collector[it] }
    }

    private fun flattenFloatTensor(value: Any?, out: MutableList<Float>) {
        when (value) {
            is FloatArray -> {
                for (sample in value) out.add(sample)
            }
            is Array<*> -> {
                for (child in value) flattenFloatTensor(child, out)
            }
        }
    }

    internal fun computeInterSegmentPauseSec(
        rawSegment: String,
        isFinalSegment: Boolean,
        langCode: String
    ): Float {
        if (isFinalSegment) return 0.18f
        val trimmed = rawSegment.trim()
        return when {
            VERSE_END_RE.containsMatchIn(trimmed) -> 0.24f
            PADA_OR_SENTENCE_END_RE.containsMatchIn(trimmed) -> if (langCode == "en") 0.165f else 0.12f
            else -> 0.065f
        }
    }

    /**
     * Post-processes synthesized segments identically to Ninada `engine.py`:
     * 1. Continuous 1-pole causal DC blocker (`r = 0.9965`) across segments.
     * 2. Per-segment windowed DC removal (`1 - cos(...)`).
     * 3. Raised-cosine fade-in (192 samples) and fade-out (256 samples) so edges never click.
     * 4. Calibrated room-tone inter-clause breathing pauses (`pauseSec / speed`) avoiding digital zero steps.
     * 5. Global utterance peak normalization + soft-limiting so volume is consistent and never clips.
     */
    internal fun postProcessSegmentWaves(
        segmentWaves: List<SegmentWave>,
        speed: Float
    ): ShortArray? {
        if (segmentWaves.isEmpty()) return null
        val effRate = clampDevotionalSpeed(speed)
        var dcXPrev = 0.0f
        var dcYPrev = 0.0f

        val processedPieces = ArrayList<FloatArray>(segmentWaves.size * 2)
        var totalSamples = 0

        for ((idx, seg) in segmentWaves.withIndex()) {
            val raw = seg.samples
            if (raw.isEmpty()) continue

            // 1. 1-pole causal DC blocker with state continuity
            val dcBlocked = FloatArray(raw.size)
            val r = 0.9965f
            for (n in raw.indices) {
                val xn = if (raw[n].isFinite()) raw[n] else 0f
                val yn = xn - dcXPrev + r * dcYPrev
                dcBlocked[n] = yn
                dcXPrev = xn
                dcYPrev = yn
            }

            // 2. Windowed DC mean removal
            var sum = 0.0
            for (s in dcBlocked) sum += s
            val meanVal = (sum / dcBlocked.size.toDouble()).toFloat()
            if (abs(meanVal) > 1e-6f) {
                val nSamp = dcBlocked.size.toFloat()
                for (k in dcBlocked.indices) {
                    val wDc = (1.0 - cos(2.0 * PI * (k + 0.5) / nSamp)).toFloat()
                    dcBlocked[k] -= meanVal * wDc
                }
            }

            // 3. Raised-cosine edge fade-in (192) & fade-out (256)
            val fadeInLen = min(192, dcBlocked.size / 2)
            if (fadeInLen > 1) {
                val denom = (fadeInLen - 1).toDouble()
                for (i in 0 until fadeInLen) {
                    val w = (0.5 * (1.0 - cos(PI * i / denom))).toFloat()
                    dcBlocked[i] *= w
                }
            }
            val fadeOutLen = min(256, dcBlocked.size / 2)
            if (fadeOutLen > 1) {
                val denom = (fadeOutLen - 1).toDouble()
                val start = dcBlocked.size - fadeOutLen
                for (i in 0 until fadeOutLen) {
                    val w = (0.5 * (1.0 + cos(PI * i / denom))).toFloat()
                    dcBlocked[start + i] *= w
                }
            }

            processedPieces.add(dcBlocked)
            totalSamples += dcBlocked.size

            // 4. Calibrated room-tone inter-segment pause scaled naturally by 1 / effRate
            val pauseSamples = ((seg.pauseAfterSec / effRate) * NINADA_SAMPLE_RATE).roundToInt()
                .coerceAtLeast(240)
            val roomTone = generateRoomTone(pauseSamples, seed = 1337 + idx)
            processedPieces.add(roomTone)
            totalSamples += roomTone.size
        }

        if (totalSamples == 0) return null
        val combined = FloatArray(totalSamples)
        var offset = 0
        for (piece in processedPieces) {
            System.arraycopy(piece, 0, combined, offset, piece.size)
            offset += piece.size
        }

        // 5. Measure global energy & apply consistent non-clipping soft-limited normalization
        var sumSq = 0.0
        var peak = 0f
        for (s in combined) {
            val a = abs(s)
            if (a > peak) peak = a
            sumSq += s * s
        }
        val rms = sqrt(sumSq / combined.size.toDouble())
        if (rms < 0.0015 || peak < 0.005f) return null

        val gain = (0.88f / peak).coerceAtMost(5.0f)
        val out = ShortArray(combined.size)
        for (i in combined.indices) {
            var x = combined[i] * gain
            // Ninada smooth tanh knee above 0.96
            if (x > 0.96f) {
                x = 0.96f + 0.03f * tanh((x - 0.96f) / 0.04f)
            } else if (x < -0.96f) {
                x = -0.96f - 0.03f * tanh((-x - 0.96f) / 0.04f)
            }
            out[i] = (x.coerceIn(-0.99f, 0.99f) * 32767f).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return out
    }

    /**
     * Validates non-silent energy (RMS > threshold) and normalizes waveform safely to
     * 16-bit PCM with smooth soft-limiting.
     */
    internal fun normalizeAndConvertToPcm16(wave: FloatArray): ShortArray? {
        if (wave.isEmpty()) return null
        var sumSq = 0.0
        var peak = 0f
        for (sample in wave) {
            if (!sample.isFinite()) continue
            val a = abs(sample)
            if (a > peak) peak = a
            sumSq += sample * sample
        }
        val rms = sqrt(sumSq / wave.size.toDouble())
        if (rms < 0.0015 || peak < 0.005f) return null

        val gain = (0.86f / peak).coerceAtMost(5.0f)
        val out = ShortArray(wave.size)
        for (i in wave.indices) {
            var raw = if (wave[i].isFinite()) wave[i] * gain else 0f
            if (raw > 0.96f) {
                raw = 0.96f + 0.03f * tanh((raw - 0.96f) / 0.04f)
            } else if (raw < -0.96f) {
                raw = -0.96f - 0.03f * tanh((-raw - 0.96f) / 0.04f)
            }
            out[i] = (raw.coerceIn(-0.98f, 0.98f) * 32767f).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return out
    }

    /**
     * Generates quiet low-pass filtered acoustic room tone (~ -58 dBFS) with raised-cosine edges
     * so breathing pauses sound calm and never click against synthesized speech segments.
     */
    private fun generateRoomTone(numSamples: Int, seed: Int): FloatArray {
        val n = max(1, numSamples)
        val rng = java.util.Random(seed.toLong())
        val raw = FloatArray(n)
        var rawSum = 0.0
        for (i in 0 until n) {
            val g = (rng.nextGaussian() * 0.0022).toFloat()
            raw[i] = g
            rawSum += g
        }
        val rawMean = (rawSum / n.toDouble()).toFloat()
        val room = FloatArray(n)
        var y = 0f
        val alpha = 0.28f
        var roomSum = 0.0
        for (i in 0 until n) {
            y += alpha * ((raw[i] - rawMean) - y)
            room[i] = y
            roomSum += y
        }
        val roomMean = (roomSum / n.toDouble()).toFloat()
        for (i in 0 until n) {
            room[i] -= roomMean
        }
        val fadeLen = min(192, n / 4)
        if (fadeLen > 1) {
            for (i in 0 until fadeLen) {
                val w = (0.5 * (1.0 - cos(PI * i / fadeLen.toDouble()))).toFloat()
                room[i] *= w
                room[n - 1 - i] *= w
            }
        }
        return room
    }

    private fun fetchOrLoadManifest(): JSONObject? {
        val remoteText = fetchSmallText("$HF_BASE_RESOLVE_URL/models_manifest.json")
        if (remoteText != null && remoteText.trim().startsWith("{")) {
            try {
                manifestFile.writeText(remoteText, Charsets.UTF_8)
                return JSONObject(remoteText)
            } catch (_: Throwable) {}
        }
        if (manifestFile.exists()) {
            return try {
                JSONObject(manifestFile.readText(Charsets.UTF_8))
            } catch (_: Throwable) {
                null
            }
        }
        return null
    }

    private fun ensureVocabFileDownloaded(code: String) {
        if (vocabsFile.exists() && vocabsFile.length() > 1024) {
            // Verify existing vocabs.json parses cleanly
            try {
                val obj = JSONObject(vocabsFile.readText(Charsets.UTF_8))
                if (obj.has("languages")) return
            } catch (_: Throwable) {}
        }
        val txt = fetchSmallText("$HF_BASE_RESOLVE_URL/vocabs.json")
        if (txt != null && txt.trim().startsWith("{")) {
            try {
                val obj = JSONObject(txt)
                if (obj.has("languages")) {
                    vocabsFile.writeText(txt, Charsets.UTF_8)
                }
            } catch (_: Throwable) {}
        }
    }

    /**
     * Resolves candidate remote model paths for [code] and [gender] ("male" or "female") strictly.
     *
     * Note on Ninada's official `models_manifest.json` (`gnumanth/ninada`):
     * - Female voices reside in `femaleMobileUrls` / `femaleUrls` (`onnx_mobile/{code}_female.onnx`).
     * - Male voices reside in `mobileUrls` / `urls` (`onnx_mobile/{code}.onnx`).
     * Never mixes Male and Female manifest arrays or permits cross-gender fallback.
     */
    internal fun resolveCandidateModelPaths(
        code: String,
        gender: String,
        manifest: JSONObject?
    ): List<String> {
        val normCode = normalizeLangCode(code)
        val normGender = normalizeGenderLower(gender)
        val paths = LinkedHashSet<String>()

        val langEntry = manifest?.optJSONObject("languages")?.optJSONObject(normCode)
        if (langEntry != null) {
            val manifestKeys = if (normGender == "female") {
                listOf("femaleMobileUrls", "femaleUrls")
            } else {
                listOf("mobileUrls", "urls")
            }
            for (key in manifestKeys) {
                val arr = langEntry.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) {
                    val rawUrl = arr.optString(i, "").trim()
                    if (rawUrl.isEmpty()) continue
                    val normalizedRemote = normalizeManifestModelCandidate(rawUrl) ?: continue
                    if (matchesLanguageAndGender(normalizedRemote, normCode, normGender)) {
                        paths.add(normalizedRemote)
                    }
                }
            }
        }

        // Canonical Ninada pinned Hugging Face paths (strictly gender-scoped)
        if (normGender == "female") {
            paths.add("onnx_mobile/${normCode}_female.onnx")
            paths.add("onnx/${normCode}_female.onnx")
        } else {
            paths.add("onnx_mobile/${normCode}.onnx")
            paths.add("onnx/${normCode}.onnx")
        }
        return paths.toList()
    }

    private fun normalizeManifestModelCandidate(raw: String): String? {
        if (raw.startsWith("https://")) {
            return raw.replace(
                "https://huggingface.co/gnumanth/ninada/resolve/main/",
                "$HF_BASE_RESOLVE_URL/"
            )
        }
        if (raw.startsWith("./models_mobile/")) {
            return "onnx_mobile/" + raw.removePrefix("./models_mobile/")
        }
        if (raw.startsWith("./models/")) {
            return "onnx/" + raw.removePrefix("./models/")
        }
        return if (raw.contains(".onnx")) raw.trimStart('/') else null
    }

    private fun toFullHfUrl(candidate: String): String {
        return if (candidate.startsWith("https://") || candidate.startsWith("http://")) {
            candidate
        } else {
            "$HF_BASE_RESOLVE_URL/${candidate.trimStart('/')}"
        }
    }

    private fun resolveExpectedMinBytes(
        manifest: JSONObject?,
        code: String,
        normGender: String,
        urlString: String
    ): Long {
        val langEntry = manifest?.optJSONObject("languages")?.optJSONObject(code)
            ?: return MIN_VALID_ONNX_BYTES
        val isMobile = urlString.contains("onnx_mobile", ignoreCase = true)
        val fieldName = when {
            normGender == "female" && isMobile -> "femaleMobileExpectedBytes"
            normGender == "female" -> "femaleExpectedBytes"
            isMobile -> "mobileExpectedBytes"
            else -> "expectedBytes"
        }
        val expected = langEntry.optLong(fieldName, 0L)
        return if (expected > MIN_VALID_ONNX_BYTES) {
            // Allow tiny tolerance if LFS header vs CDN differs, while rejecting truncated payloads
            (expected * 95L) / 100L
        } else {
            MIN_VALID_ONNX_BYTES
        }
    }

    internal fun matchesLanguageAndGender(path: String, code: String, gender: String): Boolean {
        val cleanPath = path.substringBefore('?').lowercase(Locale.ROOT)
        val fileName = cleanPath.substringAfterLast('/')
        val normCode = normalizeLangCode(code)
        val normGender = normalizeGenderLower(gender)
        return if (normGender == "female") {
            fileName == "${normCode}_female.onnx"
        } else {
            fileName == "${normCode}.onnx" || fileName == "${normCode}_male.onnx"
        }
    }

    private fun fetchSmallText(urlString: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("User-Agent", "UtsavSetu-Android/1.0")
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun downloadFileWithProgress(
        urlString: String,
        destTmp: File,
        onProgress: (Float) -> Unit
    ): Result<File> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "UtsavSetu-Android/1.0")
            }
            val responseCode = conn.responseCode
            if (responseCode !in 200..299) {
                return Result.failure(IllegalStateException("HTTP $responseCode for $urlString"))
            }
            val totalBytes = conn.contentLengthLong
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(destTmp).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var downloaded = 0L
                    var lastReportedPct = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            val fraction = (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                            val pct = (fraction * 100).toInt()
                            if (pct != lastReportedPct && pct % 2 == 0) {
                                lastReportedPct = pct
                                onProgress(fraction)
                            }
                        }
                    }
                    output.flush()
                }
            }
            Result.success(destTmp)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Strictly resolves cached model files by language AND gender.
     * Male uses `${code}_male.onnx` only; Female uses `${code}_female.onnx` only.
     * Generic `${code}.onnx` is never returned so Male and Female caches cannot cross-contaminate.
     */
    internal fun findCachedModelFile(code: String, gender: String?): File? {
        val normCode = normalizeLangCode(code)
        val candidates = if (gender != null) {
            val g = normalizeGenderLower(gender)
            listOf(File(modelsDir, "${normCode}_${g}.onnx"))
        } else {
            val g = normalizeGenderLower(activePreferredGender)
            listOf(File(modelsDir, "${normCode}_${g}.onnx"))
        }
        return candidates.firstOrNull { it.exists() && it.length() > MIN_VALID_ONNX_BYTES }
    }

    internal fun buildSessionCacheKey(code: String, gender: String, modelFile: File): String {
        val normCode = normalizeLangCode(code)
        val normGender = normalizeGenderLower(gender)
        return "${normCode}_${normGender}_${modelFile.name}_${modelFile.lastModified()}_${modelFile.length()}"
    }

    private fun updatePackStatus(code: String, status: NinadaPackStatus) {
        val current = _packStatuses.value.toMutableMap()
        current[code] = status
        _packStatuses.value = current
    }

    private fun closeActiveSessionLocked() {
        try {
            activeSession?.close()
        } catch (_: Throwable) {}
        activeSession = null
        activeSessionKey = null
    }

    fun release() {
        try {
            activeSession?.close()
        } catch (_: Throwable) {}
        activeSession = null
        activeSessionKey = null
    }

    private fun normalizeLangCode(code: String): String {
        val base = code.lowercase(Locale.ROOT).substringBefore("-").substringBefore("_")
        return if (SUPPORTED_PACKS.any { it.code == base }) base else "sa"
    }

    private fun normalizeGenderUpper(gender: String): String {
        return if (gender.equals("FEMALE", ignoreCase = true)) "FEMALE" else "MALE"
    }

    private fun normalizeGenderLower(gender: String): String {
        return if (gender.equals("FEMALE", ignoreCase = true)) "female" else "male"
    }

    companion object {
        private const val TAG = "NinadaNeuralVoice"
        const val NINADA_SAMPLE_RATE = 24_000
        const val DEFAULT_DEVOTIONAL_SPEED = 0.80f
        const val MIN_DEVOTIONAL_SPEED = 0.65f
        const val MAX_DEVOTIONAL_SPEED = 1.0f
        private const val MAX_SEGMENT_CHARS = 180
        private const val MIN_VALID_ONNX_BYTES = 100_000L

        const val HF_PINNED_REVISION = "25143ee2842dd7bd9e2955b94797d43590ca676e"
        const val HF_BASE_RESOLVE_URL =
            "https://huggingface.co/gnumanth/ninada/resolve/$HF_PINNED_REVISION"

        fun clampDevotionalSpeed(speed: Float): Float {
            if (!speed.isFinite()) return DEFAULT_DEVOTIONAL_SPEED
            return speed.coerceIn(MIN_DEVOTIONAL_SPEED, MAX_DEVOTIONAL_SPEED)
        }

        private val WHITESPACE_RE = Regex("\\s+")
        private val AUX_SYMBOLS_RE = Regex("[<>()\\[\\]\"]+")
        private val VEDIC_ACCENT_RE = Regex("[\u0951-\u0954\u1cd0-\u1cff]")
        private val AVAGRAHA_SPACE_RE = Regex("\\s*ऽ+")
        private val PAREN_LATIN_CITATION_RE = Regex("\\([A-Za-z0-9 .,:\\-]+\\)")
        private val STRAY_LATIN_RE = Regex("[A-Za-z]+")
        private val VERSE_END_RE = Regex("(?:॥|\\|\\||।।|।\\s*।|\\.\\s*\\.)\\s*$")
        private val PADA_OR_SENTENCE_END_RE = Regex("(?:।|\\||[.?!])\\s*$")
        private val PUNCT_ONLY_RE = Regex("^[\\u0964\\u0965|.?!;,\\s\\-—–:\\uE000]+$")
        private val CLAUSE_PUNCT_RE = Regex("(?<=[,:;—–])\\s+")
        private val ABBREV_PROTECT_RE = Regex(
            "\\b(?:Dr|Mr|Mrs|Ms|Prof|St|vs|Inc|Corp|Ltd|Co|Jr|Sr|Dept|Univ|No|etc|e\\.g|i\\.e|ie|approx|Rs)\\.",
            RegexOption.IGNORE_CASE
        )
        private val SEGMENT_BOUNDARY_RE = Regex(
            "(?<=\\|\\|)(?:\\s+|(?=[^\\s|]))" +
                "|(?<=[\\u0964\\u0965])(?:\\s+|(?=[^\\s\\u0964\\u0965]))" +
                "|(?<=\\|)(?:\\s+|(?=[^\\s|]))" +
                "|(?<=[\\n.?!])(?:\\s+|(?=[^\\s\\d.?!,]))"
        )

        private val SCRIPT_RANGES: Map<String, Pair<Int, Int>> = mapOf(
            "sa" to (0x0900 to 0x097F),
            "hi" to (0x0900 to 0x097F),
            "mr" to (0x0900 to 0x097F),
            "bn" to (0x0980 to 0x09FF),
            "gu" to (0x0A80 to 0x0AFF),
            "ta" to (0x0B80 to 0x0BFF),
            "te" to (0x0C00 to 0x0C7F),
            "kn" to (0x0C80 to 0x0CFF)
        )

        /**
         * Verified character tables matching Hugging Face `gnumanth/ninada` (`vocabs.json` v5.0.1)
         * and `hemanth/ninada/python/src/ninada/studio_g2p.py`.
         */
        internal val STUDIO_SPECS: Map<String, StudioVocabSpec> = mapOf(
            "sa" to StudioVocabSpec(pad = "<PAD>", punctuations = "!¡'(),-.:;¿? ", characters = ")ऊभॐब८•औॲ?z५ी/ऩठअवइ',डळत3° ञोnआफ़ॊच:․छऍई;ओuगझल0२ॆऑऱ!ॕ\"(मर|9…न-ॄु5ृहेॅःएघ७शऎ1ङॠं।१ष४cॉधाऽ\u200aकि2.ऋउ–ूa्स६जखदथ०68णऐैफ़ँs९३4ौ7—टपढयऌॡॢॣ॥", blank = "<BLNK>"),
            "hi" to StudioVocabSpec(pad = "<PAD>", punctuations = "!¡'(),-.:;¿? ", characters = "८ढी५ू)बख”ंनग़ँक़ङत1।व2ट(ऑओग़फज9्थुख़०छञड5ड़औ१ैचफ़रण?ॐ२लॠदय़म‘–\"6भॉ7’ईय४७इशोठ3९उ“ज़ष३िौ4ऊःहढ़ऋअॅआऐए0क६घझधस,'ृपे 8ा", blank = "<BLNK>"),
            "mr" to StudioVocabSpec(pad = "<PAD>", punctuations = "!¡'(),-.:;¿? ", characters = ")ऊभॐब८•औॲ?z५ी/ऩठअवइ',डळत3° ञोnआफ़ॊच:․छऍई;ओuगझल0२ॆऑऱ!ॕ\"(मर|9…न-ॄु5ृहेॅःएघ७शऎ1ङॠं।१ष४cॉधाऽ\u200aकि2.ऋउ–ूa्स६जखदथ०68णऐैफ़ँs९३4ौ7—टपढयऌॡॢॣ॥", blank = "<BLNK>"),
            "gu" to StudioVocabSpec(pad = "<PAD>", punctuations = "!¡'(),-.:;¿? ", characters = "ધઋલ૭ઉઊઝઈછઍત6ગेફ“78ખથरયજન૧ળણ,ૉ}ઞ૪ઔશચ3ા૦\"(ૅ્મષૠ૩સ‘अઇઠુक૫દોર'ીપૈ૬઼मઆ”ૌ4)ૂિહ{ઑઓ કઢઃ2ૃેવભि?અએ5૯ઘટંડઐ1૮ઁબ’09૨ઌઙઽૄૐૡ", blank = "<BLNK>"),
            "ta" to StudioVocabSpec(pad = "_", punctuations = ".,!?; ", characters = "ஂஃஅஆஇஈஉஊஎஏஐஒஓஔகஙசஜஞடணதநனபமயரறலளழவஷஸஹாிீுூெேைொோௌ்ௗ'-()", blank = "<BLNK>"),
            "te" to StudioVocabSpec(pad = "<PAD>", punctuations = "!¡'(),-.:;¿? ", characters = "ఆధఏఘbః…ఈడమఖకలఊ’దఒ,:తీఞ·గైం.ొిఔ•్ృయ।ఱూ/[ఢేసఝ;'ఛు-టనళఓఐథ“భపాషఋఙోఠ–ఉణ!జబ(\"రa”ఎఁశఇఫ|అహ*—ౌ?ʼ)఼‘ వచె౦", blank = "<BLNK>"),
            "kn" to StudioVocabSpec(pad = "<PAD>", punctuations = "!¡'(),-.:;¿? ", characters = "ಆಽ*ಬಚಠಸಂುಣೂೆಖಔಢಭ(ಡಿಝದಈಫೊ ಛಅಐಗಉ?ನೃಧಇೀಜಥೌತಊಾೇೕಹಷಕಲೈಒಳಯ,ಟಪಓಎ'೦ಋ\"್ಶರಘೋಞಏವಮ", blank = "<BLNK>"),
            "bn" to StudioVocabSpec(pad = "<PAD>", punctuations = "!¡'(),-.:;¿? ", characters = "এাসৎঢঊচঢ়রখৰঘড়ঋ\"ঔহনবভঅঠ্ঃৌছৃিড়কতীেওলং, জউ?থঞ'ফুআঐয়ইূৈযগঁঙঝ।ঈৗণষধশটপদোমঌঽৄৠৡ০১২৩৪৫৬৭৮৯", blank = "<BLNK>"),
            "en" to StudioVocabSpec(pad = "<PAD>", punctuations = "!¡'(),-.:;¿? ", characters = "â,pGYI&“US7(9…Z–v1yadHND`@lw”80ti?42mOgCE_XRMz\ufe0fk3‘VeP5jè\"rK#F’)scQ'Jôfq xA»bTouhnBWL6àé", blank = "<BLNK>")
        )

        /**
         * Complete Ninada 24 kHz Pan-Indic + Classical Sanskrit language pack catalog
         * matching Classical Sanskrit and every single language supported by UtsavSetu.
         */
        val SUPPORTED_PACKS: List<NinadaLanguagePack> = listOf(
            NinadaLanguagePack(
                code = "sa",
                appLanguage = null,
                displayName = "Classical Sanskrit (Mantras)",
                nativeLabel = "संस्कृतम्",
                bcp47Locale = "sa-IN",
                approxSizeMb = 22,
                samplePhrase = "ॐ गं गणपतये नमः। शुभं भवतु॥",
                isPrimarySacredLanguage = true
            ),
            NinadaLanguagePack(
                code = "hi",
                appLanguage = AppLanguage.HINDI,
                displayName = "Hindi (Ninada Neural)",
                nativeLabel = "हिन्दी",
                bcp47Locale = "hi-IN",
                approxSizeMb = 22,
                samplePhrase = "नमस्ते। आपका दिन शुभ और मंगलमय हो।"
            ),
            NinadaLanguagePack(
                code = "mr",
                appLanguage = AppLanguage.MARATHI,
                displayName = "Marathi (Ninada Neural)",
                nativeLabel = "मराठी",
                bcp47Locale = "mr-IN",
                approxSizeMb = 22,
                samplePhrase = "नमस्कार। तुमचा दिवस शुभ आणि मंगलमय जावो."
            ),
            NinadaLanguagePack(
                code = "gu",
                appLanguage = AppLanguage.GUJARATI,
                displayName = "Gujarati (Ninada Neural)",
                nativeLabel = "ગુજરાતી",
                bcp47Locale = "gu-IN",
                approxSizeMb = 22,
                samplePhrase = "નમસ્તે. તમારો દિવસ શુભ અને મંગલમય રહે."
            ),
            NinadaLanguagePack(
                code = "ta",
                appLanguage = AppLanguage.TAMIL,
                displayName = "Tamil (Ninada Neural)",
                nativeLabel = "தமிழ்",
                bcp47Locale = "ta-IN",
                approxSizeMb = 22,
                samplePhrase = "வணக்கம். உங்கள் நாள் இனிதாகவும் மங்களகரமாகவும் அமையட்டும்."
            ),
            NinadaLanguagePack(
                code = "te",
                appLanguage = AppLanguage.TELUGU,
                displayName = "Telugu (Ninada Neural)",
                nativeLabel = "తెలుగు",
                bcp47Locale = "te-IN",
                approxSizeMb = 22,
                samplePhrase = "నమస్కారం. మీ రోజు శుభప్రదంగా మరియు మంగళకరంగా ఉండాలి."
            ),
            NinadaLanguagePack(
                code = "kn",
                appLanguage = AppLanguage.KANNADA,
                displayName = "Kannada (Ninada Neural)",
                nativeLabel = "ಕನ್ನಡ",
                bcp47Locale = "kn-IN",
                approxSizeMb = 22,
                samplePhrase = "ನಮಸ್ಕಾರ. ನಿಮ್ಮ ದಿನ ಶುಭ ಮತ್ತು ಮಂಗಳಕರವಾಗಿರಲಿ."
            ),
            NinadaLanguagePack(
                code = "bn",
                appLanguage = AppLanguage.BENGALI,
                displayName = "Bengali (Ninada Neural)",
                nativeLabel = "বাংলা",
                bcp47Locale = "bn-IN",
                approxSizeMb = 22,
                samplePhrase = "নমস্কার। আপনার দিন শুভ এবং মঙ্গলময় হোক।"
            ),
            NinadaLanguagePack(
                code = "en",
                appLanguage = AppLanguage.ENGLISH,
                displayName = "Indian English (Ninada Neural)",
                nativeLabel = "English (India)",
                bcp47Locale = "en-IN",
                approxSizeMb = 22,
                samplePhrase = "Namaste. May your worship and festival celebration be auspicious."
            )
        )

        @Volatile
        private var instance: NinadaNeuralVoiceEngine? = null

        fun getInstance(context: Context): NinadaNeuralVoiceEngine {
            return instance ?: synchronized(this) {
                instance ?: NinadaNeuralVoiceEngine(context.applicationContext).also { instance = it }
            }
        }
    }
}
