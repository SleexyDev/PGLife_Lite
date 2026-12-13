package com.example.devicecontrol.data

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type

/**
 * Tolerates backend list payloads that arrive as `{}` (empty object), wrapped page objects
 * (e.g. `{"list": [...]}`), or blank strings instead of a JSON array.
 */
class LenientListJsonAdapterFactory : JsonAdapter.Factory {
    override fun create(
        type: Type,
        annotations: Set<Annotation>,
        moshi: Moshi,
    ): JsonAdapter<*>? {
        if (annotations.isNotEmpty()) return null
        if (Types.getRawType(type) != List::class.java || type !is ParameterizedType) return null

        val delegate = moshi.nextAdapter<List<Any?>>(this, type, annotations)
        return Adapter(delegate)
    }

    private class Adapter(
        private val delegate: JsonAdapter<List<Any?>>,
    ) : JsonAdapter<List<Any?>>() {
        override fun fromJson(reader: JsonReader): List<Any?>? {
            return when (reader.peek()) {
                JsonReader.Token.NULL -> reader.nextNull()
                JsonReader.Token.BEGIN_ARRAY -> delegate.fromJson(reader)
                JsonReader.Token.STRING -> {
                    val value = reader.nextString()
                    if (value.isBlank()) {
                        emptyList()
                    } else {
                        throw JsonDataException(
                            "Expected BEGIN_ARRAY or empty string but was STRING at ${reader.path}",
                        )
                    }
                }
                JsonReader.Token.BEGIN_OBJECT -> readWrappedOrEmptyObject(reader)
                else -> delegate.fromJson(reader)
            }
        }

        override fun toJson(writer: JsonWriter, value: List<Any?>?) {
            if (value == null) {
                writer.nullValue()
            } else {
                delegate.toJson(writer, value)
            }
        }

        private fun readWrappedOrEmptyObject(reader: JsonReader): List<Any?> {
            // Peek first so we pick the right array field before consuming streams of non-target keys.
            var preferredKey: String? = null
            val otherArrayKeys = mutableListOf<String>()
            val peek = reader.peekJson()
            peek.beginObject()
            while (peek.hasNext()) {
                val name = peek.nextName()
                if (peek.peek() == JsonReader.Token.BEGIN_ARRAY) {
                    if (name in PREFERRED_LIST_KEYS && preferredKey == null) {
                        preferredKey = name
                    } else {
                        otherArrayKeys += name
                    }
                }
                peek.skipValue()
            }
            peek.endObject()

            val targetKey = preferredKey ?: otherArrayKeys.singleOrNull()
            var result: List<Any?>? = null
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                if (result == null && targetKey != null && name == targetKey) {
                    result = delegate.fromJson(reader)
                } else {
                    reader.skipValue()
                }
            }
            reader.endObject()
            return result ?: emptyList()
        }
    }

    private companion object {
        val PREFERRED_LIST_KEYS = setOf(
            "list",
            "records",
            "rows",
            "items",
            "data",
            "skus",
            "devices",
            "result",
            "goodsList",
            "skuList",
        )
    }
}
