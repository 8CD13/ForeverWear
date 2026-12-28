package com.jarvis.glasses

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Decodes the glasses' compressed HEVC stream straight onto a [Surface].
 *
 * The SDK can decode for us, but it doesn't document the pixel layout of those frames. MediaCodec
 * drawing to a Surface handles the colour conversion on every phone.
 */
class HevcSurfaceDecoder {
    private var surface: Surface? = null
    private var codec: MediaCodec? = null

    // The stream's parameter sets, kept by NAL type. They may be sent only once, at stream start,
    // so they are kept for whenever a surface turns up.
    private val parameterSets = sortedMapOf<Int, ByteArray>()

    @Synchronized
    fun setSurface(newSurface: Surface?) {
        releaseCodec()
        surface = newSurface
    }

    /** Forgets everything about the previous stream. */
    @Synchronized
    fun reset() {
        releaseCodec()
        parameterSets.clear()
    }

    @Synchronized
    fun decode(data: ByteArray, presentationTimeUs: Long, width: Int, height: Int) {
        val units = splitNalUnits(data)
        units.filter { it.type in PARAMETER_SET_TYPES }
            .forEach { parameterSets[it.type] = data.copyOfRange(it.start, it.end) }
        if (units.none { it.type < FIRST_NON_PICTURE_TYPE }) return

        val target = surface ?: return
        try {
            val active = codec ?: run {
                val isKeyFrame = units.any { it.type in KEY_FRAME_TYPES }
                if (!isKeyFrame || PARAMETER_SET_TYPES.any { it !in parameterSets }) return
                createCodec(target, width, height)
            }
            feed(active, data, presentationTimeUs)
        } catch (e: Exception) {
            // Start again at the next key frame rather than losing the preview for good.
            Log.e(TAG, "Decoder failed, restarting", e)
            releaseCodec()
        }
    }

    private fun createCodec(target: Surface, width: Int, height: Int): MediaCodec {
        val csd = ByteArrayOutputStream()
        parameterSets.values.forEach { csd.write(it) }
        val format = MediaFormat.createVideoFormat(MIME, width, height)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(csd.toByteArray()))

        // Meta's sample notes that some hardware decoders corrupt this stream, so prefer software.
        val software = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { info ->
            !info.isEncoder && info.isSoftwareOnly &&
                info.supportedTypes.any { it.equals(MIME, ignoreCase = true) }
        }
        val created =
            if (software != null) MediaCodec.createByCodecName(software.name)
            else MediaCodec.createDecoderByType(MIME)
        // Held before configuring so that a failure below still releases it.
        codec = created
        created.configure(format, target, null, 0)
        created.start()
        return created
    }

    private fun feed(codec: MediaCodec, data: ByteArray, presentationTimeUs: Long) {
        var index = codec.dequeueInputBuffer(TIMEOUT_US)
        var attempts = 0
        while (index < 0) {
            check(attempts++ < MAX_INPUT_ATTEMPTS) { "Decoder stopped accepting frames" }
            drain(codec)
            index = codec.dequeueInputBuffer(TIMEOUT_US)
        }
        val input = checkNotNull(codec.getInputBuffer(index))
        input.clear()
        input.put(data)
        codec.queueInputBuffer(index, 0, data.size, presentationTimeUs, 0)
        drain(codec)
    }

    private fun drain(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                index >= 0 -> codec.releaseOutputBuffer(index, info.size > 0)
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
            }
        }
    }

    private fun releaseCodec() {
        val old = codec ?: return
        codec = null
        runCatching { old.stop() }
        old.release()
    }

    private companion object {
        const val TAG = "HevcSurfaceDecoder"
        const val MIME = MediaFormat.MIMETYPE_VIDEO_HEVC
        const val TIMEOUT_US = 10_000L
        const val MAX_INPUT_ATTEMPTS = 20
    }
}

internal val PARAMETER_SET_TYPES = 32..34 // VPS, SPS, PPS
internal val KEY_FRAME_TYPES = 16..23
internal const val FIRST_NON_PICTURE_TYPE = 32

/** One HEVC NAL unit inside a buffer. [start] includes the start code; [end] is exclusive. */
internal data class NalUnit(val type: Int, val start: Int, val end: Int)

/** Finds the NAL units in Annex B data (units separated by 00 00 01 or 00 00 00 01). */
internal fun splitNalUnits(data: ByteArray): List<NalUnit> {
    val zero = 0.toByte()
    val starts = mutableListOf<Pair<Int, Int>>() // start code position to header position
    var i = 0
    while (i + 3 < data.size) {
        if (data[i] == zero && data[i + 1] == zero && data[i + 2] == 1.toByte()) {
            val start = if (i > 0 && data[i - 1] == zero) i - 1 else i
            starts += start to i + 3
            i += 3
        } else {
            i++
        }
    }
    return starts.mapIndexed { n, (start, header) ->
        val end = starts.getOrNull(n + 1)?.first ?: data.size
        NalUnit(type = (data[header].toInt() shr 1) and 0x3F, start = start, end = end)
    }
}
