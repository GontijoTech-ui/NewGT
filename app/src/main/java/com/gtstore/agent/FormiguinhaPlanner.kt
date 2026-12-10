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

    fun buildStageGoal(
        task: FormiguinhaTask,
        catalogManager: CatalogManager,
        maxCatalogItems: Int = 10,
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
            "Registros já salvos para este jogo (evite duplicar): $sample"
        }

        val cleanQuery = task.title
            .replace(Regex("\\bPS4\\b", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifBlank { task.title.trim() }
        val encodedQuery = runCatching {
            URLEncoder.encode(cleanQuery, "UTF-8")
        }.getOrDefault(cleanQuery.replace(" ", "+"))
        val searchUrl = "https://www.superpsx.com/?s=$encodedQuery"

        val targetHint = if (!task.sourceUrl.isNullOrBlank()) {
            "Abra ou localize a página do jogo em ${task.sourceUrl} (ou use open em $searchUrl)."
        } else {
            "A página inicial já abre em https://www.superpsx.com/category/ps4/. " +
                "Procure \"${task.title}\" nos links/textos listados. Se NÃO aparecer na lista atual, NÃO chute [ref] inexistentes e NÃO clique em [ref] aleatórios de menu: chame open em \"$searchUrl\" para buscar o jogo diretamente!"
        }

        val stageInstruction = when (task.stage) {
            FormiguinhaStage.BASE ->
                "Foque EXCLUSIVAMENTE no JOGO BASE (PKG). Use apenas um [ref] que exista na leitura atual. Primeiro abra o post do jogo, clique em Download, depois clique no link do host (Mocha / Akirabox) do jogo base e siga até o destino final (.pkg). NÃO chame save_recipe nem finish antes dos cliques chegarem ao destino."
            FormiguinhaStage.UPDATE ->
                "Foque EXCLUSIVAMENTE no UPDATE MAIS ATUAL disponível para \"${task.title}\". Use apenas um [ref] que exista na leitura atual. Abra o post do jogo -> Download -> link do host da versão de update mais recente até o destino final. NÃO chame save_recipe antes de clicar até o destino (só use finish direto se confirmar na página que não existe update)."
            FormiguinhaStage.DLC ->
                "Foque EXCLUSIVAMENTE nas DLCs disponíveis para \"${task.title}\". Use apenas um [ref] que exista na leitura atual. Abra o post do jogo -> Download -> link do host da DLC disponível até o destino final. NÃO chame save_recipe antes de clicar até o destino (só use finish direto se confirmar na página que não existem DLCs)."
        }

        return buildString {
            append("Modo formiguinha (um passo por turno, sem pular etapas).\n")
            append("Domínios autorizados: superpsx.com, mocha.my, akirabox.com\n")
            append("Título alvo: ${task.title} | Etapa atual: ${task.stage.label}\n")
            append(targetHint).append("\n")
            append(stageInstruction).append("\n")
            if (alreadyHasStage) {
                append("Aviso: já existe um registro semelhante para ${task.stage.label} no catálogo — confirme na página se há versão nova antes de salvar, ou finalize com finish.\n")
            }
            append(catalogHint)
            if (recipeModelHint.isNotBlank()) {
                append("\n\n").append(recipeModelHint.trim())
            }
        }
    }
}
