/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import timber.log.Timber
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object GoogleTranslateService {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun translate(
        text: String,
        targetLanguage: String,
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext Result.failure(Exception("Input text is empty"))

        val lines = text.lines()
        val langCode = when (targetLanguage.lowercase()) {
            "zh-cn", "zh-hans" -> "zh-CN"
            "zh-tw", "zh-hant" -> "zh-TW"
            else -> targetLanguage.lowercase().take(2)
        }

        try {
            val encoded = URLEncoder.encode(text, "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$langCode&dt=t&q=$encoded"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Android; Mobile)")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP error ${response.code}"))
                }
                val body = response.body?.string() ?: ""
                val jsonArray = JSONArray(body)
                val sentencesArray = jsonArray.optJSONArray(0) ?: JSONArray()
                val fullTranslated = StringBuilder()
                for (i in 0 until sentencesArray.length()) {
                    val part = sentencesArray.optJSONArray(i)
                    if (part != null) {
                        fullTranslated.append(part.optString(0, ""))
                    }
                }
                val translatedLines = fullTranslated.toString().lines()

                if (translatedLines.size != lines.size) {
                    val resultLines = mutableListOf<String>()
                    for (line in lines) {
                        if (line.isBlank()) {
                            resultLines.add("")
                        } else {
                            val singleEncoded = URLEncoder.encode(line, "UTF-8")
                            val singleUrl = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$langCode&dt=t&q=$singleEncoded"
                            val lineReq = Request.Builder().url(singleUrl).header("User-Agent", "Mozilla/5.0 (Android; Mobile)").build()
                            client.newCall(lineReq).execute().use { lineRes ->
                                if (lineRes.isSuccessful) {
                                    val lineBody = lineRes.body?.string() ?: ""
                                    val lArray = JSONArray(lineBody)
                                    val sArray = lArray.optJSONArray(0)
                                    val sb = StringBuilder()
                                    if (sArray != null) {
                                        for (j in 0 until sArray.length()) {
                                            sArray.optJSONArray(j)?.let { sb.append(it.optString(0, "")) }
                                        }
                                    }
                                    resultLines.add(sb.toString().trim())
                                } else {
                                    resultLines.add(line)
                                }
                            }
                        }
                    }
                    return@withContext Result.success(resultLines)
                }

                Result.success(translatedLines)
            }
        } catch (e: Exception) {
            Timber.tag("GoogleTranslateService").e(e, "Free Google Translate failed")
            Result.failure(e)
        }
    }
}
