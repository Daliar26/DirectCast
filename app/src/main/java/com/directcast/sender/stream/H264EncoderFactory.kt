package com.directcast.sender.stream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.view.Surface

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
        val resolutions = listOf(
            width to height,
            (width * 0.75).toInt().and(1.inv()) to (height * 0.75).toInt().and(1.inv()),
            if (width >= height) 1280 to 720 else 720 to 1280
        ).distinct()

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
                            if (e.errorCode == ERROR_UNSUPPORTED_CONFIG) {
                                continue
                            }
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
            .map { it.name }
    }
}
