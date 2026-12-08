package com.doxigo.tv30

import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil

// ---- Decoders: how tall a picture this TV's video decoders take, for the qualities a title offers. ----

/**
 * The player starts no quality taller than this TV decodes (Settings.pickQuality), and its Quality
 * page says so of the ones it won't play: a TV whose decoder stopped short of a listed height found
 * out only when the file failed («این فایل روی این تلویزیون پخش نمی‌شود»).
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
object Decoders {
    /**
     * The tallest of [HEIGHTS] whose 16:9 picture one of the TV's H.264 decoders takes: its hardware
     * ones, where it has any, since a software one "takes" 4K at a few frames a second on a TV's CPU.
     * Null with none listed, which holds nothing back.
     *
     * H.264 because 30nama's files are: MPEG-TS segments (SeekPreview cuts them) that the seek
     * previews decode with OMX.google.h264 or c2.android.avc (docs/testing.md). Neither the `stream`
     * answer nor a quality's label names a codec; only a playlist's CODECS could, a fetch away before
     * anything plays, so the codec is taken as known rather than asked per file.
     *
     * Media3's list of decoders, MediaCodecList(REGULAR_CODECS) read and kept once per process, the
     * one the player picks its decoder from; the answer is kept too. Slow-ish on a TV the first time,
     * so the player asks off the main thread while the `stream` answer comes (PlayerFragment.load).
     */
    // ponytail: the size at a film's 24 fps only, not each file's own rate or profile; check those if a TV ever fails a quality it "takes".
    val maxHeight: Int? by lazy {
        runCatching {
            val avc = MediaCodecUtil.getDecoderInfos(MimeTypes.VIDEO_H264, false, false)
            avc.filter { it.hardwareAccelerated }.ifEmpty { avc }.mapNotNull { decoder ->
                HEIGHTS.firstOrNull { decoder.isVideoSizeAndRateSupportedV21(it * 16 / 9, it, FILM_FPS) }
            }.maxOrNull()
        }.getOrNull()
    }

    /** The heights qualities are labelled with, tallest first; [maxHeight] is one of them, so the page can say "1080p". */
    private val HEIGHTS = intArrayOf(4320, 2160, 1440, 1080, 720, 576, 480, 360, 240)
    private const val FILM_FPS = 24.0
}
