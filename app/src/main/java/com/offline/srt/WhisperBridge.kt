package com.offline.srt

import android.content.res.AssetManager

interface TranscribeCallback {
    fun onProgress(progress: Int)
    fun onSegment(startMs: Long, endMs: Long, text: String)
}

object WhisperBridge {
    init { System.loadLibrary("whisper_jni") }
    external fun nativeInit(modelPath: String): Long
    external fun nativeInitFromAsset(assetManager: AssetManager, assetName: String): Long
    external fun nativeTranscribe(
        ctxPtr: Long, audioData: FloatArray, language: String,
        translate: Boolean, threads: Int, maxCharsPerLine: Int, callback: TranscribeCallback
    ): Int
    external fun nativeAbort()
    external fun nativeFree(ctxPtr: Long)
}
