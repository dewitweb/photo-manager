package io.github.dewitweb.nasbackup.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import io.github.dewitweb.nasbackup.core.backup.UploadIndex

@Database(
    entities = [BackupFileEntity::class, ContentIndexEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class BackupDatabase : RoomDatabase() {
    abstract fun files(): BackupFileDao
    abstract fun contentIndex(): ContentIndexDao

    companion object {
        fun create(context: Context): BackupDatabase =
            Room.databaseBuilder(context, BackupDatabase::class.java, "backup.db").build()
    }
}

/** [UploadIndex] backed by Room. Blocking: only call from a background thread (the upload engine does). */
class RoomUploadIndex(private val dao: ContentIndexDao) : UploadIndex {
    override fun findPath(sha256: String): String? = dao.find(sha256)?.remotePath

    override fun record(sha256: String, remotePath: String, size: Long) =
        dao.put(ContentIndexEntity(sha256, remotePath, size))
}
