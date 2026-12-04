package io.github.anilbeesetti.nextlib.media3ext.ffdecoder;

import static java.lang.Runtime.getRuntime;

import android.os.Handler;
import android.view.Surface;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Assertions;
import androidx.media3.common.util.TraceUtil;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.decoder.CryptoConfig;
import androidx.media3.decoder.Decoder;
import androidx.media3.decoder.DecoderException;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.decoder.VideoDecoderOutputBuffer;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.video.DecoderVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;


@UnstableApi
public class FfmpegVideoRenderer extends DecoderVideoRenderer {

    private static final String TAG = "FfmpegVideoRenderer";

    private static final int DEFAULT_NUM_OF_INPUT_BUFFERS = 4;
    private static final int DEFAULT_NUM_OF_OUTPUT_BUFFERS = 4;
    /* Default size based on 720p resolution video compressed by a factor of two. */
    private static final int DEFAULT_INPUT_BUFFER_SIZE =
            Util.ceilDivide(1280, 64) * Util.ceilDivide(720, 64) * (64 * 64 * 3 / 2) / 2;

    /** The number of input buffers. */
    private final int numInputBuffers;
    /**
     * The number of output buffers. The renderer may limit the minimum possible value due to
     * requiring multiple output buffers to be dequeued at a time for it to make progress.
     */
    private final int numOutputBuffers;

    private final int threads;
    private final int skipFrame;
    private final int skipLoopFilter;
    private final int lowres;
    /**
     * 用户明确选择「软解优先」时为 true：此时无条件以 FORMAT_HANDLED 参选，
     * 与硬解平手时靠「注册在硬解之前」胜出，确保真的走软解。
     * 为 false（自动档）时按编码决定参选等级，见 {@link #supportsFormat}。
     */
    private final boolean preferSoftware;

    @Nullable private FfmpegVideoDecoder decoder;

    /**
     * Creates a new instance.
     *
     * @param allowedJoiningTimeMs The maximum duration in milliseconds for which this video renderer
     *     can attempt to seamlessly join an ongoing playback.
     * @param eventHandler A handler to use when delivering events to {@code eventListener}. May be
     *     null if delivery of events is not required.
     * @param eventListener A listener of events. May be null if delivery of events is not required.
     * @param maxDroppedFramesToNotify The maximum number of frames that can be dropped between
     *     invocations of {@link VideoRendererEventListener#onDroppedFrames(int, long)}.
     */
    public FfmpegVideoRenderer(
            long allowedJoiningTimeMs,
            @Nullable Handler eventHandler,
            @Nullable VideoRendererEventListener eventListener,
            int maxDroppedFramesToNotify) {
        this(
                allowedJoiningTimeMs,
                eventHandler,
                eventListener,
                maxDroppedFramesToNotify,
                /* threads= */ getRuntime().availableProcessors(),
                DEFAULT_NUM_OF_INPUT_BUFFERS,
                DEFAULT_NUM_OF_OUTPUT_BUFFERS,
                /* skipFrame= */ 0,
                /* skipLoopFilter= */ 0,
                /* lowres= */ 0);
    }

    /**
     * Creates a new instance.
     *
     * @param allowedJoiningTimeMs The maximum duration in milliseconds for which this video renderer
     *     can attempt to seamlessly join an ongoing playback.
     * @param eventHandler A handler to use when delivering events to {@code eventListener}. May be
     *     null if delivery of events is not required.
     * @param eventListener A listener of events. May be null if delivery of events is not required.
     * @param maxDroppedFramesToNotify The maximum number of frames that can be dropped between
     *     invocations of {@link VideoRendererEventListener#onDroppedFrames(int, long)}.
     * @param threads Number of threads libgav1 will use to decode.
     * @param numInputBuffers Number of input buffers.
     * @param numOutputBuffers Number of output buffers.
     */
    public FfmpegVideoRenderer(
            long allowedJoiningTimeMs,
            @Nullable Handler eventHandler,
            @Nullable VideoRendererEventListener eventListener,
            int maxDroppedFramesToNotify,
            int threads,
            int numInputBuffers,
            int numOutputBuffers) {
        this(allowedJoiningTimeMs, eventHandler, eventListener, maxDroppedFramesToNotify, threads, numInputBuffers, numOutputBuffers, /* skipFrame= */ 0, /* skipLoopFilter= */ 0, /* lowres= */ 0);
    }

    /**
     * Creates a new instance with FFmpeg decoder load-shedding options.
     *
     * @param allowedJoiningTimeMs The maximum duration in milliseconds for which this video renderer
     *     can attempt to seamlessly join an ongoing playback.
     * @param eventHandler A handler to use when delivering events to {@code eventListener}. May be
     *     null if delivery of events is not required.
     * @param eventListener A listener of events. May be null if delivery of events is not required.
     * @param maxDroppedFramesToNotify The maximum number of frames that can be dropped between
     *     invocations of {@link VideoRendererEventListener#onDroppedFrames(int, long)}.
     * @param threads Number of threads FFmpeg will use to decode.
     * @param numInputBuffers Number of input buffers.
     * @param numOutputBuffers Number of output buffers.
     * @param skipFrame FFmpeg AVDiscard value for frame skipping.
     * @param skipLoopFilter FFmpeg AVDiscard value for loop-filter skipping.
     * @param lowres FFmpeg lowres decode level. Unsupported decoders ignore this natively.
     */
    public FfmpegVideoRenderer(
            long allowedJoiningTimeMs,
            @Nullable Handler eventHandler,
            @Nullable VideoRendererEventListener eventListener,
            int maxDroppedFramesToNotify,
            int threads,
            int numInputBuffers,
            int numOutputBuffers,
            int skipFrame,
            int skipLoopFilter,
            int lowres) {
        this(
                allowedJoiningTimeMs,
                eventHandler,
                eventListener,
                maxDroppedFramesToNotify,
                threads,
                numInputBuffers,
                numOutputBuffers,
                skipFrame,
                skipLoopFilter,
                lowres,
                /* preferSoftware= */ false);
    }

