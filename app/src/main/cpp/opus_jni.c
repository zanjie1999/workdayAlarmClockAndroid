/*
 * libopus 的 JNI 封装：只暴露 OpusCodec.kt 里 OpusEncoderApi / OpusDecoderApi 需要的最小接口。
 *
 * 编码器/解码器句柄都以 jlong 形式交给 Kotlin 侧保存；同一句柄只在一个线程里用，
 * 生命周期由 Kotlin 侧的 wrapper 用 synchronized 保护，避免 release 和 encode/decode 撞车。
 */

#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include "opus.h"

JNIEXPORT jlong JNICALL
Java_com_zyyme_workdayalarmclock_xiaozhi_NativeOpusCodec_nativeCreateEncoder(
        JNIEnv *env, jobject thiz, jint sampleRate, jint channels,
        jint bitrate, jint complexity, jboolean vbr) {
    (void) env;
    (void) thiz;
    int err = 0;
    OpusEncoder *encoder = opus_encoder_create(sampleRate, channels,
                                               OPUS_APPLICATION_VOIP, &err);
    if (encoder == NULL || err != OPUS_OK) {
        if (encoder != NULL) opus_encoder_destroy(encoder);
        return 0;
    }
    if (opus_encoder_ctl(encoder, OPUS_SET_BITRATE(bitrate)) != OPUS_OK ||
        opus_encoder_ctl(encoder, OPUS_SET_COMPLEXITY(complexity)) != OPUS_OK ||
        opus_encoder_ctl(encoder, OPUS_SET_VBR(vbr ? 1 : 0)) != OPUS_OK) {
        opus_encoder_destroy(encoder);
        return 0;
    }
    return (jlong) (intptr_t) encoder;
}

JNIEXPORT jint JNICALL
Java_com_zyyme_workdayalarmclock_xiaozhi_NativeOpusCodec_nativeEncode(
        JNIEnv *env, jobject thiz, jlong handle, jshortArray pcm,
        jint pcmOffset, jint frameSamples, jbyteArray out) {
    (void) thiz;
    OpusEncoder *encoder = (OpusEncoder *) (intptr_t) handle;
    if (encoder == NULL || pcm == NULL || out == NULL || frameSamples <= 0) return -1;

    jsize pcmLength = (*env)->GetArrayLength(env, pcm);
    jsize outLength = (*env)->GetArrayLength(env, out);
    if (pcmOffset < 0 || pcmOffset > pcmLength - frameSamples || outLength <= 0) return -2;

    jshort *pcmPtr = (*env)->GetShortArrayElements(env, pcm, NULL);
    if (pcmPtr == NULL) return -3;
    jbyte *outPtr = (*env)->GetByteArrayElements(env, out, NULL);
    if (outPtr == NULL) {
        (*env)->ReleaseShortArrayElements(env, pcm, pcmPtr, JNI_ABORT);
        return -3;
    }

    opus_int32 encoded = opus_encode(encoder, pcmPtr + pcmOffset, frameSamples,
                                     (unsigned char *) outPtr, (opus_int32) outLength);

    (*env)->ReleaseShortArrayElements(env, pcm, pcmPtr, JNI_ABORT);
    if (encoded < 0) {
        (*env)->ReleaseByteArrayElements(env, out, outPtr, JNI_ABORT);
        return encoded;
    }
    (*env)->ReleaseByteArrayElements(env, out, outPtr, 0);
    return (jint) encoded;
}

JNIEXPORT void JNICALL
Java_com_zyyme_workdayalarmclock_xiaozhi_NativeOpusCodec_nativeDestroyEncoder(
        JNIEnv *env, jobject thiz, jlong handle) {
    (void) env;
    (void) thiz;
    OpusEncoder *encoder = (OpusEncoder *) (intptr_t) handle;
    if (encoder != NULL) opus_encoder_destroy(encoder);
}

JNIEXPORT jlong JNICALL
Java_com_zyyme_workdayalarmclock_xiaozhi_NativeOpusCodec_nativeCreateDecoder(
        JNIEnv *env, jobject thiz, jint sampleRate, jint channels) {
    (void) env;
    (void) thiz;
    int err = 0;
    OpusDecoder *decoder = opus_decoder_create(sampleRate, channels, &err);
    if (decoder == NULL || err != OPUS_OK) {
        if (decoder != NULL) opus_decoder_destroy(decoder);
        return 0;
    }
    return (jlong) (intptr_t) decoder;
}

JNIEXPORT jint JNICALL
Java_com_zyyme_workdayalarmclock_xiaozhi_NativeOpusCodec_nativeDecode(
        JNIEnv *env, jobject thiz, jlong handle, jbyteArray packet,
        jint packetOffset, jint packetLength, jshortArray pcmOut,
        jint frameSamples, jint decodeFec) {
    (void) thiz;
    OpusDecoder *decoder = (OpusDecoder *) (intptr_t) handle;
    if (decoder == NULL || pcmOut == NULL || frameSamples <= 0) return -1;

    jsize pcmLength = (*env)->GetArrayLength(env, pcmOut);
    if (pcmLength < frameSamples) return -2;

    const unsigned char *packetPtr = NULL;
    jbyte *packetElements = NULL;
    if (packet != NULL && packetLength > 0) {
        jsize packetArrayLength = (*env)->GetArrayLength(env, packet);
        if (packetOffset < 0 || packetOffset > packetArrayLength - packetLength) return -2;
        packetElements = (*env)->GetByteArrayElements(env, packet, NULL);
        if (packetElements == NULL) return -3;
        packetPtr = (const unsigned char *) (packetElements + packetOffset);
    } else {
        packetLength = 0;
    }

    jshort *pcmPtr = (*env)->GetShortArrayElements(env, pcmOut, NULL);
    if (pcmPtr == NULL) {
        if (packetElements != NULL) {
            (*env)->ReleaseByteArrayElements(env, packet, packetElements, JNI_ABORT);
        }
        return -3;
    }

    int decoded = opus_decode(decoder, packetPtr, packetLength, pcmPtr,
                              frameSamples, decodeFec);

    if (packetElements != NULL) {
        (*env)->ReleaseByteArrayElements(env, packet, packetElements, JNI_ABORT);
    }
    if (decoded < 0) {
        (*env)->ReleaseShortArrayElements(env, pcmOut, pcmPtr, JNI_ABORT);
        return decoded;
    }
    (*env)->ReleaseShortArrayElements(env, pcmOut, pcmPtr, 0);
    return (jint) decoded;
}

JNIEXPORT void JNICALL
Java_com_zyyme_workdayalarmclock_xiaozhi_NativeOpusCodec_nativeDestroyDecoder(
        JNIEnv *env, jobject thiz, jlong handle) {
    (void) env;
    (void) thiz;
    OpusDecoder *decoder = (OpusDecoder *) (intptr_t) handle;
    if (decoder != NULL) opus_decoder_destroy(decoder);
}
