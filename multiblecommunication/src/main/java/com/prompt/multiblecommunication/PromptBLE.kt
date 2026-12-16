package com.prompt.multiblecommunication

import android.content.Context

class PromptBLE {
    companion object {
        @Volatile
        var context: Context? = null

        @Volatile
        var storageManager: FileStorageManager? = null

        fun init(context: Context) {
            val appContext = context.applicationContext
            this.context = appContext
            storageManager = FileStorageManager(appContext)
        }
    }
}
