package me.rerere.rikkihub.data.db

import android.content.Context
import android.os.Process
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.rikkihub.data.creator.storage.removeLegacyCreatorData
import me.rerere.rikkihub.data.db.fts.SimpleDictManager
import me.rerere.rikkihub.data.db.fts.createMessageFtsTables
import me.rerere.rikkihub.data.db.migrations.Migration_6_7
import me.rerere.rikkihub.data.db.migrations.Migration_11_12
import me.rerere.rikkihub.data.db.migrations.Migration_13_14
import me.rerere.rikkihub.data.db.migrations.Migration_14_15
import me.rerere.rikkihub.data.db.migrations.Migration_15_16
import me.rerere.rikkihub.data.db.migrations.Migration_25_26
import me.rerere.rikkihub.data.db.migrations.Migration_26_27
import me.rerere.rikkihub.data.db.migrations.Migration_39_40
import me.rerere.rikkihub.data.db.migrations.Migration_42_43
import me.rerere.rikkihub.data.db.migrations.Migration_44_45
import me.rerere.rikkihub.data.db.migrations.Migration_46_47
import me.rerere.rikkihub.data.db.migrations.Migration_60_61
import me.rerere.rikkihub.data.db.migrations.Migration_71_72

/** Shared schema, migrations and extensions for the app and staged backup validation. */
internal object AppDatabaseFactory {
    private val prewarmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun create(
        context: Context,
        name: String = SQLiteConfiguration.DATABASE_NAME,
        initFts: Boolean = true,
    ): AppDatabase {
        val appContext = context.applicationContext ?: context
        val builder = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(
                Migration_6_7,
                Migration_11_12,
                Migration_13_14,
                Migration_14_15,
                Migration_15_16,
                Migration_25_26,
                Migration_26_27,
                Migration_39_40,
                Migration_42_43,
                Migration_44_45,
                Migration_46_47,
                Migration_60_61,
                Migration_71_72,
            )
            .openHelperFactory(SQLiteConfiguration.openHelperFactory(context))
        if (initFts) {
            builder.addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    val dictPath = SimpleDictManager.dictPath(appContext)
                    val cursor = db.query("SELECT jieba_dict(?)", arrayOf(dictPath))
                    cursor.use {
                        if (it.moveToFirst()) {
                            val result = it.getString(0)
                            val success = result?.trimEnd('/') == dictPath.trimEnd('/')
                            if (!success) {
                                android.util.Log.e(
                                    "DataSourceModule",
                                    "jieba_dict failed: $result, path=$dictPath"
                                )
                            }
                        }
                    }
                    if (!SimpleDictManager.isReady(appContext)) {
                        prewarmScope.launch {
                            val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
                            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                            try {
                                SimpleDictManager.ensureExtracted(appContext)
                            } catch (e: Exception) {
                                android.util.Log.w("DataSourceModule", "simple_dict background prewarm failed", e)
                            } finally {
                                prevPriority?.let { runCatching { Process.setThreadPriority(it) } }
                            }
                        }
                    }
                    createMessageFtsTables(db)
                    // 首次后台开库时还会处理旧版本已暂存的备份。首条业务查询不会看到旧会话。
                    db.removeLegacyCreatorData()
                }
            })
        }
        return builder.build().also { db ->
            if (initFts) {
                SimpleDictManager.bindDatabase(db, appContext)
            }
        }
    }
}
