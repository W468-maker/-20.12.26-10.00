package com.example.voiceteacher

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** מסד נתונים מקומי: אוצר מילים, טעויות, שיעורים ופרופיל התלמידה. */
class Db(context: Context) : SQLiteOpenHelper(context.applicationContext, "teacher.db", null, 2) {

    data class Word(val word: String, val hebrew: String, val example: String, val box: Int)
    data class Mistake(val wrong: String, val right: String, val category: String, val count: Int)
    data class WordProgress(val word: String, val hebrew: String, val teacher: Int, val said: Int, val good: Int, val bad: Int)
    data class UsageTotals(val teacher: Int, val said: Int, val good: Int, val bad: Int)
    data class Stats(val lessons: Int, val minutes: Int, val words: Int, val mastered: Int, val due: Int)

    companion object {
        private const val HOUR = 60L * 60L * 1000L
        private const val DAY = 24L * HOUR
        // מרווחי חזרה לפי "קופסה" (שיטת לייטנר)
        private val INTERVALS = longArrayOf(6 * HOUR, DAY, 3 * DAY, 7 * DAY, 21 * DAY, 60 * DAY)
        private const val MAX_BOX = 5

        /** כמה פעמים המילה (כולל סיומות s/es/ed/d/ing) מופיעה בטקסט. */
        fun countOccurrences(text: String, word: String): Int {
            val w = word.trim()
            if (w.isEmpty() || text.isBlank()) return 0
            val re = Regex("\\b" + Regex.escape(w) + "(?:s|es|ed|d|ing)?\\b", RegexOption.IGNORE_CASE)
            return re.findAll(text).count()
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE vocab (id INTEGER PRIMARY KEY AUTOINCREMENT, word TEXT NOT NULL UNIQUE, " +
                "hebrew TEXT, example TEXT, learned_at INTEGER, last_seen INTEGER, " +
                "box INTEGER DEFAULT 0, next_review INTEGER DEFAULT 0, " +
                "teacher_uses INTEGER DEFAULT 0, student_said INTEGER DEFAULT 0, " +
                "used_good INTEGER DEFAULT 0, used_bad INTEGER DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE mistakes (id INTEGER PRIMARY KEY AUTOINCREMENT, wrong TEXT NOT NULL, right TEXT NOT NULL, " +
                "category TEXT, count INTEGER DEFAULT 1, last_seen INTEGER, UNIQUE(wrong, right))"
        )
        db.execSQL(
            "CREATE TABLE lessons (id INTEGER PRIMARY KEY AUTOINCREMENT, started INTEGER, " +
                "duration_sec INTEGER DEFAULT 0, tail TEXT)"
        )
        db.execSQL("CREATE TABLE profile (k TEXT PRIMARY KEY, v TEXT)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            for (col in listOf("teacher_uses", "student_said", "used_good", "used_bad")) {
                try { db.execSQL("ALTER TABLE vocab ADD COLUMN $col INTEGER DEFAULT 0") } catch (_: Exception) {}
            }
        }
    }

    private fun now() = System.currentTimeMillis()

    // ---------- אוצר מילים ----------

    @Synchronized
    fun saveWord(word: String, hebrew: String, example: String) {
        val w = word.trim().lowercase()
        if (w.isEmpty()) return
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("word", w)
            put("hebrew", hebrew.trim())
            put("example", example.trim())
            put("learned_at", now())
            put("last_seen", now())
            put("box", 0)
            put("next_review", now() + HOUR / 2)
        }
        val id = db.insertWithOnConflict("vocab", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        if (id == -1L) {
            // המילה כבר קיימת: מרעננים רק את זמן הנראות ומשלימים תרגום חסר
            db.execSQL(
                "UPDATE vocab SET last_seen=?, hebrew=CASE WHEN ?<>'' THEN ? ELSE hebrew END WHERE word=?",
                arrayOf<Any>(now(), hebrew.trim(), hebrew.trim(), w)
            )
        }
    }

    @Synchronized
    fun markReview(word: String, remembered: Boolean) {
        val w = word.trim().lowercase()
        val db = writableDatabase
        var box = -1
        db.rawQuery("SELECT box FROM vocab WHERE word=?", arrayOf(w)).use { if (it.moveToFirst()) box = it.getInt(0) }
        if (box < 0) return
        val newBox = if (remembered) minOf(box + 1, MAX_BOX) else maxOf(box - 2, 0)
        db.execSQL(
            "UPDATE vocab SET box=?, next_review=?, last_seen=? WHERE word=?",
            arrayOf<Any>(newBox, now() + INTERVALS[newBox], now(), w)
        )
    }

