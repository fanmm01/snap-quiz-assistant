package com.snapquiz.app

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("snapquiz_prefs", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString(KEY_SERVER_URL, BuildConfig.DEFAULT_SERVER_URL)?.trim().orEmpty()
            .ifEmpty { BuildConfig.DEFAULT_SERVER_URL }
        set(value) = sp.edit().putString(KEY_SERVER_URL, value.trim().trimEnd('/')).apply()

    var apiToken: String
        get() = sp.getString(KEY_API_TOKEN, BuildConfig.DEFAULT_API_TOKEN)?.trim().orEmpty()
        set(value) = sp.edit().putString(KEY_API_TOKEN, value.trim()).apply()

    var modelId: String
        get() = sp.getString(KEY_MODEL, BuildConfig.DEFAULT_MODEL)?.trim().orEmpty()
            .ifEmpty { BuildConfig.DEFAULT_MODEL }
        set(value) = sp.edit().putString(KEY_MODEL, value.trim()).apply()

    var bridgeGroupId: String
        get() = sp.getString(KEY_BRIDGE_GROUP, BuildConfig.DEFAULT_BRIDGE_GROUP)?.trim().orEmpty()
            .ifEmpty { BuildConfig.DEFAULT_BRIDGE_GROUP }
        set(value) = sp.edit().putString(KEY_BRIDGE_GROUP, value.trim()).apply()

    var bridgeMode: String
        get() = sp.getString(KEY_BRIDGE_MODE, BuildConfig.DEFAULT_BRIDGE_MODE)?.trim().orEmpty()
            .let { if (it == "new") "new" else "append" }
        set(value) = sp.edit().putString(KEY_BRIDGE_MODE, if (value == "new") "new" else "append").apply()

    companion object {
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_API_TOKEN = "api_token"
        private const val KEY_MODEL = "model_id"
        private const val KEY_BRIDGE_GROUP = "bridge_group_id"
        private const val KEY_BRIDGE_MODE = "bridge_mode"
    }
}
