package dev.stahlnecker.diarize.app.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.StatFs
import dev.stahlnecker.diarize.core.model.RecordingDto
import dev.stahlnecker.diarize.core.model.SpeakerDto
import dev.stahlnecker.diarize.core.model.StoredSegment
import dev.stahlnecker.diarize.core.model.StoredSpeaker
import dev.stahlnecker.diarize.core.model.StoredToken
import dev.stahlnecker.diarize.core.model.WireJson
import dev.stahlnecker.diarize.core.ports.ArchiveStore
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.UUID

class SqliteArchiveStore(context: Context) : ArchiveStore {
    private val archiveDir: File = File(context.filesDir, "archive").apply { mkdirs() }
    private val dbHelper = DbHelper(context.applicationContext)

    override fun instanceId(): String {
        val db = dbHelper.writableDatabase
        db.rawQuery("SELECT val FROM meta WHERE key = 'instance_id'", null).use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        val fresh = UUID.randomUUID().toString()
        val cv = ContentValues().apply {
            put("key", "instance_id")
            put("val", fresh)
        }
        db.insertWithOnConflict("meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        return fresh
    }

    override fun archivePath(): String = archiveDir.absolutePath

    override fun freeBytes(): Long = try {
        StatFs(archiveDir.absolutePath).availableBytes
    } catch (_: Throwable) {
        0L
    }

    override fun audioFileFor(recordingId: String): File =
        File(File(archiveDir, "recordings/$recordingId"), "mix.wav")

    override fun allowedOrigins(): Set<String> {
        val db = dbHelper.readableDatabase
        val out = linkedSetOf<String>()
        db.rawQuery("SELECT origin FROM allowed_origins ORDER BY origin", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    override fun setAllowedOrigins(origins: Set<String>) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.delete("allowed_origins", null, null)
            for (o in origins.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }) {
                val cv = ContentValues().apply { put("origin", o) }
                db.insertWithOnConflict("allowed_origins", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun listTokens(): List<StoredToken> {
        val db = dbHelper.readableDatabase
        val out = mutableListOf<StoredToken>()
        db.rawQuery(
            "SELECT token_id, token_hash, client_name, origin, created_at, last_used_at FROM tokens ORDER BY created_at",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    StoredToken(
                        tokenId = c.getString(0),
                        tokenHashHex = c.getString(1),
                        clientName = c.getString(2),
                        origin = if (c.isNull(3)) null else c.getString(3),
                        createdAt = c.getString(4),
                        lastUsedAt = c.getString(5),
                    ),
                )
            }
        }
        return out
    }

    override fun findTokenByHash(hashHex: String): StoredToken? {
        val db = dbHelper.readableDatabase
        db.rawQuery(
            "SELECT token_id, token_hash, client_name, origin, created_at, last_used_at FROM tokens WHERE token_hash = ? LIMIT 1",
            arrayOf(hashHex),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return StoredToken(
                tokenId = c.getString(0),
                tokenHashHex = c.getString(1),
                clientName = c.getString(2),
                origin = if (c.isNull(3)) null else c.getString(3),
                createdAt = c.getString(4),
                lastUsedAt = c.getString(5),
            )
        }
    }

    override fun saveToken(token: StoredToken) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("token_id", token.tokenId)
            put("token_hash", token.tokenHashHex)
            put("client_name", token.clientName)
            put("origin", token.origin)
            put("created_at", token.createdAt)
            put("last_used_at", token.lastUsedAt)
        }
        db.insertWithOnConflict("tokens", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun touchToken(tokenId: String, usedAtIso: String) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply { put("last_used_at", usedAtIso) }
        db.update("tokens", cv, "token_id = ?", arrayOf(tokenId))
    }

    override fun deleteToken(tokenId: String): Boolean {
        val db = dbHelper.writableDatabase
        return db.delete("tokens", "token_id = ?", arrayOf(tokenId)) > 0
    }

    override fun revokeAllTokens() {
        dbHelper.writableDatabase.delete("tokens", null, null)
    }

    override fun saveRecording(recording: RecordingDto) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("id", recording.id)
            put("client_ref", recording.clientRef)
            put("state", recording.state)
            put("created_at", recording.createdAt)
            put("json", WireJson.encodeToString(recording))
        }
        db.insertWithOnConflict("recordings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun getRecording(id: String): RecordingDto? {
        val db = dbHelper.readableDatabase
        db.rawQuery("SELECT json FROM recordings WHERE id = ? LIMIT 1", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) return null
            return WireJson.decodeFromString(c.getString(0))
        }
    }

    override fun listRecordings(clientRef: String?, state: String?, limit: Int, beforeIso: String?): List<RecordingDto> {
        val db = dbHelper.readableDatabase
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (clientRef != null) {
            where.add("client_ref = ?")
            args.add(clientRef)
        }
        if (state != null) {
            where.add("state = ?")
            args.add(state)
        }
        if (beforeIso != null) {
            where.add("created_at < ?")
            args.add(beforeIso)
        }
        val sql = buildString {
            append("SELECT json FROM recordings")
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY created_at DESC LIMIT ?")
        }
        args.add(limit.toString())
        val out = mutableListOf<RecordingDto>()
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) out.add(WireJson.decodeFromString(c.getString(0)))
        }
        return out
    }

    override fun deleteRecordingAudio(id: String, deletedAtIso: String): RecordingDto? {
        val rec = getRecording(id) ?: return null
        val f = audioFileFor(id)
        if (f.exists()) f.delete()
        val updated = rec.copy(hasAudio = false, audioDeletedAt = rec.audioDeletedAt ?: deletedAtIso)
        saveRecording(updated)
        return updated
    }

    override fun deleteRecording(id: String): Boolean {
        val db = dbHelper.writableDatabase
        db.delete("segments", "recording_id = ?", arrayOf(id))
        val removed = db.delete("recordings", "id = ?", arrayOf(id)) > 0
        val dir = File(archiveDir, "recordings/$id")
        if (dir.exists()) dir.deleteRecursively()
        return removed
    }

    override fun listStoredSpeakers(): List<StoredSpeaker> {
        val db = dbHelper.readableDatabase
        val out = mutableListOf<StoredSpeaker>()
        db.rawQuery("SELECT id, label, notes, created_at, embedding_json FROM speakers ORDER BY created_at", null).use { c ->
            while (c.moveToNext()) {
                val embJson = if (c.isNull(4)) null else c.getString(4)
                val emb = embJson?.let { runCatching { WireJson.decodeFromString<List<Float>>(it) }.getOrNull() }
                out.add(
                    StoredSpeaker(
                        id = c.getString(0),
                        label = if (c.isNull(1)) null else c.getString(1),
                        notes = if (c.isNull(2)) null else c.getString(2),
                        createdAt = c.getString(3),
                        embedding = emb,
                    ),
                )
            }
        }
        return out
    }

    override fun listSpeakers(): List<SpeakerDto> = listStoredSpeakers().map { toSpeakerDto(it) }

    override fun getSpeaker(id: String): SpeakerDto? {
        val sp = listStoredSpeakers().firstOrNull { it.id == id } ?: return null
        return toSpeakerDto(sp)
    }

    override fun upsertSpeaker(speaker: StoredSpeaker) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("id", speaker.id)
            put("label", speaker.label)
            put("notes", speaker.notes)
            put("created_at", speaker.createdAt)
            put("embedding_json", speaker.embedding?.let { WireJson.encodeToString(it) })
        }
        db.insertWithOnConflict("speakers", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    override fun updateSpeaker(id: String, hasLabel: Boolean, label: String?, hasNotes: Boolean, notes: String?): SpeakerDto? {
        val cur = listStoredSpeakers().firstOrNull { it.id == id } ?: return null
        val next = cur.copy(
            label = if (hasLabel) label?.takeIf { it.isNotBlank() } else cur.label,
            notes = if (hasNotes) notes?.takeIf { it.isNotBlank() } else cur.notes,
        )
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("label", next.label)
            put("notes", next.notes)
        }
        db.update("speakers", cv, "id = ?", arrayOf(id))
        return toSpeakerDto(next)
    }

    override fun mergeSpeaker(fromId: String, intoId: String): SpeakerDto? {
        val speakers = listStoredSpeakers()
        val fromSpk = speakers.firstOrNull { it.id == fromId } ?: return null
        val intoSpk = speakers.firstOrNull { it.id == intoId } ?: return null
        val mergedEmbedding = combineEmbeddings(intoSpk.embedding, fromSpk.embedding)
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply { put("speaker_id", intoId) }
            db.update("segments", cv, "speaker_id = ?", arrayOf(fromId))
            if (mergedEmbedding != null) {
                val spCv = ContentValues().apply {
                    put("embedding_json", WireJson.encodeToString(mergedEmbedding))
                }
                db.update("speakers", spCv, "id = ?", arrayOf(intoId))
            }
            db.delete("speakers", "id = ?", arrayOf(fromId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return getSpeaker(intoId)
    }

    private fun combineEmbeddings(a: List<Float>?, b: List<Float>?): List<Float>? {
        if (a == null || a.isEmpty()) return b
        if (b == null || b.isEmpty() || b.size != a.size) return a
        val sum = FloatArray(a.size) { i -> (a[i] + b[i]) * 0.5f }
        var normSq = 0.0
        for (v in sum) normSq += v * v
        val norm = kotlin.math.sqrt(normSq).toFloat()
        return if (norm > 1e-6f) sum.map { it / norm } else a
    }

    override fun replaceSegments(recordingId: String, segments: List<StoredSegment>) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.delete("segments", "recording_id = ?", arrayOf(recordingId))
            for (s in segments) {
                val cv = ContentValues().apply {
                    put("id", s.id)
                    put("recording_id", recordingId)
                    put("start_sec", s.start)
                    put("end_sec", s.end)
                    put("speaker_id", s.speakerId)
                    put("text", s.text)
                    put("confidence", s.confidence)
                }
                db.insert("segments", null, cv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun appendSegment(recordingId: String, segment: StoredSegment) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("id", segment.id)
            put("recording_id", recordingId)
            put("start_sec", segment.start)
            put("end_sec", segment.end)
            put("speaker_id", segment.speakerId)
            put("text", segment.text)
            put("confidence", segment.confidence)
        }
        db.insert("segments", null, cv)
    }

    override fun listSegments(recordingId: String): List<StoredSegment> {
        val db = dbHelper.readableDatabase
        val out = mutableListOf<StoredSegment>()
        db.rawQuery(
            "SELECT id, recording_id, start_sec, end_sec, speaker_id, text, confidence FROM segments WHERE recording_id = ? ORDER BY start_sec ASC",
            arrayOf(recordingId),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    StoredSegment(
                        id = c.getInt(0),
                        recordingId = c.getString(1),
                        start = c.getDouble(2),
                        end = c.getDouble(3),
                        speakerId = c.getString(4),
                        text = c.getString(5),
                        confidence = if (c.isNull(6)) null else c.getDouble(6),
                    ),
                )
            }
        }
        return out
    }

    private fun toSpeakerDto(sp: StoredSpeaker): SpeakerDto {
        val db = dbHelper.readableDatabase
        var segCount = 0
        var speechSec = 0.0
        var recCount = 0
        db.rawQuery(
            "SELECT COUNT(*), COALESCE(SUM(MAX(0.0, end_sec - start_sec)), 0.0), COUNT(DISTINCT recording_id) FROM segments WHERE speaker_id = ?",
            arrayOf(sp.id),
        ).use { c ->
            if (c.moveToFirst()) {
                segCount = c.getInt(0)
                speechSec = c.getDouble(1)
                recCount = c.getInt(2)
            }
        }
        return SpeakerDto(
            id = sp.id,
            label = sp.label,
            notes = sp.notes,
            segmentCount = segCount,
            speechSec = speechSec,
            recordingCount = recCount,
            createdAt = sp.createdAt,
        )
    }

    private class DbHelper(ctx: Context) : SQLiteOpenHelper(ctx, "diarize_archive.db", null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, val TEXT NOT NULL)")
            db.execSQL("CREATE TABLE allowed_origins (origin TEXT PRIMARY KEY)")
            db.execSQL(
                """CREATE TABLE tokens (
                    token_id TEXT PRIMARY KEY,
                    token_hash TEXT NOT NULL UNIQUE,
                    client_name TEXT NOT NULL,
                    origin TEXT,
                    created_at TEXT NOT NULL,
                    last_used_at TEXT NOT NULL
                )""",
            )
            db.execSQL(
                """CREATE TABLE recordings (
                    id TEXT PRIMARY KEY,
                    client_ref TEXT,
                    state TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    json TEXT NOT NULL
                )""",
            )
            db.execSQL("CREATE INDEX idx_recordings_created ON recordings(created_at DESC)")
            db.execSQL(
                """CREATE TABLE speakers (
                    id TEXT PRIMARY KEY,
                    label TEXT,
                    notes TEXT,
                    created_at TEXT NOT NULL,
                    embedding_json TEXT
                )""",
            )
            db.execSQL(
                """CREATE TABLE segments (
                    id INTEGER NOT NULL,
                    recording_id TEXT NOT NULL,
                    start_sec REAL NOT NULL,
                    end_sec REAL NOT NULL,
                    speaker_id TEXT NOT NULL,
                    text TEXT NOT NULL,
                    confidence REAL
                )""",
            )
            db.execSQL("CREATE INDEX idx_segments_rec ON segments(recording_id)")
            db.execSQL("CREATE INDEX idx_segments_spk ON segments(speaker_id)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                db.execSQL("ALTER TABLE speakers ADD COLUMN embedding_json TEXT")
            }
        }
    }
}