    @Synchronized
    fun dueWords(limit: Int): List<Word> {
        val out = ArrayList<Word>()
        readableDatabase.rawQuery(
            "SELECT word, hebrew, example, box FROM vocab WHERE next_review<=? ORDER BY box ASC, next_review ASC LIMIT ?",
            arrayOf(now().toString(), limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(Word(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getInt(3)))
        }
        return out
    }

    @Synchronized
    fun recentWords(limit: Int): List<Word> {
        val out = ArrayList<Word>()
        readableDatabase.rawQuery(
            "SELECT word, hebrew, example, box FROM vocab ORDER BY learned_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(Word(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getInt(3)))
        }
        return out
    }

    // ---------- טעויות ----------

    @Synchronized
    fun saveMistake(wrong: String, right: String, category: String) {
        val w = wrong.trim()
        val r = right.trim()
        if (w.isEmpty() || r.isEmpty()) return
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("wrong", w)
            put("right", r)
            put("category", category.trim())
            put("count", 1)
            put("last_seen", now())
        }
        val id = db.insertWithOnConflict("mistakes", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        if (id == -1L) {
            db.execSQL(
                "UPDATE mistakes SET count=count+1, last_seen=? WHERE wrong=? AND right=?",
                arrayOf<Any>(now(), w, r)
            )
        }
    }

    @Synchronized
    fun topMistakes(limit: Int): List<Mistake> {
        val out = ArrayList<Mistake>()
        readableDatabase.rawQuery(
            "SELECT wrong, right, category, count FROM mistakes ORDER BY count DESC, last_seen DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(Mistake(c.getString(0), c.getString(1), c.getString(2) ?: "", c.getInt(3)))
        }
        return out
    }

    // ---------- פרופיל ----------

    @Synchronized
    fun setProfile(key: String, value: String) {
        val cv = ContentValues().apply { put("k", key); put("v", value.trim()) }
        writableDatabase.insertWithOnConflict("profile", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun getProfile(key: String): String? {
        readableDatabase.rawQuery("SELECT v FROM profile WHERE k=?", arrayOf(key)).use {
            if (it.moveToFirst()) return it.getString(0)?.ifBlank { null }
        }
        return null
    }

    // ---------- שיעורים ----------

    @Synchronized
    fun startLesson(): Long {
        val cv = ContentValues().apply { put("started", now()); put("duration_sec", 0) }
        return writableDatabase.insert("lessons", null, cv)
    }

    @Synchronized
    fun addLessonTime(id: Long, seconds: Long, tail: String) {
        writableDatabase.execSQL(
            "UPDATE lessons SET duration_sec=duration_sec+?, tail=? WHERE id=?",
            arrayOf<Any>(seconds, tail, id)
        )
    }

    @Synchronized
    fun lastTail(): String? {
        readableDatabase.rawQuery(
            "SELECT tail FROM lessons WHERE tail IS NOT NULL AND tail<>'' ORDER BY id DESC LIMIT 1", null
        ).use { if (it.moveToFirst()) return it.getString(0) }
        return null
    }

    // ---------- מעקב שימוש במילים ----------

    @Synchronized
    fun allWords(): List<String> {
        val out = ArrayList<String>()
        readableDatabase.rawQuery("SELECT word FROM vocab", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    @Synchronized
    fun addCounts(word: String, teacher: Int, student: Int) {
        writableDatabase.execSQL(
            "UPDATE vocab SET teacher_uses=teacher_uses+?, student_said=student_said+?, last_seen=? WHERE word=?",
            arrayOf<Any>(teacher, student, now(), word.trim().lowercase())
        )
    }

    @Synchronized
    fun markUsage(word: String, good: Boolean) {
        val col = if (good) "used_good" else "used_bad"
        writableDatabase.execSQL(
            "UPDATE vocab SET $col=$col+1, last_seen=? WHERE word=?",
            arrayOf<Any>(now(), word.trim().lowercase())
        )
    }

    @Synchronized
    fun wordProgress(limit: Int): List<WordProgress> {
        val out = ArrayList<WordProgress>()
        readableDatabase.rawQuery(
            "SELECT word, hebrew, teacher_uses, student_said, used_good, used_bad FROM vocab ORDER BY learned_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(WordProgress(c.getString(0), c.getString(1) ?: "", c.getInt(2), c.getInt(3), c.getInt(4), c.getInt(5)))
            }
        }
        return out
    }

    @Synchronized
    fun usageTotals(): UsageTotals {
        readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(teacher_uses),0), COALESCE(SUM(student_said),0), COALESCE(SUM(used_good),0), COALESCE(SUM(used_bad),0) FROM vocab",
            null
        ).use { c ->
            if (c.moveToFirst()) return UsageTotals(c.getInt(0), c.getInt(1), c.getInt(2), c.getInt(3))
        }
        return UsageTotals(0, 0, 0, 0)
    }

    @Synchronized
    fun newWordsSince(ms: Long): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM vocab WHERE learned_at>=?", arrayOf(ms.toString())).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    @Synchronized
    fun stats(): Stats {
        fun scalar(sql: String, args: Array<String>? = null): Int =
            readableDatabase.rawQuery(sql, args).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        return Stats(
            lessons = scalar("SELECT COUNT(*) FROM lessons WHERE duration_sec>30"),
            minutes = scalar("SELECT COALESCE(SUM(duration_sec),0)/60 FROM lessons"),
            words = scalar("SELECT COUNT(*) FROM vocab"),
            mastered = scalar("SELECT COUNT(*) FROM vocab WHERE box>=4"),
            due = scalar("SELECT COUNT(*) FROM vocab WHERE next_review<=?", arrayOf(now().toString()))
        )
    }
}
