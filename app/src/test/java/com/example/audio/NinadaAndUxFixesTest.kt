package com.example.audio

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.preferences.AppLanguage
import com.example.domain.FestivalPujaMantra
import com.example.platform.audio.MantraAudioEngine
import com.example.platform.audio.NinadaNeuralVoiceEngine
import com.example.platform.audio.NinadaPackStatus
import com.example.platform.audio.SegmentWave
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NinadaAndUxFixesTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun `ninada catalog covers Classical Sanskrit and all 8 UtsavSetu app languages`() {
        val packs = NinadaNeuralVoiceEngine.SUPPORTED_PACKS
        val codes = packs.map { it.code }.toSet()

        assertTrue("Must include Classical Sanskrit (sa)", "sa" in codes)
        for (lang in AppLanguage.values()) {
            assertTrue(
                "Ninada catalog must include language pack for ${lang.englishName} (${lang.code})",
                lang.code in codes
            )
            val pack = packs.first { it.code == lang.code }
            assertEquals(lang, pack.appLanguage)
            assertTrue("Sample phrase for ${lang.code} must be non-blank", pack.samplePhrase.isNotBlank())
        }
        assertEquals(9, packs.size)
    }

    @Test
    fun `ninada preserves native Devanagari and Om without transliteration across shlokas and Hanuman Chalisa`() {
        val ninada = NinadaNeuralVoiceEngine.getInstance(context)

        // Short Sanskrit shloka with Vedic accent marks, Om, double danda, and English citation
        val rawShloka = "ॐ गं गणपतये नमः\u0951 ॥ (Rigveda 1.1)"
        val normalizedSanskrit = ninada.normalizeTextForNinada(rawShloka, "sa")
        assertTrue("Must preserve native ॐ symbol for Ninada", normalizedSanskrit.contains("ॐ"))
        assertFalse("Must NOT rewrite ॐ into ओम् for Ninada", normalizedSanskrit.contains("ओम्"))
        assertTrue("Must preserve double danda ॥", normalizedSanskrit.contains("॥"))
        assertFalse("Must strip Vedic accent mark U+0951", normalizedSanskrit.contains("\u0951"))
        assertFalse("Must strip English editorial citation", normalizedSanskrit.contains("Rigveda"))

        val saTokens = ninada.tokenizeForLanguage(normalizedSanskrit, "sa")
        assertTrue("Sanskrit tokenization must produce non-empty token IDs", saTokens.size > 10)
        // Official studio_g2p places <BLNK> at index 143 for sa and interleaves every token
        assertEquals(143L, saTokens.first())
        assertEquals(143L, saTokens.last())
        assertEquals(1, saTokens.size % 2)
        for (i in saTokens.indices step 2) {
            assertEquals("Every even index must be Sanskrit <BLNK> (143)", 143L, saTokens[i])
        }

        // Hanuman Chalisa Doha + Chaupai must remain native Hindi/Awadhi Devanagari
        val hanumanChalisa = """
            श्रीगुरु चरन सरोज रज, निज मनु मुकुरु सुधारि।
            बरनउँ रघुबर बिमल जसु, जो दायकु फल चारि॥
            जय हनुमान ज्ञान गुन सागर। जय कपीस तिहुँ लोक उजागर॥
            रामदूत अतुलित बल धामा। अंजनि-पुत्र पवनसुत नामा॥
        """.trimIndent()
        val segments = ninada.splitDevotionalSegments(hanumanChalisa, "hi")
        assertEquals("Should segment into 6 padas across danda and double-danda boundaries", 6, segments.size)
        for (seg in segments) {
            val cleanedHi = ninada.normalizeTextForNinada(seg, "hi")
            assertTrue("Devanagari must remain intact", cleanedHi.any { it in '\u0900'..'\u097F' })
            assertFalse("Hindi text must never be transliterated to Latin", cleanedHi.any { it in 'a'..'z' })
            val hiTokens = ninada.tokenizeForLanguage(cleanedHi, "hi")
            assertEquals(119L, hiTokens.first())
            assertEquals(119L, hiTokens.last())
        }
    }

    @Test
    fun `ninada splits long Hindi sentences and multiple verse boundaries cleanly`() {
        val ninada = NinadaNeuralVoiceEngine.getInstance(context)

        val longHindiSentence =
            "प्रातःकाल स्नान करके स्वच्छ वस्त्र धारण करें, भगवान श्री गणेश और कुलदेवता का ध्यान करते हुए " +
                "धूप दीप नैवेद्य अर्पित करें, तथा पूरे परिवार के साथ मंगलमय आरती और शांति पाठ का श्रद्धापूर्वक उच्चारण करें " +
                "जिससे घर में सुख समृद्धि और सकारात्मक ऊर्जा का वास हो।"

        val longSegments = ninada.splitDevotionalSegments(longHindiSentence, "hi", maxChars = 120)
        assertTrue("Long sentence should be split into multiple breath clauses", longSegments.size >= 2)
        assertTrue(
            "No segment should exceed generous clause bound",
            longSegments.all { it.length <= 150 }
        )

        val multiVerse = "ॐ भूर्भुवः स्वः॥ तत्सवितुर्वरेण्यम्। भर्गो देवस्य धीमहि॥ धियो यो नः प्रचोदयात्॥"
        val verseSegments = ninada.splitDevotionalSegments(multiVerse, "sa")
        assertEquals(4, verseSegments.size)
        assertEquals(
            0.24f,
            ninada.computeInterSegmentPauseSec(verseSegments[0], isFinalSegment = false, langCode = "sa"),
            0.001f
        )
        assertEquals(
            0.12f,
            ninada.computeInterSegmentPauseSec(verseSegments[1], isFinalSegment = false, langCode = "sa"),
            0.001f
        )
        assertEquals(
            0.18f,
            ninada.computeInterSegmentPauseSec(verseSegments[3], isFinalSegment = true, langCode = "sa"),
            0.001f
        )
    }

    @Test
    fun `ninada parses HuggingFace vocabs json languages schema including Tamil pad vs blank separation`() {
        val ninada = NinadaNeuralVoiceEngine.getInstance(context)
        val modelsDir = ninada.getModelsDirectory().apply { mkdirs() }
        val vocabsFile = File(modelsDir, "vocabs.json")
        val hadPrev = vocabsFile.exists()
        val prevText = if (hadPrev) vocabsFile.readText(Charsets.UTF_8) else null

        try {
            val taCharToId = JSONObject().apply {
                put("_", 0)
                put(".", 1)
                put(" ", 6)
                put("வ", 40)
                put("ண", 29)
                put("க்", 20)
                put("<BLNK>", 60)
            }
            val mockVocabs = JSONObject().apply {
                put("version", "5.0.1")
                put("languages", JSONObject().apply {
                    put("ta", JSONObject().apply {
                        put("pad", "_")
                        put("blank", "<BLNK>")
                        put("pad_id", 0)
                        put("blank_id", 60)
                        put("char_to_id", taCharToId)
                    })
                })
            }
            vocabsFile.writeText(mockVocabs.toString(), Charsets.UTF_8)

            val tokens = ninada.tokenizeForLanguage("வண.", "ta")
            assertEquals("Tamil <BLNK> must be 60, NOT pad '_' (0)", 60L, tokens.first())
            assertEquals(60L, tokens.last())
            assertTrue("Must contain token ID for வ (40)", 40L in tokens.toList())
        } finally {
            if (hadPrev && prevText != null) {
                vocabsFile.writeText(prevText, Charsets.UTF_8)
            } else {
                vocabsFile.delete()
            }
        }
    }

    @Test
    fun `vits scales order puts length_scale first and respects 0_65 to 1_0 devotional speed range`() {
        val ninada = NinadaNeuralVoiceEngine.getInstance(context)

        val defaultScales = ninada.computeVitsScales(0.80f, "sa")
        assertEquals(3, defaultScales.size)
        assertEquals("scales[0] must be length_scale = 1 / 0.80 = 1.25", 1.25f, defaultScales[0], 0.001f)
        assertEquals("scales[1] must be Indic noise_scale = 0.40", 0.40f, defaultScales[1], 0.001f)
        assertEquals("scales[2] must be Indic noise_scale_w = 0.0", 0.0f, defaultScales[2], 0.001f)

        val slowScales = ninada.computeVitsScales(0.65f, "hi")
        assertEquals("Slower speed 0.65x increases length_scale to ~1.5385", 1f / 0.65f, slowScales[0], 0.002f)
        assertEquals("noise_scale must stay fixed at 0.40 regardless of speed", 0.40f, slowScales[1], 0.001f)

        val clampedTooFast = ninada.computeVitsScales(1.60f, "sa")
        assertEquals("Speed > 1.0f clamps to 1.0f -> length_scale 1.0f", 1.0f, clampedTooFast[0], 0.001f)

        val enScales = ninada.computeVitsScales(0.80f, "en")
        assertEquals(1.25f, enScales[0], 0.001f)
        assertEquals(0.56f, enScales[1], 0.001f)
        assertEquals(0.44f, enScales[2], 0.001f)
    }

    @Test
    fun `strict male and female model resolution and cache isolation never cross-substitute`() {
        val ninada = NinadaNeuralVoiceEngine.getInstance(context)
        val manifest = JSONObject().apply {
            put("languages", JSONObject().apply {
                put("sa", JSONObject().apply {
                    put("mobileUrls", JSONArray().put("https://huggingface.co/gnumanth/ninada/resolve/main/onnx_mobile/sa.onnx"))
                    put("urls", JSONArray().put("https://huggingface.co/gnumanth/ninada/resolve/main/onnx/sa.onnx"))
                    put("femaleMobileUrls", JSONArray().put("https://huggingface.co/gnumanth/ninada/resolve/main/onnx_mobile/sa_female.onnx"))
                    put("femaleUrls", JSONArray().put("https://huggingface.co/gnumanth/ninada/resolve/main/onnx/sa_female.onnx"))
                })
            })
        }

        val femalePaths = ninada.resolveCandidateModelPaths("sa", "female", manifest)
        assertTrue("Female paths must include sa_female.onnx", femalePaths.any { it.endsWith("sa_female.onnx") })
        assertFalse("Female paths must NEVER fall back to male sa.onnx", femalePaths.any { it.endsWith("/sa.onnx") })

        val malePaths = ninada.resolveCandidateModelPaths("sa", "male", manifest)
        assertTrue("Male paths must include onnx_mobile/sa.onnx", malePaths.any { it.endsWith("onnx_mobile/sa.onnx") })
        assertFalse("Male paths must NEVER include female checkpoint", malePaths.any { it.contains("female") })

        // Cache isolation: generic sa.onnx and sa_male.onnx must NOT satisfy FEMALE lookup
        val modelsDir = ninada.getModelsDirectory().apply { mkdirs() }
        val genericFile = File(modelsDir, "sa.onnx")
        val maleFile = File(modelsDir, "sa_male.onnx")
        val femaleFile = File(modelsDir, "sa_female.onnx")
        try {
            genericFile.writeBytes(ByteArray(120_000) { 1 })
            maleFile.writeBytes(ByteArray(120_000) { 2 })
            femaleFile.delete()

            assertNull("Female lookup must return null when only male/generic exists", ninada.findCachedModelFile("sa", "FEMALE"))
            assertEquals("Male lookup must return sa_male.onnx", "sa_male.onnx", ninada.findCachedModelFile("sa", "MALE")?.name)

            femaleFile.writeBytes(ByteArray(130_000) { 3 })
            assertEquals("Female lookup must return sa_female.onnx", "sa_female.onnx", ninada.findCachedModelFile("sa", "FEMALE")?.name)

            val maleKey = ninada.buildSessionCacheKey("sa", "MALE", maleFile)
            val femaleKey = ninada.buildSessionCacheKey("sa", "FEMALE", femaleFile)
            assertNotEquals("Session cache keys must differ strictly by gender and file", maleKey, femaleKey)
        } finally {
            genericFile.delete()
            maleFile.delete()
            femaleFile.delete()
        }
    }

    @Test
    fun `pcm post processing removes DC offset inserts pauses prevents clipping and rejects silence`() {
        val ninada = NinadaNeuralVoiceEngine.getInstance(context)

        // Silent waveform must be rejected
        val silentWave = FloatArray(2400) { 0f }
        assertNull(ninada.normalizeAndConvertToPcm16(silentWave))

        // Multi-segment synthesis with DC bias + loud peaks
        val seg1 = FloatArray(4800) { i ->
            0.18f + (0.65 * sin(2.0 * PI * 220.0 * i / 24000.0)).toFloat()
        }
        val seg2 = FloatArray(4800) { i ->
            -0.12f + (0.95 * sin(2.0 * PI * 330.0 * i / 24000.0)).toFloat()
        }
        val pcm16 = ninada.postProcessSegmentWaves(
            listOf(
                SegmentWave(seg1, pauseAfterSec = 0.24f),
                SegmentWave(seg2, pauseAfterSec = 0.18f)
            ),
            speed = 0.80f
        )
        assertNotNull(pcm16)
        // Total samples = 4800 + (0.24/0.80*24000=7200) + 4800 + (0.18/0.80*24000=5400) = 22200
        assertEquals(22200, pcm16!!.size)

        val maxAbs = pcm16.maxOf { abs(it.toInt()) }
        assertTrue("Audio must be clearly audible (> 12000)", maxAbs > 12000)
        assertTrue("Soft limiter must prevent hard digital clipping (< 32600)", maxAbs < 32600)

        val mean = pcm16.map { it.toDouble() }.average()
        assertTrue("DC offset must remain negligible (< 120 LSB)", abs(mean) < 120.0)

        // Pause window between seg1 (0..4800) and seg2 (12000..16800) should be quiet room tone
        val pauseSliceMax = (5200 until 11600).maxOf { abs(pcm16[it].toInt()) }
        assertTrue("Inter-verse breathing pause must stay low-level room tone (< 400)", pauseSliceMax < 400)
    }

    @Test
    fun `mantra audio engine partial write drain wait and completion guard prevent truncation and race increments`() {
        val engine = MantraAudioEngine.getInstance(context)
        engine.stop()

        // Partial write accounting
        assertEquals(512, engine.advancePcmWriteOffset(0, 512, 4096))
        assertEquals(4096, engine.advancePcmWriteOffset(3500, 1024, 4096))
        assertEquals(512, engine.advancePcmWriteOffset(512, 0, 4096))

        // Drain wait duration scales cleanly with frame count
        assertTrue(engine.computePcmDrainWaitMs(48_000L, 24_000) >= 3500L)

        // Round completion race guard
        assertTrue(engine.canCompleteRound(expectedGeneration = 5L, activeGeneration = 5L, isPlaying = true, expectedRound = 0, currentRound = 0))
        assertFalse(engine.canCompleteRound(expectedGeneration = 4L, activeGeneration = 5L, isPlaying = true, expectedRound = 0, currentRound = 0))
        assertFalse(engine.canCompleteRound(expectedGeneration = 5L, activeGeneration = 5L, isPlaying = false, expectedRound = 0, currentRound = 0))
        assertFalse(engine.canCompleteRound(expectedGeneration = 5L, activeGeneration = 5L, isPlaying = true, expectedRound = 0, currentRound = 1))

        // Verify phonetic helper remains intact and localized narration sets active language cleanly
        val mantra = FestivalPujaMantra(
            id = "test_ganesha",
            stepNumber = 1,
            ritualStage = "Avahana",
            title = "Ganesha Dhyana",
            sanskrit = "ॐ गं गणपतये नमः ॥",
            transliteration = "Om Gam Ganapataye Namaha",
            meaning = "Salutations to Lord Ganesha",
            chantCountRecommendation = "11x"
        )
        assertEquals("Om Gam Ganapataye Namaha", engine.buildTransliteratedChantFallback(mantra))

        for (lang in AppLanguage.values()) {
            engine.playLocalizedNarration(
                id = "narration_${lang.code}",
                title = "Meaning (${lang.nativeName})",
                text = lang.sampleGreeting,
                language = lang
            )
            val state = engine.playbackState.value
            assertTrue(state.isPlaying)
            assertEquals(lang.code, state.activeLanguageCode)
            assertEquals("narration_${lang.code}", state.currentMantraId)
        }

        engine.previewLanguageVoice("sa")
        assertEquals("preview_sa", engine.playbackState.value.currentMantraId)
        assertEquals("sa", engine.playbackState.value.activeLanguageCode)

        engine.stop()
        assertFalse(engine.playbackState.value.isPlaying)
        assertTrue(
            engine.ninadaPackStatuses.value["sa"] is NinadaPackStatus.NotDownloaded ||
                engine.ninadaPackStatuses.value["sa"] is NinadaPackStatus.Ready ||
                engine.ninadaPackStatuses.value["sa"] is NinadaPackStatus.Error
        )
    }
}
