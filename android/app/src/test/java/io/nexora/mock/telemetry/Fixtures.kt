package io.nexora.mock.telemetry

import org.json.JSONObject

private val cases by lazy {
    val json = checkNotNull(object {}.javaClass.getResourceAsStream("/t8/fixtures.json"))
        .bufferedReader().use { it.readText() }
    val array = JSONObject(json).getJSONArray("cases")
    (0 until array.length()).associate { index ->
        val item = array.getJSONObject(index)
        item.getString("id") to item.getJSONObject("response")
    }
}

internal fun fixture(name: String): String = cases.getValue(name).getJSONObject("body").toString()
