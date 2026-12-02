package me.rerere.rikkihub.data.repository

import kotlinx.coroutines.flow.Flow
import me.rerere.rikkihub.data.db.dao.ManagedFileDAO
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity

class FilesRepository(
    private val dao: ManagedFileDAO,
) {
    suspend fun insert(file: ManagedFileEntity): ManagedFileEntity {
        val id = dao.insert(file)
        return file.copy(id = id)
    }

    suspend fun insertAll(files: List<ManagedFileEntity>): List<Long> =
        if (files.isEmpty()) emptyList() else dao.insertAll(files)

    suspend fun update(file: ManagedFileEntity) {
        dao.update(file)
    }

    suspend fun getById(id: Long): ManagedFileEntity? = dao.getById(id)

    suspend fun getByPath(relativePath: String): ManagedFileEntity? = dao.getByPath(relativePath)

    suspend fun getAllByFolder(folder: String): List<ManagedFileEntity> = dao.getAllByFolder(folder)

    fun listByFolder(folder: String): Flow<List<ManagedFileEntity>> = dao.listByFolder(folder)

    suspend fun deleteById(id: Long): Int = dao.deleteById(id)

    suspend fun deleteByIds(ids: List<Long>): Int =
        if (ids.isEmpty()) 0 else dao.deleteByIds(ids)

    suspend fun deleteByPath(relativePath: String): Int = dao.deleteByPath(relativePath)

    suspend fun deleteByFolder(folder: String): Int = dao.deleteByFolder(folder)
}
