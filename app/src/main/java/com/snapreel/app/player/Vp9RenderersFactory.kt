package com.snapreel.app.player

import android.content.Context
import android.os.Handler
import android.view.Surface
import androidx.annotation.Keep
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer

@OptIn(UnstableApi::class)
internal class Vp9RenderersFactory(
    context: Context,
    private val preferBundledVp9: () -> Boolean,
) : DefaultRenderersFactory(context) {
    init { setEnableDecoderFallback(true) }

    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        val platformRendererIndex = out.size
        super.buildVideoRenderers(
            context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, allowedVideoJoiningTimeMs, out,
        )
        val platformRenderer = out[platformRendererIndex]
        out[platformRendererIndex] = object : ForwardingRenderer(platformRenderer) {
            private val formatCapabilities = object : RendererCapabilities by platformRenderer.capabilities {
                override fun supportsFormat(format: Format): Int =
                    if (preferBundledVp9() && Vp9Decoder.supports(format)) {
                        RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
                    } else {
                        platformRenderer.capabilities.supportsFormat(format)
                    }
            }

            override fun getCapabilities() = formatCapabilities
        }
        out.add(Vp9VideoRenderer(allowedVideoJoiningTimeMs, eventHandler, eventListener))
    }
}

@OptIn(UnstableApi::class)
private class Vp9VideoRenderer(joiningTimeMs: Long, handler: Handler, listener: VideoRendererEventListener) :
    DecoderVideoRenderer(joiningTimeMs, handler, listener, DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY) {

    private var decoder: Vp9Decoder? = null

    override fun getName() = "SnapReel VP9 renderer"

    override fun supportsFormat(format: Format): Int = RendererCapabilities.create(when {
        format.sampleMimeType != MimeTypes.VIDEO_VP9 -> C.FORMAT_UNSUPPORTED_TYPE
        format.drmInitData != null -> C.FORMAT_UNSUPPORTED_DRM
        Vp9Decoder.supports(format) -> C.FORMAT_HANDLED
        else -> C.FORMAT_UNSUPPORTED_SUBTYPE
    })

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): Vp9Decoder =
        Vp9Decoder.create().also { decoder = it }

    override fun setDecoderOutputMode(outputMode: Int) {
        decoder?.outputMode = outputMode
    }

    override fun renderOutputBufferToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
        try {
            decoder?.render(outputBuffer, surface)
        } finally {
            outputBuffer.release()
        }
    }

    override fun releaseDecoder() {
        super.releaseDecoder()
        decoder = null
    }
}

@Keep
@OptIn(UnstableApi::class)
internal class Vp9Decoder private constructor(private val handle: Long) :
    SimpleDecoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException>(arrayOfNulls(4), arrayOfNulls(4)) {

    @Volatile var outputMode = C.VIDEO_OUTPUT_MODE_NONE

    override fun getName() = "SnapReel libvpx VP9"

    override fun createInputBuffer() = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)

    override fun createOutputBuffer() = VideoDecoderOutputBuffer(::releaseOutputBuffer)

    override fun createUnexpectedDecodeException(error: Throwable) = DecoderException("VP9 decoding failed", error)

    override fun decode(input: DecoderInputBuffer, output: VideoDecoderOutputBuffer, reset: Boolean): DecoderException? {
        if (reset && !nativeReset(handle)) return DecoderException("Could not reset VP9 decoder")
        val bytes = checkNotNull(input.data)
        val dimensions = nativeDecode(handle, bytes, bytes.position(), bytes.remaining())
        if (dimensions < 0) return DecoderException("Could not decode VP9 frame")
        if (dimensions == 0L) {
            output.shouldBeSkipped = true
            return null
        }

        val width = (dimensions ushr 32).toInt()
        val height = dimensions.toInt()
        output.init(input.timeUs, outputMode, input.supplementalData)
        output.format = input.format
        if (!output.initForYuvFrame(width, height, width, (width + 1) / 2, VideoDecoderOutputBuffer.COLORSPACE_UNKNOWN) ||
            !nativeCopyFrame(handle, checkNotNull(output.data))) {
            return DecoderException("Could not copy VP9 frame")
        }
        return null
    }

    fun render(output: VideoDecoderOutputBuffer, surface: Surface) {
        if (surface.isValid && !nativeRender(surface, checkNotNull(output.data), output.width, output.height)) {
            throw DecoderException("Could not render VP9 frame")
        }
    }

    override fun release() {
        super.release()
        nativeClose(handle)
    }

    private external fun nativeReset(handle: Long): Boolean
    private external fun nativeDecode(handle: Long, input: ByteBuffer, offset: Int, length: Int): Long
    private external fun nativeCopyFrame(handle: Long, output: ByteBuffer): Boolean
    private external fun nativeRender(surface: Surface, output: ByteBuffer, width: Int, height: Int): Boolean
    private external fun nativeClose(handle: Long)

    companion object {
        // Matches libvpx's configured frame-size limit.
        private const val MAX_FRAME_DIMENSION = 4096

        val isAvailable = try {
            System.loadLibrary("snapreel_vp9")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }

        fun supports(format: Format): Boolean = format.sampleMimeType == MimeTypes.VIDEO_VP9 &&
            format.drmInitData == null && format.width <= MAX_FRAME_DIMENSION && format.height <= MAX_FRAME_DIMENSION &&
            isAvailable

        fun create(): Vp9Decoder {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            val handle = nativeCreate(threads)
            if (handle == 0L) throw DecoderException("Could not initialize VP9 decoder")
            return Vp9Decoder(handle)
        }

        @JvmStatic private external fun nativeCreate(threads: Int): Long
    }
}
