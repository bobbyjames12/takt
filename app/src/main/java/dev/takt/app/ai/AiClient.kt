package dev.takt.app.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Unified direct HTTP LLM client supporting:
 *  - DeepSeek Direct API (`https://api.deepseek.com/v1/chat/completions`) — DEFAULT
 *  - OpenAI / OpenRouter / Custom OpenAI-compatible APIs
 *  - Anthropic Claude Messages API
 *  - Google Gemini generateContent API
 */
class AiClient {

    private val json = Json { ignoreUnknownKeys = true }
    private val mediaJson = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    companion object {
        /** Enforce HTTPS-only base URLs without embedded credentials before sending API keys. */
        internal fun validateHttpsBaseUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim().trimEnd('/')
            val parsed = trimmed.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Некорректный Base URL API")
            require(parsed.isHttps) { "Base URL должен использовать HTTPS" }
            require(parsed.username.isEmpty() && parsed.password.isEmpty()) {
                "Base URL не должен содержать логин/пароль"
            }
            require(parsed.host.isNotBlank()) { "Пустой хост в Base URL API" }
            return trimmed
        }
    }

    data class ChatMessage(val role: String, val content: String)

    suspend fun complete(
        config: AiProviderConfig,
        systemPrompt: String,
        messages: List<ChatMessage>,
        jsonMode: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        if (!config.isConfigured) {
            return@withContext Result.failure(IllegalStateException("API-ключ не задан в настройках"))
        }
        runCatching {
            when (config.provider.wireFormat) {
                AiProvider.WireFormat.OPENAI_COMPAT -> callOpenAiCompat(config, systemPrompt, messages, jsonMode)
                AiProvider.WireFormat.ANTHROPIC -> callAnthropic(config, systemPrompt, messages)
                AiProvider.WireFormat.GEMINI -> callGemini(config, systemPrompt, messages, jsonMode)
            }
        }
    }

    private fun callOpenAiCompat(
        config: AiProviderConfig,
        systemPrompt: String,
        messages: List<ChatMessage>,
        jsonMode: Boolean
    ): String {
        val baseUrl = validateHttpsBaseUrl(config.baseUrl)
        val url = "$baseUrl/chat/completions"
        val bodyObj = buildJsonObject {
            put("model", JsonPrimitive(config.model))
            put("temperature", JsonPrimitive(0.25))
            if (jsonMode && !config.model.contains("reasoner", ignoreCase = true)) {
                put("response_format", buildJsonObject { put("type", JsonPrimitive("json_object")) })
            }
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", JsonPrimitive("system"))
                    put("content", JsonPrimitive(systemPrompt))
                })
                for (m in messages) {
                    add(buildJsonObject {
                        put("role", JsonPrimitive(m.role))
                        put("content", JsonPrimitive(m.content))
                    })
                }
            })
        }

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(mediaJson))
            .build()

        return http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}: ${raw.take(240)}")
            }
            val parsed = json.parseToJsonElement(raw).jsonObject
            val choices = parsed["choices"]?.jsonArray ?: error("Пустой ответ API")
            val content = choices[0].jsonObject["message"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            content ?: error("Нет текста в ответе API")
        }
    }

    private fun callAnthropic(
        config: AiProviderConfig,
        systemPrompt: String,
        messages: List<ChatMessage>
    ): String {
        val baseUrl = validateHttpsBaseUrl(config.baseUrl)
        val url = "$baseUrl/messages"
        val bodyObj = buildJsonObject {
            put("model", JsonPrimitive(config.model))
            put("max_tokens", JsonPrimitive(1024))
            put("system", JsonPrimitive(systemPrompt))
            put("messages", buildJsonArray {
                for (m in messages) {
                    add(buildJsonObject {
                        put("role", JsonPrimitive(if (m.role == "assistant") "assistant" else "user"))
                        put("content", JsonPrimitive(m.content))
                    })
                }
            })
        }

        val req = Request.Builder()
            .url(url)
            .header("x-api-key", config.apiKey)
            .header("anthropic-version", "2023-06-01")
            .header("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(mediaJson))
            .build()

        return http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}: ${raw.take(240)}")
            val parsed = json.parseToJsonElement(raw).jsonObject
            val contentArr = parsed["content"]?.jsonArray ?: error("Пустой ответ Claude")
            contentArr.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                ?: error("Нет текста в ответе Claude")
        }
    }

    private fun callGemini(
        config: AiProviderConfig,
        systemPrompt: String,
        messages: List<ChatMessage>,
        jsonMode: Boolean
    ): String {
        val baseUrl = validateHttpsBaseUrl(config.baseUrl)
        val url = "$baseUrl/models/${config.model}:generateContent"
        val bodyObj = buildJsonObject {
            put("system_instruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", JsonPrimitive(systemPrompt)) })
                })
            })
            if (jsonMode) {
                put("generationConfig", buildJsonObject {
                    put("responseMimeType", JsonPrimitive("application/json"))
                })
            }
            put("contents", buildJsonArray {
                for (m in messages) {
                    add(buildJsonObject {
                        put("role", JsonPrimitive(if (m.role == "assistant") "model" else "user"))
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", JsonPrimitive(m.content)) })
                        })
                    })
                }
            })
        }

        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", config.apiKey)
            .header("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(mediaJson))
            .build()

        return http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}: ${raw.take(240)}")
            val parsed = json.parseToJsonElement(raw).jsonObject
            val candidates = parsed["candidates"]?.jsonArray ?: error("Пустой ответ Gemini")
            val parts = candidates[0].jsonObject["content"]?.jsonObject?.get("parts")?.jsonArray
            parts?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                ?: error("Нет текста в ответе Gemini")
        }
    }
}
