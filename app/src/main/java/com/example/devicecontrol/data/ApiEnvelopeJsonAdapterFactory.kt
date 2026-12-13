package com.example.devicecontrol.data

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type

/**
 * Inspects `code`/`msg`/`message` on [ApiEnvelope] before deserializing `data`, so business errors
 * that return `"data": {}` or mismatched placeholders surface the real server message instead of
 * failing with a Moshi type error at `$.data`.
 */
class ApiEnvelopeJsonAdapterFactory : JsonAdapter.Factory {
    override fun create(
        type: Type,
        annotations: Set<Annotation>,
        moshi: Moshi,
    ): JsonAdapter<*>? {
        if (annotations.isNotEmpty()) return null
        if (Types.getRawType(type) != ApiEnvelope::class.java || type !is ParameterizedType) return null

        val dataType = type.actualTypeArguments[0]
        val rawDataType = Types.getRawType(dataType)
        val dataAdapter = moshi.adapter<Any>(dataType)
        val expectsCollection = List::class.java.isAssignableFrom(rawDataType) ||
            Collection::class.java.isAssignableFrom(rawDataType)
        val allowsNonObjectData = expectsCollection ||
            rawDataType == EmptyData::class.java ||
            rawDataType == String::class.java ||
            rawDataType == Any::class.java

        return Adapter(
            dataAdapter = dataAdapter,
            allowsNonObjectData = allowsNonObjectData,
        )
    }

    private class Adapter(
        private val dataAdapter: JsonAdapter<Any>,
        private val allowsNonObjectData: Boolean,
    ) : JsonAdapter<ApiEnvelope<Any>>() {
        override fun fromJson(reader: JsonReader): ApiEnvelope<Any>? {
            if (reader.peek() == JsonReader.Token.NULL) {
                return reader.nextNull()
            }

            // Read status/message first regardless of field order in JSON.
            var code: Int? = null
            var msg: String? = null
            var message: String? = null
            val peek = reader.peekJson()
            peek.beginObject()
            while (peek.hasNext()) {
                when (peek.nextName()) {
                    "code" -> code = readIntOrNull(peek)
                    "msg" -> msg = readStringOrNull(peek)
                    "message" -> message = readStringOrNull(peek)
                    else -> peek.skipValue()
                }
            }
            peek.endObject()

            val shouldParseData = ApiEnvelope.isSuccessCode(code)
            var parsedData: Any? = null

            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "data" -> {
                        val token = reader.peek()
                        val skipNonObjectMismatch = !allowsNonObjectData && token != JsonReader.Token.BEGIN_OBJECT
                        if (!shouldParseData || token == JsonReader.Token.NULL || skipNonObjectMismatch) {
                            reader.skipValue()
                        } else {
                            parsedData = dataAdapter.fromJson(reader)
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()

            return ApiEnvelope(
                code = code,
                msg = msg,
                message = message,
                data = parsedData,
            )
        }

        override fun toJson(writer: JsonWriter, value: ApiEnvelope<Any>?) {
            if (value == null) {
                writer.nullValue()
                return
            }
            writer.beginObject()
            writer.name("code").value(value.code)
            writer.name("msg").value(value.msg)
            writer.name("message").value(value.message)
            writer.name("data")
            dataAdapter.toJson(writer, value.data)
            writer.endObject()
        }

        private fun readIntOrNull(reader: JsonReader): Int? {
            return when (reader.peek()) {
                JsonReader.Token.NULL -> reader.nextNull()
                JsonReader.Token.NUMBER -> {
                    val raw = reader.nextString().trim()
                    raw.toIntOrNull() ?: raw.toDoubleOrNull()?.toInt()
                }
                JsonReader.Token.STRING -> reader.nextString().trim().toIntOrNull()
                else -> {
                    reader.skipValue()
                    null
                }
            }
        }

        private fun readStringOrNull(reader: JsonReader): String? {
            return when (reader.peek()) {
                JsonReader.Token.NULL -> reader.nextNull()
                JsonReader.Token.STRING, JsonReader.Token.NUMBER -> reader.nextString()
                JsonReader.Token.BOOLEAN -> reader.nextBoolean().toString()
                else -> {
                    reader.skipValue()
                    null
                }
            }
        }
    }
}
