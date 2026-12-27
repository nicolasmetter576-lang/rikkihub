package me.rerere.rikkihub.data.distill

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 正在用的炉（`furnace`）和已保存的丹方（`recipe`）。材料正文分块存放。 */
@Entity(
    tableName = "distill_recipe",
    indices = [
        Index(value = ["kind", "deleted_at", "updated_at"]),
        Index("payload_blob_id"),
    ],
)
data class DistillRecipeEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("kind")
    val kind: String,
    @ColumnInfo("revision", defaultValue = "1")
    val revision: Long = 1L,
    @ColumnInfo("name", defaultValue = "''")
    val name: String = "",
    @ColumnInfo("summary_json", defaultValue = "'{}'")
    val summaryJson: String = "{}",
    @ColumnInfo("payload_blob_id", defaultValue = "''")
    val payloadBlobId: String = "",
    /** 炉由哪份丹方载入。 */
    @ColumnInfo("recipe_id")
    val recipeId: String? = null,
    @ColumnInfo("deleted_at")
    val deletedAt: Long? = null,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
) {
    companion object {
        const val KIND_FURNACE = "furnace"
        const val KIND_RECIPE = "recipe"
    }
}
