package com.example

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST
import retrofit2.http.Query
import retrofit2.http.Url

private const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/"
private const val GEMINI_MODEL = "gemini-3.5-flash-lite"
private const val GEMINI_FALLBACK_MODEL = "gemini-3-flash-preview"
private const val MAX_INPUT_CHARS = 120_000
private const val MAX_CHAT_CHARS = 20_000
private const val MAX_ATTEMPTS = 3

@Serializable
data class GenerateContentRequest(
    val contents: List<Content>,
    val systemInstruction: Content? = null
)

@Serializable
data class Content(
    val parts: List<Part>
)

@Serializable
data class Part(
    val text: String? = null
)

@Serializable
data class GenerateContentResponse(
    val candidates: List<Candidate>? = null,
    val error: GeminiError? = null
)

@Serializable
data class GeminiError(
    val code: Int? = null,
    val message: String? = null,
    val status: String? = null
)

@Serializable
data class Candidate(
    val content: Content? = null,
    val finishReason: String? = null
)

@Serializable
private data class GeminiErrorEnvelope(val error: GeminiError? = null)

interface GeminiApiService {
    /** The URL is supplied per request so model and API-version fallbacks stay explicit. */
    @POST
    suspend fun generateContent(
        @Url endpoint: String,
        @Query("key") apiKey: String,
        @Body request: GenerateContentRequest
    ): GenerateContentResponse
}

object RetrofitClient {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    val service: GeminiApiService by lazy {
        Retrofit.Builder()
            .baseUrl(GEMINI_BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(GeminiApiService::class.java)
    }

