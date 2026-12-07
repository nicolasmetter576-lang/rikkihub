package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.export.DiceSerializer
import me.rerere.rikkihub.data.model.Dice
import me.rerere.rikkihub.data.model.DiceProblem
import me.rerere.rikkihub.data.model.DiceRules
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.dto.ReorderIdsRequest
import kotlin.coroutines.cancellation.CancellationException

private const val MAX_DICE_IMPORT_CHARS = 16 * 1024 * 1024

/**
 * 骰子库的网页接口。新建和修改都收整个骰子，按 App 编辑页同一套规则（[DiceRules.validate]）校验，不合法的不存。
 * 库的顺序就是优先级；删除时一并从助手的选择里去掉（会话里的选择留着，骰子没了自然不会再掷）。
 */
fun Route.diceRoutes(settingsStore: SettingsStore) {
    route("/dice") {
        post {
            val created = receiveDice().copy(id = kotlin.uuid.Uuid.random())
            settingsStore.update { settings -> settings.copy(dice = settings.dice + created) }
            call.respond(HttpStatusCode.Created, created)
        }

        put("/order") {
            val ids = parseUuidList(call.receive<ReorderIdsRequest>().ids)
            settingsStore.update { settings -> settings.copy(dice = reorderByIds(settings.dice, ids) { it.id }) }
            call.respond(HttpStatusCode.OK, settingsStore.settingsFlow.value.dice)
        }

        // 导入本应用导出的骰子文件（原文）：每个都换新 id，追加到库末尾，重名的加「 (2)」
        post("/import") {
            val text = call.receiveText()
            if (text.length > MAX_DICE_IMPORT_CHARS) throw BadRequestException("Dice file is too large")
            val imported = try {
                DiceSerializer.decode(text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw BadRequestException("Unsupported dice file: ${e.message}")
            }
            lateinit var added: List<Dice>
            settingsStore.update { settings ->
                val merged = DiceRules.appendImported(settings.dice, imported)
                added = merged.takeLast(imported.size)
                settings.copy(dice = merged)
            }
            call.respond(HttpStatusCode.Created, added)
        }

        put("/{id}") {
            val id = call.parameters["id"].toUuid("diceId")
            val updated = receiveDice().copy(id = id)
            settingsStore.update { settings ->
                if (settings.dice.none { it.id == id }) throw NotFoundException("Dice not found")
                settings.copy(dice = settings.dice.map { if (it.id == id) updated else it })
            }
            call.respond(HttpStatusCode.OK, updated)
        }

        delete("/{id}") {
            val id = call.parameters["id"].toUuid("diceId")
            settingsStore.update { settings ->
                if (settings.dice.none { it.id == id }) throw NotFoundException("Dice not found")
                settings.copy(
                    dice = settings.dice.filter { it.id != id },
                    assistants = settings.assistants.map { it.copy(diceIds = it.diceIds - id) },
                )
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

private suspend fun io.ktor.server.routing.RoutingContext.receiveDice(): Dice {
    val dice = try {
        call.receive<Dice>()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw BadRequestException("Invalid dice payload")
    }
    val problems = DiceRules.validate(dice)
    if (problems.isNotEmpty()) throw BadRequestException(problems.joinToString("; ") { it.describe() })
    return dice
}

private fun DiceProblem.describe(): String = when (this) {
    DiceProblem.InvalidTag -> "invalid tag"
    DiceProblem.InvalidRoll -> "invalid roll"
    DiceProblem.TooManyOutcomes -> "at most ${DiceRules.MAX_OUTCOMES} outcomes"
    is DiceProblem.OutcomeOutOfRange -> "outcome ${index + 1} is out of range"
    is DiceProblem.OutcomeOverlap -> "outcome ${index + 1} overlaps outcome ${other + 1}"
}
