package com.snapquiz.app

import java.util.concurrent.atomic.AtomicLong

/**
 * In-process payload handoff for TextSelectActivity to eliminate Android Binder
 * TransactionTooLargeException when opening ultra-long answers or multi-turn
 * follow-up threads (tens/hundreds of KB of text).
 */
object TextSelectPayloadHolder {

    data class Payload(
        val answer: String,
        val explanation: String,
        val question: String,
        val focusSection: String
    )

    private const val MAX_ENTRIES = 4
    const val SAFE_FALLBACK_MAX_CHARS = 4096

    private val nextId = AtomicLong(1L)
    private val cache = LinkedHashMap<Long, Payload>(8, 0.75f, false)

    @Synchronized
    fun put(
        answer: String,
        explanation: String,
        question: String,
        focusSection: String
    ): Long {
        val id = nextId.getAndIncrement()
        cache[id] = Payload(
            answer = answer,
            explanation = explanation,
            question = question,
            focusSection = focusSection
        )
        while (cache.size > MAX_ENTRIES) {
            val oldestKey = cache.keys.firstOrNull() ?: break
            cache.remove(oldestKey)
        }
        return id
    }

    @Synchronized
    fun peek(id: Long): Payload? {
        if (id <= 0L) return null
        return cache[id]
    }

    @Synchronized
    fun clear() {
        cache.clear()
    }

    fun buildSafeIntentFallback(text: String, maxChars: Int = SAFE_FALLBACK_MAX_CHARS): String {
        val limit = maxChars.coerceAtLeast(64)
        if (text.length <= limit) return text
        return text.substring(0, limit) + "\n…（内容过长，已通过进程内安全通道传递全文）"
    }
}