    internal fun decodeError(body: String?): GeminiError? {
        if (body.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<GeminiErrorEnvelope>(body).error }.getOrNull()
    }
}

private class ModelUnavailableException(message: String) : Exception(message)
private class EmptyGeminiResponseException(message: String) : Exception(message)
private class GeminiRequestException(message: String, cause: Throwable? = null) : Exception(message, cause)

private val modelCandidates = listOf(GEMINI_MODEL, GEMINI_FALLBACK_MODEL)
private val apiVersions = listOf("v1beta", "v1")

private fun endpoint(version: String, model: String): String =
    "${GEMINI_BASE_URL}$version/models/$model:generateContent"

private fun isTransient(code: Int): Boolean = code == 408 || code == 429 || code in 500..599

private fun httpErrorMessage(e: HttpException): String {
    val parsed = RetrofitClient.decodeError(e.response()?.errorBody()?.string())
    return parsed?.message?.takeIf { it.isNotBlank() }
        ?: e.message().takeIf { it.isNotBlank() }
        ?: "HTTP ${e.code()}"
}

private fun isModelUnavailable(e: HttpException, message: String): Boolean {
    if (e.code() == 404) return true
    if (e.code() != 400) return false
    val lower = message.lowercase()
    return "model" in lower &&
        ("not found" in lower || "not supported" in lower || "does not exist" in lower)
}

private suspend fun requestWithRetries(
    endpoint: String,
    apiKey: String,
    request: GenerateContentRequest
): GenerateContentResponse {
    var backoffMs = 600L
    var last: Exception? = null

    repeat(MAX_ATTEMPTS) { attempt ->
        try {
            return RetrofitClient.service.generateContent(endpoint, apiKey, request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            if (!isTransient(e.code())) throw e
            last = e
            if (attempt + 1 < MAX_ATTEMPTS) {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(4_000L)
            }
        } catch (e: IOException) {
            last = e
            if (attempt + 1 < MAX_ATTEMPTS) {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(4_000L)
            }
        }
    }

    throw last ?: GeminiRequestException("Сетевой запрос не выполнен")
}

private fun safetyMessage(reason: String): String = when (reason) {
    "RECITATION" -> "Ответ не выдан из-за ограничения на цитирование. Сформулируйте запрос иначе."
    else -> "Ответ заблокирован фильтром безопасности Gemini. Переформулируйте запрос или сократите текст."
}

/** Converts all valid text parts and gives useful messages for blocked/empty responses. */
private fun processGeminiResponse(response: GenerateContentResponse, model: String): String {
    response.error?.message?.let { throw GeminiRequestException(it) }

    var finishReason: String? = null
    for (candidate in response.candidates.orEmpty()) {
        val text = candidate.content?.parts.orEmpty()
            .mapNotNull { it.text }
            .joinToString("\n")
            .trim()
        if (text.isNotBlank()) return text
        finishReason = candidate.finishReason?.uppercase()
        if (finishReason == "SAFETY" || finishReason == "BLOCKED" ||
            finishReason == "PROHIBITED_CONTENT") {
            return safetyMessage(finishReason)
        }
    }

    when (finishReason) {
        "MAX_TOKENS" -> return "Ответ обрезан: модель достигла лимита. Сократите запрос и попробуйте снова."
        "RECITATION" -> return safetyMessage("RECITATION")
    }
    throw EmptyGeminiResponseException("Пустой ответ от модели $model")
}

private suspend fun generateWithFallback(
    request: GenerateContentRequest,
    apiKey: String
): String {
    var lastModelError: Exception? = null

    for (model in modelCandidates) {
        for (version in apiVersions) {
            try {
                val response = requestWithRetries(endpoint(version, model), apiKey, request)
                return processGeminiResponse(response, model)
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpException) {
                val message = httpErrorMessage(e)
                if (isModelUnavailable(e, message)) {
                    lastModelError = ModelUnavailableException(message)
                    continue
                }
                throw GeminiRequestException(message, e)
            } catch (e: EmptyGeminiResponseException) {
                lastModelError = e
                continue
            } catch (e: IOException) {
                throw GeminiRequestException("Сетевой сбой: ${e.message ?: "соединение прервано"}", e)
            } catch (e: GeminiRequestException) {
                throw e
            }
        }
    }

    throw lastModelError ?: EmptyGeminiResponseException("Gemini не вернул содержательный ответ")
}

private fun handleApiError(e: Exception): String = when (e) {
    is ModelUnavailableException ->
        "❌ Доступная модель Gemini не найдена для этого API-ключа. Проверьте доступ к Generative Language API."
    is EmptyGeminiResponseException ->
        "⚠️ Gemini вернул пустой ответ. Попробуйте сократить запрос или повторить его."
    is GeminiRequestException -> "❌ ${e.message ?: "Ошибка Gemini API"}"
    is HttpException -> when (e.code()) {
        400 -> "❌ Ошибка 400: ${httpErrorMessage(e)}"
        401 -> "❌ Ошибка 401: неверный API-ключ Gemini."
        403 -> "❌ Ошибка 403: доступ запрещён или исчерпана квота Gemini."
        429 -> "❌ Ошибка 429: превышен лимит запросов. Попробуйте позже."
        in 500..599 -> "❌ Сервер Gemini временно недоступен (${e.code()}). Попробуйте позже."
        else -> "❌ HTTP ошибка ${e.code()}: ${httpErrorMessage(e)}"
    }
    is UnknownHostException -> "❌ Нет подключения к интернету."
    is SocketTimeoutException -> "❌ Превышено время ожидания. Проверьте соединение."
    is IOException -> "❌ Сетевая ошибка. Проверьте соединение и повторите попытку."
    else -> "❌ Ошибка: ${e.localizedMessage ?: e.message ?: "неизвестная ошибка"}"
}

private suspend fun runGemini(request: GenerateContentRequest, apiKey: String): String {
    val key = apiKey.trim()
    if (key.isBlank()) return "⚠️ Пожалуйста, введите API-ключ Gemini в разделе ИИ."
    return try {
        generateWithFallback(request, key)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        handleApiError(e)
    }
}

suspend fun analyzeErrorLog(logText: String, apiKey: String): String = withContext(Dispatchers.IO) {
    val log = logText.takeLast(MAX_INPUT_CHARS)
    runGemini(
        request = GenerateContentRequest(
            contents = listOf(Content(parts = listOf(Part(
                text = "Проанализируй следующий лог ошибок. Объясни причину и предложи конкретные шаги по исправлению:\n\n$log"
            )))),
            systemInstruction = Content(parts = listOf(Part(
                text = "Ты эксперт по Android и Linux системам. Анализируй логи, чётко указывай причину " +
                    "ошибки и давай пошаговые инструкции по исправлению. Отвечай на русском языке."
            )))
        ),
        apiKey = apiKey
    )
}

suspend fun chatWithGemini(message: String, apiKey: String): String = withContext(Dispatchers.IO) {
    val prompt = message.trim().take(MAX_CHAT_CHARS)
    if (prompt.isBlank()) return@withContext "⚠️ Введите вопрос для Gemini."
    runGemini(
        request = GenerateContentRequest(
            contents = listOf(Content(parts = listOf(Part(text = prompt)))),
            systemInstruction = Content(parts = listOf(Part(
                text = "Ты ассистент-эксперт по Android, Linux и root-системам. Помогай разбираться " +
                    "в командах терминала, системных настройках и устранении неполадок. Отвечай кратко, " +
                    "ясно и по делу на русском языке."
            )))
        ),
        apiKey = apiKey
    )
}
