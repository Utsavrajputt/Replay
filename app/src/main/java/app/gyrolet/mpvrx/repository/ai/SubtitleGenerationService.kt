/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.repository.ai

import android.content.Context
import app.gyrolet.mpvrx.utils.logging.Log
import app.gyrolet.mpvrx.preferences.AiPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** Full-file SRT subtitles or LRC lyrics through Gemini speech-to-text. On-device generation lives in [Tiny]. */
class SubtitleGenerationService(
  context: Context,
  private val preferences: AiPreferences,
  private val geminiClient: GeminiClient,
) {
  companion object {
    // Gemini has word timestamps and tight request quotas, so it gets long chunks, a few at a time.
    private const val CHUNK_DURATION_MS = 120_000L
    private const val CHUNK_STEP_MS = CHUNK_DURATION_MS - 2_000L
    private const val PARALLEL_CHUNKS = 2
    private val RATE_LIMIT_WAITS_MS = longArrayOf(5_000L, 20_000L, 40_000L)
  }

  private val audioExtractor = RealtimeAudioChunkExtractor(context)

  /** [onProgress] receives the finished and total chunk counts, starting at zero. */
  internal suspend fun generateSubtitles(
    mediaInput: RealtimeMediaInput,
    videoDurationMs: Long,
    lyrics: Boolean,
    onProgress: (done: Int, total: Int) -> Unit,
  ): String =
    withContext(Dispatchers.IO) {
      require(videoDurationMs > 0L) { "Video duration is unavailable" }
      val totalChunks = ((videoDurationMs + CHUNK_STEP_MS - 1) / CHUNK_STEP_MS).toInt()
      val segments = mutableListOf<SpeechSegment>()
      // One decoder at a time: some devices have very few.
      val extraction = Mutex()
      val completed = AtomicInteger()
      // Lyrics get a second pass over the same chunks.
      val totalSteps = if (lyrics) totalChunks * 2 else totalChunks
      onProgress(0, totalSteps)

      (0 until totalChunks).chunked(PARALLEL_CHUNKS).forEach { batch ->
        val transcripts =
          coroutineScope {
            batch
              .map { index ->
                async {
                  val startMs = index * CHUNK_STEP_MS
                  val endMs = (startMs + CHUNK_DURATION_MS).coerceAtMost(videoDurationMs)
                  val audio = extraction.withLock { audioExtractor.extract(mediaInput, startMs, endMs) }
                  try {
                    val transcript =
                      transcribeWithRetry(audio).getOrElse { error ->
                        throw IllegalStateException(
                          "Transcription failed for chunk ${index + 1}/$totalChunks: ${error.message}",
                          error,
                        )
                      }
                    onProgress(completed.incrementAndGet(), totalSteps)
                    transcript
                  } finally {
                    audio.delete()
                  }
                }
              }.awaitAll()
          }

        batch.zip(transcripts).forEach { (index, transcript) ->
          val startMs = index * CHUNK_STEP_MS
          val endMs = (startMs + CHUNK_DURATION_MS).coerceAtMost(videoDurationMs)
          val relative =
            transcript.segments.ifEmpty {
              if (transcript.text.isBlank()) {
                emptyList()
              } else {
                listOf(SpeechSegment(0L, endMs - startMs, transcript.text.trim()))
              }
            }
          val previousEndMs = segments.lastOrNull()?.endMs ?: 0L
          // With word timestamps, a cue mostly covered by the last chunk is a repeat.
          segments +=
            relative
              .map { segment ->
                SpeechSegment(
                  startMs + segment.startMs,
                  startMs + segment.endMs,
                  segment.text,
                  segment.words.map { it.copy(startMs = startMs + it.startMs, endMs = startMs + it.endMs) },
                )
              }
              .filter { (it.startMs + it.endMs) / 2 > previousEndMs }
          segments.sortBy { it.startMs }
          deduplicateSegments(segments)
        }
      }

      check(segments.isNotEmpty()) { "No speech detected" }
      if (!lyrics) return@withContext toSrt(segments)
      val song = segments.joinToString("\n") { it.text }
      for (index in 0 until totalChunks) {
        val startMs = index * CHUNK_STEP_MS
        val endMs = (startMs + CHUNK_DURATION_MS).coerceAtMost(videoDurationMs)
        val owned = segments.indices.filter { segments[it].startMs / CHUNK_STEP_MS == index.toLong() }
        if (owned.isNotEmpty()) {
          val audio = audioExtractor.extract(mediaInput, startMs, endMs)
          try {
            // A failed second pass keeps the plain transcript rather than losing the job.
            withRateLimitRetry {
              geminiClient.refineLyrics(preferences.geminiApiKey.get(), audio, song, owned.map { segments[it].text })
            }.onSuccess { lines ->
              owned.zip(lines).forEach { (position, line) -> segments[position] = rewrite(segments[position], line) }
            }.onFailure { Log.w("SubtitleGeneration", "Lyrics refinement failed: ${it.message}") }
          } finally {
            audio.delete()
          }
        }
        onProgress(completed.incrementAndGet(), totalSteps)
      }
      toLrc(segments)
    }

  /** Moves the word timings onto the rewritten text; without a one-to-one match the line keeps none. */
  private fun rewrite(
    segment: SpeechSegment,
    line: String,
  ): SpeechSegment {
    val text = line.trim().replace('\n', ' ')
    if (text.isEmpty()) return segment
    val tokens = text.split(Regex("\\s+"))
    val words =
      if (tokens.size == segment.words.size) {
        segment.words.zip(tokens).map { (word, token) -> word.copy(text = token) }
      } else {
        emptyList()
      }
    return SpeechSegment(segment.startMs, segment.endMs, text, words)
  }

  private suspend fun transcribeWithRetry(audioFile: File): Result<SpeechTranscript> =
    withRateLimitRetry { transcribe(audioFile) }

  /** Parallel requests hit per-minute limits sooner, so a rate-limited request waits and tries again. */
  private suspend fun <T> withRateLimitRetry(request: suspend () -> Result<T>): Result<T> {
    var result = request()
    for (waitMs in RATE_LIMIT_WAITS_MS) {
      val message = result.exceptionOrNull()?.message ?: break
      if ("429" !in message) break
      delay(waitMs)
      result = request()
    }
    return result
  }

  private suspend fun transcribe(audioFile: File): Result<SpeechTranscript> {
    check(preferences.enabled.get()) { "Online AI is turned off" }
    val key = preferences.geminiApiKey.get()
    check(key.isNotBlank()) { "Gemini API key is not configured" }
    // No language hint: Gemini detects the spoken language itself.
    return geminiClient.transcribe(key, audioFile, null, preferences.geminiSttModel.get())
  }

  private fun deduplicateSegments(segments: MutableList<SpeechSegment>) {
    var i = 0
    while (i < segments.size - 1) {
      val current = segments[i]
      val next = segments[i + 1]
      if (current.endMs >= next.startMs && current.text == next.text) {
        segments.removeAt(i + 1)
      } else {
        i++
      }
    }
  }

  private fun toSrt(segments: List<SpeechSegment>): String =
    segments
      .mapIndexed { index, segment ->
        "${index + 1}\n${formatSrtTime(segment.startMs)} --> ${formatSrtTime(segment.endMs)}\n${segment.text.trim()}"
      }.joinToString("\n\n")

  private fun toLrc(segments: List<SpeechSegment>): String =
    segments.joinToString("\n") { segment ->
      "[${lrcTime(segment.startMs)}]" +
        if (segment.words.isEmpty()) {
          segment.text.trim().replace('\n', ' ')
        } else {
          buildString {
            segment.words.forEachIndexed { index, word ->
              val unspaced =
                index > 0 &&
                  GeminiTranscriptParser.isUnspaced(segment.words[index - 1].text.last()) &&
                  GeminiTranscriptParser.isUnspaced(word.text.first())
              if (index > 0 && !unspaced) append(' ')
              append('<').append(lrcTime(word.startMs)).append('>').append(word.text)
            }
            // A trailing empty tag marks when the line stops being sung.
            append('<').append(lrcTime(segment.endMs)).append('>')
          }
        }
    }

  private fun lrcTime(ms: Long): String {
    val centis = ms / 10
    return "%02d:%02d.%02d".format(Locale.ROOT, centis / 6000, centis / 100 % 60, centis % 100)
  }

  private fun formatSrtTime(ms: Long): String {
    val hours = ms / 3_600_000
    val minutes = (ms % 3_600_000) / 60_000
    val seconds = (ms % 60_000) / 1000
    val millis = ms % 1000
    return "%02d:%02d:%02d,%03d".format(hours, minutes, seconds, millis)
  }

}
