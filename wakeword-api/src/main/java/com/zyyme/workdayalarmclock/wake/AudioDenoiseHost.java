package com.zyyme.workdayalarmclock.wake;

import android.content.res.AssetManager;

/**
 * 语音唤醒插件额外暴露的上行降噪能力。
 *
 * 和 [WakeWordHost] 分成两个接口是刻意的：插件是独立 APK，用户可以一直不更新，
 * 往老接口里加方法会让宿主调用时直接 AbstractMethodError（宿主和插件各编译一份同名接口，
 * 插件那份实现类没有新方法）。宿主用 instanceof 判断，老插件自动降级成不降噪。
 *
 * 纯 Java、无 lambda / stream / 默认方法，保证 API 14 也能加载这个接口。
 */
public interface AudioDenoiseHost {

    /**
     * 加载降噪模型并预热。建 ONNX session 要几百毫秒，不能等第一帧再建，
     * 否则会话开头那几秒的上行是不降噪的。
     *
     * @param assets 插件自己的 AssetManager，模型放在插件 assets 根目录
     * @return 模型可用返回 true
     */
    boolean prepareDenoise(AssetManager assets);

    /**
     * 同步降噪一段 16kHz 单声道 PCM。
     *
     * 实现内部必须把模型输出的变长数据对齐成**等长**输出（垫固定延迟），
     * 调用方按 20ms 一段持续调用，自己不会补零——补零会让整条流错位。
     *
     * 只会在调用方的编码线程上串行调用，不要求线程安全，但和 [releaseDenoise]
     * 之间必须有互斥（两者可能在不同线程）。
     *
     * @param input  输入采样
     * @param output 输出缓冲，长度不小于 length
     * @param length 有效采样数
     */
    void processDenoise(short[] input, short[] output, int length);

    /** 释放模型会话 */
    void releaseDenoise();
}
