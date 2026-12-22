package com.lagradost.hless

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The text of a field; null when the field is missing, null, an object or an array. */
internal fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.obj(name: String): JsonObject? = this[name] as? JsonObject
