package com.skycatslab.angelika

internal object DeveloperApiKey {
    const val VALUE = ""

    fun configured(): Boolean {
        val key = VALUE.trim()
        return key.startsWith("sk-") && key.length > 20
    }
}