    /**
     * Creates a new instance with FFmpeg decoder load-shedding options and an explicit
     * participation policy.
     *
     * @param preferSoftware 为 true 时无条件以 FORMAT_HANDLED 参选（软解优先档）；为 false 时
     *     仅 HEVC 以 HANDLED 参选、其余编码降为 FORMAT_EXCEEDS_CAPABILITIES，避免跟硬解抢活。
     *     其余参数含义同上一个构造函数。
     */
    public FfmpegVideoRenderer(
            long allowedJoiningTimeMs,
            @Nullable Handler eventHandler,
            @Nullable VideoRendererEventListener eventListener,
            int maxDroppedFramesToNotify,
            int threads,
            int numInputBuffers,
            int numOutputBuffers,
            int skipFrame,
            int skipLoopFilter,
            int lowres,
            boolean preferSoftware) {
        super(allowedJoiningTimeMs, eventHandler, eventListener, maxDroppedFramesToNotify);
        this.threads = threads;
        this.numInputBuffers = numInputBuffers;
        this.numOutputBuffers = numOutputBuffers;
        this.skipFrame = skipFrame;
        this.skipLoopFilter = skipLoopFilter;
        this.lowres = lowres;
        this.preferSoftware = preferSoftware;
    }

    @Override
    public String getName() {
        return TAG;
    }

    @Override
    @RendererCapabilities.Capabilities
    public int supportsFormat(Format format) {
        String mimeType = Assertions.checkNotNull(format.sampleMimeType);
        if (!FfmpegLibrary.isAvailable() || !MimeTypes.isVideo(mimeType)) {
            return C.FORMAT_UNSUPPORTED_TYPE;
        } else if (!FfmpegLibrary.supportsFormat(format.sampleMimeType)) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE);
        } else if (format.drmInitData != null) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM);
        } else {
            // 参选等级决定「软解要不要跟硬解抢」。Exo 选渲染器只比这个分数，分高者胜，
            // 平手时保留先注册的那个（硬解由 DefaultRenderersFactory 先 add，索引更小）。
            //
            // 为什么不能一律给 HANDLED(4)：
            //   硬解遇到「有解码器但超能力」的流会返回 EXCEEDS(3)，典型就是盒子上的 10bit HEVC。
            //   软解给 4 确实能在这时接手，但同一套逻辑也会让软解抢走硬解本来能播的 H.264
            //   （硬解报 3 很多时候只是分辨率/帧率超声明值），CPU 白烧、拖出周期性缓冲。
            //
            // 所以按编码分开：
            //   HEVC —— 硬解普遍残缺（10bit / profile 不支持），保持 HANDLED，硬解报 3 时软解接手，
            //           1.224 的 HEVC 兜底依赖这一点，不能动。
            //   其余 —— 降为 EXCEEDS(3)，与硬解平手时归硬解；只有硬解完全没有解码器
            //           （UNSUPPORTED_SUBTYPE=1 / UNSUPPORTED_TYPE=0）时 3 才胜出，兜底仍在。
            // 软解优先档（preferSoftware）由用户显式选择，此时无条件 HANDLED。
            //
            // 常量必须带 RendererCapabilities. 前缀：r5 源码按 media3 1.11 编写，
            // 那里 DecoderVideoRenderer 自带这些常量；1.7.1 只定义在 RendererCapabilities 注解里。
            int supportLevel =
                    (preferSoftware || MimeTypes.VIDEO_H265.equals(mimeType))
                            ? C.FORMAT_HANDLED
                            : C.FORMAT_EXCEEDS_CAPABILITIES;
            return RendererCapabilities.create(
                    supportLevel,
                    RendererCapabilities.ADAPTIVE_SEAMLESS,
                    RendererCapabilities.TUNNELING_NOT_SUPPORTED);
        }
    }


    @Override
    protected void renderOutputBufferToSurface(VideoDecoderOutputBuffer outputBuffer, Surface surface)
            throws FfmpegDecoderException {
        if (decoder == null) {
            throw new FfmpegDecoderException(
                    "Failed to render output buffer to surface: decoder is not initialized.");
        }
        decoder.renderToSurface(outputBuffer, surface);
        outputBuffer.release();
    }

    @Override
    protected Decoder<DecoderInputBuffer, ? extends VideoDecoderOutputBuffer, ? extends DecoderException> createDecoder(Format format, @Nullable CryptoConfig cryptoConfig) throws DecoderException {
        TraceUtil.beginSection("createFfmpegVideoDecoder");
        int initialInputBufferSize = format.maxInputSize != Format.NO_VALUE ? format.maxInputSize : DEFAULT_INPUT_BUFFER_SIZE;
        FfmpegVideoDecoder decoder = new FfmpegVideoDecoder(numInputBuffers, numOutputBuffers, initialInputBufferSize, threads, format, skipFrame, skipLoopFilter, lowres);
        this.decoder = decoder;
        TraceUtil.endSection();
        return decoder;
    }

    @Override
    protected void setDecoderOutputMode(@C.VideoOutputMode int outputMode) {
        if (decoder != null) {
            decoder.setOutputMode(outputMode);
        }
    }

}
