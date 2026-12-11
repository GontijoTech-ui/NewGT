package com.gtstore.agent

import com.gtstore.CatalogManager
import java.net.URLEncoder

enum class FormiguinhaStage(val label: String) {
    BASE("JOGO BASE (PKG)"),
    UPDATE("UPDATE MAIS ATUAL"),
    DLC("DLCs");

    fun next(): FormiguinhaStage? = when (this) {
        BASE -> UPDATE
        UPDATE -> DLC
        DLC -> null
    }
}

data class FormiguinhaTask(
    val title: String,
    val sourceUrl: String? = null,
    val stage: FormiguinhaStage = FormiguinhaStage.BASE
)

object FormiguinhaPlanner {

    fun buildSearchUrl(title: String): String {
        val cleanQuery = title
            .replace(Regex("\\bPS4\\b", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifBlank { title.trim() }
        val encodedQuery = runCatching {
            URLEncoder.encode(cleanQuery, "UTF-8")
        }.getOrDefault(cleanQuery.replace(" ", "+"))
        return "https://www.superpsx.com/?s=$encodedQuery"
    }

    fun buildStageGoal(
        task: FormiguinhaTask,
        catalogManager: CatalogManager,
        maxCatalogItems: Int = 6,
        recipeModelHint: String = ""
    ): String {
        val existing = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
        val relatedItems = existing.filter { item ->
            item.title.contains(task.title, ignoreCase = true) ||
                (!task.sourceUrl.isNullOrBlank() && item.sourceUrl.equals(task.sourceUrl, ignoreCase = true))
        }

        val alreadyHasStage = relatedItems.any { item ->
            when (task.stage) {
                FormiguinhaStage.BASE ->
                    item.type.equals("GAME", ignoreCase = true) || item.category.equals("gd", ignoreCase = true)
                FormiguinhaStage.UPDATE ->
                    item.type.equals("UPDATE", ignoreCase = true) || item.category.equals("gp", ignoreCase = true)
                FormiguinhaStage.DLC ->
                    item.type.equals("DLC", ignoreCase = true) || item.category.equals("ac", ignoreCase = true)
            }
        }

        val catalogHint = if (relatedItems.isEmpty()) {
            "Catálogo: nenhum registro prévio para \"${task.title}\"."
        } else {
            val sample = relatedItems.takeLast(maxCatalogItems).joinToString(" | ") {
                "${it.title} [${it.type} v${it.version.ifBlank { "-" }}]"
            }
            "Registros já salvos para este jogo (não duplicar): $sample"
        }

        val searchUrl = buildSearchUrl(task.title)
        val targetHint = if (!task.sourceUrl.isNullOrBlank()) {
            "Página do jogo já localizada: ${task.sourceUrl}."
        } else {
            "A página inicial já abre na busca $searchUrl. Se o jogo aparecer nos resultados, clique no post dele; se não houver resultados (ou 'Nothing Found'), tente no máximo uma busca mais curta com open ou finalize com finish."
        }

        val stageInstruction = when (task.stage) {
            FormiguinhaStage.BASE ->
                "Etapa: JOGO BASE (PKG). Fluxo: post do jogo -> Download -> link do host (Mocha/Akirabox) do jogo base -> seguir até detectar .pkg -> save_recipe -> finish. Se o jogo não existir no site, use finish imediatamente."
            FormiguinhaStage.UPDATE ->
                "Etapa: UPDATE MAIS ATUAL de \"${task.title}\". Fluxo: Download -> host do update mais recente -> seguir até .pkg -> save_recipe -> finish. Se confirmar que não existe update, use finish."
            FormiguinhaStage.DLC ->
                "Etapa: DLCs de \"${task.title}\". Fluxo: Download -> host da DLC -> seguir até .pkg -> save_recipe -> finish. Se confirmar que não existem DLCs, use finish."
        }

        return buildString {
            append("Modo formiguinha (1 passo por turno).\n")
            append("Alvo: ${task.title} | ${task.stage.label}\n")
            append(targetHint).append("\n")
            append(stageInstruction).append("\n")
            if (alreadyHasStage) {
                append("Aviso: já existe registro para ${task.stage.label}; só salve se houver versão mais nova.\n")
            }
            append(catalogHint)
            if (recipeModelHint.isNotBlank()) {
                append("\n\n").append(recipeModelHint.trim())
            }
        }
    }
}
