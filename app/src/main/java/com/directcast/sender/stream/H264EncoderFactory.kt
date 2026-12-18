package com.directcast.sender.stream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import kotlin.math.max
import kotlin.math.min

data class ConfiguredEncoder(
    val codec: MediaCodec,
    val inputSurface: Surface,
    val codecName: String,
    val bitrateMode: Int,
    val width: Int,
    val height: Int
)

object H264EncoderFactory {
    private const val MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC
    private const val ERROR_UNSUPPORTED_CONFIG = -1010

    fun createWithFallback(
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int,
        iFrameIntervalSec: Int = 1
    ): ConfiguredEncoder {
        val sourceWidth = max(320, width) and -2
        val sourceHeight = max(240, height) and -2
        val longSide = max(sourceWidth, sourceHeight).toFloat()
        val shortSide = min(sourceWidth, sourceHeight).toFloat()
        // Never feed a projector decoder a full 1080x2400 phone frame.
        // Keep portrait/landscape orientation while limiting the stream to
        // 1280x720-equivalent pixels for a stable 30 fps on modest receivers.
        val scale = min(1f, min(1280f / longSide, 720f / shortSide))
        val safeWidth = max(320, (sourceWidth * scale).toInt() and -2)
        val safeHeight = max(240, (sourceHeight * scale).toInt() and -2)
        val reducedWidth = max(320, (safeWidth * 0.75).toInt() and -2)
        val reducedHeight = max(240, (safeHeight * 0.75).toInt() and -2)

        // Keep the sender's orientation and aspect ratio in every fallback.
        val resolutions = listOf(
            safeWidth to safeHeight,
            reducedWidth to reducedHeight
        ).distinct()

        val candidates = findAvcEncoders()
        val bitrateModes = listOf(
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        )
        val profiles = listOf(
            MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
            MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline,
            null
        )

        var lastError: Throwable? = null
        for (codecName in candidates) {
            for ((w, h) in resolutions) {
                for (mode in bitrateModes) {
                    for (profile in profiles) {
                        var codec: MediaCodec? = null
                        var inputSurface: Surface? = null
                        try {
                            val format = MediaFormat.createVideoFormat(MIME_AVC, w, h).apply {
                                setInteger(
                                    MediaFormat.KEY_COLOR_FORMAT,
                                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                                )
                                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameIntervalSec)
                                setInteger(MediaFormat.KEY_BITRATE_MODE, mode)
                                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                                if (profile != null) {
                                    setInteger(MediaFormat.KEY_PROFILE, profile)
                                    setInteger(
                                        MediaFormat.KEY_LEVEL,
                                        MediaCodecInfo.CodecProfileLevel.AVCLevel31
                                    )
                                }
                            }
                            codec = MediaCodec.createByCodecName(codecName)
                            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            val surface = codec.createInputSurface()
                            inputSurface = surface
                            codec.start()
                            return ConfiguredEncoder(codec, surface, codecName, mode, w, h)
                        } catch (e: MediaCodec.CodecException) {
                            lastError = e
                            try { inputSurface?.release() } catch (_: Exception) { }
                            try { codec?.stop() } catch (_: Exception) { }
                            try { codec?.release() } catch (_: Exception) { }
                            if (e.errorCode == ERROR_UNSUPPORTED_CONFIG) continue
                        } catch (e: Exception) {
                            lastError = e
                            try { inputSurface?.release() } catch (_: Exception) { }
                            try { codec?.stop() } catch (_: Exception) { }
                            try { codec?.release() } catch (_: Exception) { }
                        }
                    }
                }
            }
        }
        throw IllegalStateException("Failed to initialize H.264 encoder after fallback attempts", lastError)
    }

    private fun findAvcEncoders(): List<String> {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        return list.codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME_AVC, ignoreCase = true) } }
            .sortedBy {
                if (Build.VERSION.SDK_INT >= 29 && it.isHardwareAccelerated) 0
                else if (Build.VERSION.SDK_INT >= 29 && it.isSoftwareOnly) 2
                else 1
            }
            .map { it.name }
    }
}
