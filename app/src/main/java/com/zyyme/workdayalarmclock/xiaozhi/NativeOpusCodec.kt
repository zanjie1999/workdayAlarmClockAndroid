package com.zyyme.workdayalarmclock.xiaozhi

/**
 * libopus 1.5.2 的 JNI 封装（libopusjni.so）。
 *
 * 优先于纯 Java 的 Concentus 使用：老设备上 Concentus 可能被 ART 解释执行（例如
 * `dalvik.vm.dex2oat-filter=interpret-only` 的 ROM），native 版不受运行模式影响。
 * .so 加载或创建失败时返回 null，由 [OpusCodec] 回退到 Concentus。
 */
internal object NativeOpusCodec {

    /** opus 单包上限 1275*3，留点余量 */
    private const val MAX_PACKET_BYTES = 1500

    private val loaded: Boolean = try {
        System.loadLibrary("opusjni")
        true
    } catch (t: Throwable) {
        false
    }

    fun createEncoder(
        sampleRate: Int,
        channels: Int,
        bitrate: Int,
        complexity: Int
    ): OpusEncoderApi? {
        if (!loaded) return null
        val handle = nativeCreateEncoder(sampleRate, channels, bitrate, complexity, true)
        if (handle == 0L) return null
        return NativeEncoder(handle)
    }

    fun createDecoder(sampleRate: Int, channels: Int): OpusDecoderApi? {
        if (!loaded) return null
        val handle = nativeCreateDecoder(sampleRate, channels)
        if (handle == 0L) return null
        // 一次 decode 最多 120ms，按最大可能分配，避免每包都新建数组
        val pcm = ShortArray(sampleRate / 1000 * 120 * channels)
        return NativeDecoder(handle, pcm)
    }

    private class NativeEncoder(private var handle: Long) : OpusEncoderApi {
        private val out = ByteArray(MAX_PACKET_BYTES)

        @Synchronized
        override fun encode(pcm: ShortArray, pcmOffset: Int, frameSamples: Int): ByteArray? {
            val h = handle
            if (h == 0L) return null
            val length = nativeEncode(h, pcm, pcmOffset, frameSamples, out)
            return if (length <= 0) null else out.copyOf(length)
        }

        @Synchronized
        override fun release() {
            val h = handle
            handle = 0L
            if (h != 0L) nativeDestroyEncoder(h)
        }
    }

    private class NativeDecoder(
        private var handle: Long,
        private val pcm: ShortArray
    ) : OpusDecoderApi {

        @Synchronized
        override fun decode(packet: ByteArray, frameSamples: Int): ShortArray? {
            val h = handle
            if (h == 0L) return null
            val samples = nativeDecode(h, packet, 0, packet.size, pcm, frameSamples, 0)
            return if (samples <= 0) null else pcm.copyOf(samples)
        }

        @Synchronized
        override fun release() {
            val h = handle
            handle = 0L
            if (h != 0L) nativeDestroyDecoder(h)
        }
    }

    private external fun nativeCreateEncoder(
        sampleRate: Int,
        channels: Int,
        bitrate: Int,
        complexity: Int,
        vbr: Boolean
    ): Long

    private external fun nativeEncode(
        handle: Long,
        pcm: ShortArray,
        pcmOffset: Int,
        frameSamples: Int,
        out: ByteArray
    ): Int

    private external fun nativeDestroyEncoder(handle: Long)

    private external fun nativeCreateDecoder(sampleRate: Int, channels: Int): Long

    private external fun nativeDecode(
        handle: Long,
        packet: ByteArray,
        packetOffset: Int,
        packetLength: Int,
        pcmOut: ShortArray,
        frameSamples: Int,
        decodeFec: Int
    ): Int

    private external fun nativeDestroyDecoder(handle: Long)
}
