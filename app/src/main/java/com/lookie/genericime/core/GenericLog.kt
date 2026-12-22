package com.lookie.genericime.core

import android.util.Log
import com.lookie.genericime.BuildConfig

/** 统一日志出口：调试日志仅 debug 包输出，生产包保留 i/w/e 重要日志。 */
object GenericLog {
    const val TAG = "GenericIme"
    const val NATIVE_TAG = "GenericImeNative"

    fun d(message: String, throwable: Throwable? = null) {
        if (!BuildConfig.DEBUG) return
        if (throwable != null) Log.d(TAG, message, throwable) else Log.d(TAG, message)
    }

    fun i(message: String, throwable: Throwable? = null) {
        if (throwable != null) Log.i(TAG, message, throwable) else Log.i(TAG, message)
    }

    fun w(message: String, throwable: Throwable? = null) {
        if (throwable != null) Log.w(TAG, message, throwable) else Log.w(TAG, message)
    }

    fun e(message: String, throwable: Throwable? = null) {
        if (throwable != null) Log.e(TAG, message, throwable) else Log.e(TAG, message)
    }

    fun nativeI(message: String) {
        Log.i(NATIVE_TAG, message)
    }

    fun nativeE(message: String, throwable: Throwable? = null) {
        if (throwable != null) Log.e(NATIVE_TAG, message, throwable) else Log.e(NATIVE_TAG, message)
    }
}
