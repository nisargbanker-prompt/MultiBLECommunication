package com.prompt.multiblecommunication

import android.util.Log

object DLog {

    private const val DEFAULT_TAG = "MultiBLE"

    @Volatile
    var LOG: Boolean = true

    fun showLog(log: Boolean) {
        LOG = log
    }

    fun i(tag: String?, string: String?) {
        if (LOG) Log.i(tag ?: DEFAULT_TAG, string ?: "null")
    }

    fun e(tag: String?, string: String?) {
        if (LOG) Log.e(tag ?: DEFAULT_TAG, string ?: "null")
    }

    fun d(tag: String?, string: String?) {
        if (LOG) Log.d(tag ?: DEFAULT_TAG, string ?: "null")
    }

    fun v(tag: String?, string: String?) {
        if (LOG) Log.v(tag ?: DEFAULT_TAG, string ?: "null")
    }

    fun w(tag: String?, string: String?) {
        if (LOG) Log.w(tag ?: DEFAULT_TAG, string ?: "null")
    }
}
