package com.zyyme.workdayalarmclock.xiaozhi

/**
 * Opus 编解码抽象。
 * 正常走 native libopus（[NativeOpusCodec]），.so 不可用时回退纯 Java 的 Concentus，
 * 上层不需要关心具体实现。
 */
interface OpusEncoderApi {
    /** @return 编码后的 opus 包；失败返回 null */
    fun encode(pcm: ShortArray, pcmOffset: Int, frameSamples: Int): ByteArray?

    fun release()
}

interface OpusDecoderApi {
    /** @return 解码出的 PCM 采样；失败返回 null */
    fun decode(packet: ByteArray, frameSamples: Int): ShortArray?

    fun release()
}

/**
 * 编解码器统一入口：优先 native libopus，加载/创建失败再回退纯 Java 的 Concentus。
 */
object OpusCodec {

    fun createEncoder(
        sampleRate: Int = XiaozhiProtocol.UPLOAD_SAMPLE_RATE,
        channels: Int = XiaozhiProtocol.UPLOAD_CHANNELS,
        bitrate: Int = 16000,
        complexity: Int = 5
    ): OpusEncoderApi =
        NativeOpusCodec.createEncoder(sampleRate, channels, bitrate, complexity)
            ?: ConcentusOpusCodec.createEncoder(sampleRate, channels, bitrate, complexity)

    fun createDecoder(
        sampleRate: Int = XiaozhiProtocol.DEFAULT_DOWNLOAD_SAMPLE_RATE,
        channels: Int = 1
    ): OpusDecoderApi =
        NativeOpusCodec.createDecoder(sampleRate, channels)
            ?: ConcentusOpusCodec.createDecoder(sampleRate, channels)
}
