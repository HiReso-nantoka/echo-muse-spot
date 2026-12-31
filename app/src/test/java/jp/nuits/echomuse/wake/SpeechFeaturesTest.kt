package jp.nuits.echomuse.wake

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.math.sin

internal fun hostFeatures() = SpeechFeatures { File("build/generated/wakeAssets/wake", it).readBytes() }

class SpeechFeaturesTest {
    @Test fun isolatedNoiseAtTheEndCannotReplaceTheUtterance() = runBlocking {
        hostFeatures().use { pipeline ->
            fun record(voice: Boolean, click: Boolean): Enrollment {
                val pcm = ShortArray(1920 * ENROLL_STEPS)
                if (voice) for (i in 4 * 1920 until 10 * 1920) {
                    pcm[i] = (5000 * sin(i * .071) + 4000 * sin(i * .040)).toInt().toShort()
                }
                if (click) for (i in (ENROLL_STEPS - 2) * 1920 until (ENROLL_STEPS - 2) * 1920 + 600) {
                    pcm[i] = (5000 * sin(i * .3)).toInt().toShort()
                }
                val request = Enrollment(false)
                pipeline.reset()
                pipeline.feed(pcm, pcm.size, request::append)
                return request
            }
            assertTrue(record(false, true).result.isCancelled)
            assertEquals(record(true, false).result.await(), record(true, true).result.await())
        }
    }

    @Test fun chunksGiveSameSpeechFeaturesAfterReset() {
        val audio = ShortArray(24_000 * 2) { (9000 * sin(0.13 * it)).toInt().toShort() }
        hostFeatures().use { pipeline ->
            val reference = mutableListOf<FloatArray>()
            pipeline.feed(audio, audio.size) { v, _ -> reference.add(v) }
            assertEquals(25, reference.size)
            assertTrue(reference.all { row -> row.all { it.isFinite() } })
            assertTrue(reference.last().any { it != 0f })
            pipeline.reset()
            var count = 0
            for (pos in audio.indices step 960) {
                val frame = audio.copyOfRange(pos, pos + 960)
                pipeline.feed(frame, frame.size) { v, _ ->
                    assertArrayEquals(reference[count++], v, 0.00001f)
                }
            }
            assertEquals(25, count)
        }
    }

    @Test fun recordingAndTestingReuseNetworksButStartFreshStreams() {
        val dir = createTempDirectory().toFile()
        val files = mutableListOf<String>()
        val family = FamilyWake(WakeStore(File(dir, "test.json"))) {
            files.add(it)
            File("build/generated/wakeAssets/wake", it).readBytes()
        }
        val frame = ShortArray(960) { (3000 * sin(it * 0.12)).toInt().toShort() }
        val quiet = ShortArray(960)
        WakeAudio(family).use { audio ->
            var starts = 0
            repeat(2) {
                val request = Enrollment(false) { starts++ }
                audio.select(null, 0.22f, enrolling = true)
                repeat(ENROLL_STEPS * 2) { i ->
                    assertFalse(audio.feed24k(if (i in 12..46) frame else quiet, frame.size, request))
                }
                assertTrue(request.result.isCompleted && !request.result.isCancelled)
            }
            assertEquals(2, starts)
            val model = FamilyModel.parse(sampleModel())
            repeat(2) {
                audio.select(model, 0.65f, enrolling = false)
                repeat(32) { assertFalse(audio.feed24k(frame, frame.size, null)) }
                assertEquals(0f, audio.takePeakWindowMean(), 0f)
                assertTrue(audio.takePeakScore().isFinite())
            }
            assertEquals(listOf("melspectrogram.onnx", "embedding_model.onnx"), files)
        }
        dir.delete()
    }

    @Test fun rateConversionSuppressesFrequenciesAboveNyquist() {
        fun power(freq: Double): Double {
            val input = ShortArray(24_000) { (9000 * sin(2 * Math.PI * it * freq / 24000)).toInt().toShort() }
            var power = 0.0
            Downsample24k().feed(input, input.size) { frame -> power = frame.sumOf { it.toDouble() * it } }
            return power
        }
        assertTrue(power(1000.0) > power(10000.0) * 1000)
    }

    @Test fun direct16kPcmMatchesChunkedFeed16k() {
        val audio16k = ShortArray(16_000 * 2) { (7000 * sin(0.17 * it)).toInt().toShort() }
        val bytes16k = java.nio.ByteBuffer.allocate(audio16k.size * 2)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN).apply { asShortBuffer().put(audio16k) }.array()
        hostFeatures().use { pipeline ->
            val direct = mutableListOf<FloatArray>()
            pipeline.feed16k(audio16k, audio16k.size) { v, _ -> direct.add(v) }
            assertEquals(25, direct.size)
            pipeline.reset()
            var count = 0
            for (pos in bytes16k.indices step 1280) {
                val chunk = bytes16k.copyOfRange(pos, pos + 1280)
                pipeline.feedPcm(chunk, 16_000, ByteArray(0)) { v, _ ->
                    assertArrayEquals(direct[count++], v, 0.00001f)
                }
            }
            assertEquals(25, count)
        }
    }
}
