package me.rerere.rikkihub.ui.pages.favorite

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.entity.FavoriteEntity
import me.rerere.rikkihub.data.model.buildFavoritePreview
import me.rerere.rikkihub.data.repository.decodeNodeOrSkip
import me.rerere.rikkihub.data.favorite.NodeFavoriteAdapter
import me.rerere.rikkihub.data.model.FavoriteType
import me.rerere.rikkihub.data.repository.FavoriteRepository
import kotlin.uuid.Uuid

data class NodeFavoriteListItem(
    val id: String,
    val refKey: String,
    val conversationId: Uuid,
    val nodeId: Uuid,
    val conversationTitle: String,
    val preview: String,
    val createdAt: Long,
)

class FavoriteVM(
    private val favoriteRepository: FavoriteRepository,
    private val messageNodeDAO: MessageNodeDAO,
) : ViewModel() {
    val nodeFavorites = favoriteRepository
        .listByType(FavoriteType.NODE)
        .map { favorites ->
            favorites.mapNotNull { entity ->
                val ref = NodeFavoriteAdapter.decodeRef(entity) ?: return@mapNotNull null
                val meta = NodeFavoriteAdapter.decodeMeta(entity)

                NodeFavoriteListItem(
                    id = entity.id,
                    refKey = entity.refKey,
                    conversationId = ref.conversationId,
                    nodeId = ref.nodeId,
                    conversationTitle = meta?.title.orEmpty(),
                    preview = meta?.previewText ?: "",
                    createdAt = entity.createdAt,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // 收藏快照仅含前 160 字。分批匹配未命中摘要的正文，只把命中片段留在内存中。
    suspend fun matchingExcerpts(favorites: List<NodeFavoriteListItem>, query: String): Map<String, String> =
        withContext(Dispatchers.Default) {
            val byNodeId = favorites.associateBy { it.nodeId.toString() }
            buildMap {
                for (ids in byNodeId.keys.chunked(32)) {
                    for (entity in messageNodeDAO.getNodesByIds(ids)) {
                        val favorite = byNodeId.getValue(entity.id)
                        if (favorite.conversationId.toString() != entity.conversationId) continue
                        val node = decodeNodeOrSkip(entity, emptySet()) {} ?: continue
                        val message = node.messages.getOrNull(node.selectIndex) ?: continue
                        val text = message.buildFavoritePreview(Int.MAX_VALUE)
                        val index = text.indexOf(query, ignoreCase = true)
                        if (index < 0) continue
                        val start = (index - 32).coerceAtLeast(0)
                        val excerpt = text.substring(start, minOf(start + 160, text.length))
                        put(favorite.id, if (start > 0) "…$excerpt" else excerpt)
                    }
                }
            }
        }

    suspend fun removeFavorite(refKey: String) {
        favoriteRepository.deleteByRefKey(refKey)
    }

    suspend fun getEntityByRefKey(refKey: String): FavoriteEntity? {
        return favoriteRepository.getByRefKey(refKey)
    }

    suspend fun restoreFavorite(entity: FavoriteEntity) {
        favoriteRepository.upsert(entity)
    }
}
