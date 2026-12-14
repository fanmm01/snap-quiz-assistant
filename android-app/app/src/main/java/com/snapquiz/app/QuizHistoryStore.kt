package com.snapquiz.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

data class HistoryRecord(
    val id: Long,
    val createdAt: Long,
    val updatedAt: Long,
    val providerName: String,
    val modelId: String,
    val modelLabel: String,
    val question: String,
    val answer: String,
    val explanation: String,
    val followupCount: Int,
    val thumbnailPath: String,
    val bridgeRef: String,
    val isAutoMode: Boolean,
    val isStarred: Boolean,
    val initialAnswer: String = "",
    val turnsJson: String = "",
    val forkedFromId: Long = 0L,
    val forkLabel: String = ""
)

class QuizHistoryStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    private val appContext = context.applicationContext
    private val thumbsDir: File by lazy {
        File(appContext.filesDir, "history_thumbs").apply { mkdirs() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                provider_name TEXT NOT NULL,
                model_id TEXT NOT NULL,
                model_label TEXT NOT NULL,
                question TEXT NOT NULL,
                answer TEXT NOT NULL,
                explanation TEXT NOT NULL,
                followup_count INTEGER NOT NULL DEFAULT 0,
                thumbnail_path TEXT NOT NULL DEFAULT '',
                bridge_ref TEXT NOT NULL DEFAULT '',
                is_auto INTEGER NOT NULL DEFAULT 0,
                is_starred INTEGER NOT NULL DEFAULT 0,
                initial_answer TEXT NOT NULL DEFAULT '',
                turns_json TEXT NOT NULL DEFAULT '',
                forked_from_id INTEGER NOT NULL DEFAULT 0,
                fork_label TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_history_updated ON $TABLE(updated_at DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            ensureColumn(db, "initial_answer", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "turns_json", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "forked_from_id", "INTEGER NOT NULL DEFAULT 0")
            ensureColumn(db, "fork_label", "TEXT NOT NULL DEFAULT ''")
            try {
                db.execSQL("UPDATE $TABLE SET initial_answer = answer WHERE initial_answer = '' AND followup_count = 0")
            } catch (_: Throwable) {
            }
        }
    }

    private fun ensureColumn(db: SQLiteDatabase, name: String, definition: String) {
        val existing = HashSet<String>()
        db.rawQuery("PRAGMA table_info($TABLE)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0) existing.add(c.getString(nameIdx))
            }
        }
        if (!existing.contains(name)) {
            db.execSQL("ALTER TABLE $TABLE ADD COLUMN $name $definition")
        }
    }

    fun insertRecord(
        providerName: String,
        modelId: String,
        modelLabel: String,
        question: String,
        answer: String,
        explanation: String,
        firstImageJpeg: ByteArray?,
        bridgeRef: String,
        isAutoMode: Boolean,
        turnsJson: String = ""
    ): Long {
        val now = System.currentTimeMillis()
        val thumbPath = saveThumbnail(firstImageJpeg)
        val effTurnsJson = turnsJson.ifBlank {
            HistoryThreadCodec.serializeTurns(
                listOf(
                    HistoryTurn(
                        turnIndex = 0,
                        kindLabel = "首轮",
                        modelId = modelId,
                        modelLabel = modelLabel,
                        userText = "",
                        addedQuestion = HistoryThreadCodec.extractBaseQuestion(question),
                        answer = answer,
                        explanation = explanation,
                        createdAt = now,
                        bridgeRef = bridgeRef
                    )
                )
            )
        }
        val cv = ContentValues().apply {
            put("created_at", now)
            put("updated_at", now)
            put("provider_name", providerName)
            put("model_id", modelId)
            put("model_label", modelLabel)
            put("question", question)
            put("answer", answer)
            put("explanation", explanation)
            put("followup_count", 0)
            put("thumbnail_path", thumbPath)
            put("bridge_ref", bridgeRef)
            put("is_auto", if (isAutoMode) 1 else 0)
            put("is_starred", 0)
            put("initial_answer", answer)
            put("turns_json", effTurnsJson)
            put("forked_from_id", 0L)
            put("fork_label", "")
        }
        val id = writableDatabase.insert(TABLE, null, cv)
        pruneOldRecords()
        return id
    }

    fun updateFollowup(
        recordId: Long,
        latestAnswer: String,
        combinedExplanation: String,
        updatedQuestion: String,
        followupCount: Int,
        bridgeRef: String,
        turnsJson: String = ""
    ) {
        if (recordId <= 0L) return
        val cv = ContentValues().apply {
            put("updated_at", System.currentTimeMillis())
            put("answer", latestAnswer)
            put("explanation", combinedExplanation)
            if (updatedQuestion.isNotBlank()) {
                put("question", updatedQuestion)
            }
            put("followup_count", followupCount)
            if (bridgeRef.isNotBlank()) {
                put("bridge_ref", bridgeRef)
            }
            if (turnsJson.isNotBlank()) {
                put("turns_json", turnsJson)
            }
        }
        writableDatabase.update(TABLE, cv, "id = ?", arrayOf(recordId.toString()))
    }

    fun replaceTurns(
        recordId: Long,
        turns: List<HistoryTurn>,
        baseQuestion: String,
        fallbackInitialAnswer: String = "",
        bridgeRef: String = ""
    ): HistoryRecord? {
        if (recordId <= 0L || turns.isEmpty()) return null
        val mat = HistoryThreadCodec.materialize(
            turns = turns,
            baseQuestion = baseQuestion,
            fallbackInitialAnswer = fallbackInitialAnswer
        )
        val cv = ContentValues().apply {
            put("updated_at", System.currentTimeMillis())
            put("answer", mat.latestAnswer)
            put("explanation", mat.combinedExplanation)
            put("question", mat.mergedQuestion)
            put("followup_count", mat.followupCount)
            put("turns_json", mat.turnsJson)
            val initAns = turns.firstOrNull()?.answer?.trim().orEmpty()
            if (initAns.isNotEmpty()) {
                put("initial_answer", initAns)
            }
            if (bridgeRef.isNotBlank()) {
                put("bridge_ref", bridgeRef)
            }
        }
        writableDatabase.update(TABLE, cv, "id = ?", arrayOf(recordId.toString()))
        return getById(recordId)
    }

    fun forkRecord(source: HistoryRecord, inclusiveTurnIndex: Int): HistoryRecord? {
        val resolved = HistoryThreadCodec.resolveTurns(source)
        if (resolved.isEmpty()) return null
        val clampedIdx = inclusiveTurnIndex.coerceIn(0, resolved.lastIndex)
        val forkedTurns = HistoryThreadCodec.forkAtTurn(resolved, clampedIdx)
        val fallbackInitAns = source.initialAnswer.ifBlank {
            forkedTurns.firstOrNull()?.answer?.ifBlank { source.answer }.orEmpty()
        }
        val mat = HistoryThreadCodec.materialize(
            turns = forkedTurns,
            baseQuestion = HistoryThreadCodec.extractBaseQuestion(source.question),
            fallbackInitialAnswer = fallbackInitAns
        )
        val now = System.currentTimeMillis()
        val copiedThumb = copyThumbnailFile(source.thumbnailPath)
        val branchPoint = if (clampedIdx == 0) "首轮" else "追问#$clampedIdx"
        val forkLbl = "分支自 #${source.id} · $branchPoint"
        val cv = ContentValues().apply {
            put("created_at", now)
            put("updated_at", now)
            put("provider_name", source.providerName)
            put("model_id", source.modelId)
            put("model_label", source.modelLabel)
            put("question", mat.mergedQuestion)
            put("answer", mat.latestAnswer)
            put("explanation", mat.combinedExplanation)
            put("followup_count", mat.followupCount)
            put("thumbnail_path", copiedThumb)
            put("bridge_ref", source.bridgeRef)
            put("is_auto", if (source.isAutoMode) 1 else 0)
            put("is_starred", 0)
            put("initial_answer", forkedTurns.firstOrNull()?.answer?.ifBlank { fallbackInitAns }.orEmpty())
            put("turns_json", mat.turnsJson)
            put("forked_from_id", source.id)
            put("fork_label", forkLbl)
        }
        val newId = writableDatabase.insert(TABLE, null, cv)
        if (newId <= 0L) return null
        pruneOldRecords()
        return getById(newId)
    }

    private fun copyThumbnailFile(srcPath: String): String {
        if (srcPath.isBlank()) return ""
        val src = File(srcPath)
        if (!src.isFile) return ""
        return try {
            val dst = File(thumbsDir, "th_fork_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.jpg")
            src.copyTo(dst, overwrite = true)
            dst.absolutePath
        } catch (_: Throwable) {
            ""
        }
    }

    fun getById(id: Long): HistoryRecord? {
        if (id <= 0L) return null
        readableDatabase.query(
            TABLE,
            null,
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null,
            "1"
        ).use { c ->
            if (!c.moveToFirst()) return null
            return readRecord(c)
        }
    }

    fun distinctModelLabels(limit: Int = 40): List<String> {
        val out = ArrayList<String>()
        readableDatabase.rawQuery(
            "SELECT DISTINCT model_label FROM $TABLE WHERE model_label != '' ORDER BY updated_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val lbl = c.getString(0)?.trim().orEmpty()
                if (lbl.isNotEmpty() && !out.contains(lbl)) {
                    out.add(lbl)
                }
            }
        }
        return out
    }

    fun query(
        keyword: String = "",
        starredOnly: Boolean = false,
        hasFollowupOnly: Boolean = false,
        autoModeOnly: Boolean = false,
        sinceTimestampMs: Long = 0L,
        modelFilter: String = "",
        limit: Int = 300
    ): List<HistoryRecord> {
        val whereParts = ArrayList<String>()
        val args = ArrayList<String>()
        if (starredOnly) {
            whereParts.add("is_starred = 1")
        }
        if (hasFollowupOnly) {
            whereParts.add("followup_count > 0")
        }
        if (autoModeOnly) {
            whereParts.add("is_auto = 1")
        }
        if (sinceTimestampMs > 0L) {
            whereParts.add("updated_at >= ?")
            args.add(sinceTimestampMs.toString())
        }
        val mf = modelFilter.trim()
        if (mf.isNotEmpty()) {
            whereParts.add("model_label = ?")
            args.add(mf)
        }
        val tokens = HistoryQueryHelper.tokenizeKeywords(keyword)
        for (tok in tokens) {
            whereParts.add(
                "(question LIKE ? OR answer LIKE ? OR explanation LIKE ? OR model_label LIKE ? OR provider_name LIKE ? OR bridge_ref LIKE ?)"
            )
            val pat = "%$tok%"
            repeat(6) { args.add(pat) }
        }
        val selection = if (whereParts.isEmpty()) null else whereParts.joinToString(" AND ")
        val out = ArrayList<HistoryRecord>()
        readableDatabase.query(
            TABLE,
            null,
            selection,
            if (args.isEmpty()) null else args.toTypedArray(),
            null,
            null,
            "updated_at DESC",
            limit.toString()
        ).use { c ->
            while (c.moveToNext()) {
                out.add(readRecord(c))
            }
        }
        return out
    }

    private fun readRecord(c: android.database.Cursor): HistoryRecord {
        fun optStr(col: String): String {
            val idx = c.getColumnIndex(col)
            return if (idx >= 0 && !c.isNull(idx)) c.getString(idx).orEmpty() else ""
        }
        fun optLong(col: String): Long {
            val idx = c.getColumnIndex(col)
            return if (idx >= 0 && !c.isNull(idx)) c.getLong(idx) else 0L
        }
        return HistoryRecord(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
            providerName = c.getString(c.getColumnIndexOrThrow("provider_name")),
            modelId = c.getString(c.getColumnIndexOrThrow("model_id")),
            modelLabel = c.getString(c.getColumnIndexOrThrow("model_label")),
            question = c.getString(c.getColumnIndexOrThrow("question")),
            answer = c.getString(c.getColumnIndexOrThrow("answer")),
            explanation = c.getString(c.getColumnIndexOrThrow("explanation")),
            followupCount = c.getInt(c.getColumnIndexOrThrow("followup_count")),
            thumbnailPath = c.getString(c.getColumnIndexOrThrow("thumbnail_path")),
            bridgeRef = c.getString(c.getColumnIndexOrThrow("bridge_ref")),
            isAutoMode = c.getInt(c.getColumnIndexOrThrow("is_auto")) == 1,
            isStarred = c.getInt(c.getColumnIndexOrThrow("is_starred")) == 1,
            initialAnswer = optStr("initial_answer"),
            turnsJson = optStr("turns_json"),
            forkedFromId = optLong("forked_from_id"),
            forkLabel = optStr("fork_label")
        )
    }

    fun toggleStar(id: Long): Boolean {
        var newStar = false
        readableDatabase.rawQuery("SELECT is_starred FROM $TABLE WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) {
                newStar = c.getInt(0) == 0
            }
        }
        val cv = ContentValues().apply { put("is_starred", if (newStar) 1 else 0) }
        writableDatabase.update(TABLE, cv, "id = ?", arrayOf(id.toString()))
        return newStar
    }

    fun deleteById(id: Long) {
        var thumb = ""
        readableDatabase.rawQuery("SELECT thumbnail_path FROM $TABLE WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) thumb = c.getString(0).orEmpty()
        }
        writableDatabase.delete(TABLE, "id = ?", arrayOf(id.toString()))
        if (thumb.isNotBlank()) {
            try { File(thumb).delete() } catch (_: Throwable) {}
        }
    }

    fun clearAll() {
        writableDatabase.delete(TABLE, null, null)
        thumbsDir.listFiles()?.forEach { f ->
            try { f.delete() } catch (_: Throwable) {}
        }
    }

    fun count(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun exportMarkdown(records: List<HistoryRecord>): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        val sb = StringBuilder()
        sb.append("# SnapQuiz 历史搜题记录（共 ").append(records.size).append(" 题）\n\n")
        records.forEachIndexed { idx, r ->
            val star = if (r.isStarred) " ★" else ""
            val auto = if (r.isAutoMode) " · 全自动" else ""
            sb.append("## 第 ").append(idx + 1).append(" 题").append(star)
                .append(" | ").append(fmt.format(Date(r.createdAt)))
                .append(" | ").append(r.providerName).append(" / ").append(r.modelLabel).append(auto)
                .append("\n\n")
            if (r.question.isNotBlank()) {
                sb.append("【题目】\n").append(r.question).append("\n\n")
            }
            sb.append("【答案】\n").append(r.answer.ifBlank { "（无）" }).append("\n\n")
            sb.append("【解析】\n").append(r.explanation.ifBlank { "（无）" }).append("\n\n---\n\n")
        }
        return sb.toString()
    }

    private fun saveThumbnail(jpegBytes: ByteArray?): String {
        if (jpegBytes == null || jpegBytes.isEmpty()) return ""
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
            val maxDim = max(bounds.outWidth, bounds.outHeight)
            if (maxDim <= 0) return ""
            var sample = 1
            while (maxDim / (sample * 2) >= 320) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return ""
            val curMax = max(decoded.width, decoded.height)
            val thumb = if (curMax > 320) {
                val ratio = 320f / curMax.toFloat()
                val nw = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                val nh = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, nw, nh, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }
            val file = File(thumbsDir, "th_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.jpg")
            FileOutputStream(file).use { fos ->
                thumb.compress(Bitmap.CompressFormat.JPEG, 72, fos)
            }
            thumb.recycle()
            file.absolutePath
        } catch (_: Throwable) {
            ""
        }
    }

    private fun pruneOldRecords() {
        try {
            val db = writableDatabase
            // Keep up to MAX_RECORDS total (never auto-prune starred records first)
            val victimIds = ArrayList<Pair<Long, String>>()
            db.rawQuery(
                "SELECT id, thumbnail_path FROM $TABLE WHERE is_starred = 0 ORDER BY updated_at DESC LIMIT -1 OFFSET $MAX_RECORDS",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    victimIds.add(c.getLong(0) to c.getString(1).orEmpty())
                }
            }
            for ((vid, tpath) in victimIds) {
                db.delete(TABLE, "id = ?", arrayOf(vid.toString()))
                if (tpath.isNotBlank()) {
                    try { File(tpath).delete() } catch (_: Throwable) {}
                }
            }
            // Cap thumbnail files to MAX_THUMBS
            val files = thumbsDir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
            if (files.size > MAX_THUMBS) {
                for (old in files.drop(MAX_THUMBS)) {
                    try { old.delete() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val DB_NAME = "snapquiz_history.db"
        private const val DB_VERSION = 2
        private const val TABLE = "quiz_history"
        private const val MAX_RECORDS = 500
        private const val MAX_THUMBS = 200
    }
}
