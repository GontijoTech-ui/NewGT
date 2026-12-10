package com.gtstore.agent

import com.gtstore.CatalogManager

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
                FormiguinhaStage.BASE -> item.type.equals("GAME", ignoreCase = true) || item.category.equals("gd", ignoreCase = true)
                FormiguinhaStage.UPDATE -> item.type.equals("UPDATE", ignoreCase = true) || item.category.equals("gp", ignoreCase = true)
                FormiguinhaStage.DLC -> item.type.equals("DLC", ignoreCase = true) || item.category.equals("ac", ignoreCase = true)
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

        val targetHint = if (!task.sourceUrl.isNullOrBlank()) {
            "Abra ou localize a página do jogo em ${task.sourceUrl} (ou busque \"${task.title}\" a partir de https://www.superpsx.com/category/ps4/)."
        } else {
            "A página inicial já abre direto em https://www.superpsx.com/category/ps4/. Localize \"${task.title}\" nos itens exibidos, use a busca do site (type + submit) ou role/avance páginas até abrir a página do jogo."
        }

        val stageInstruction = when (task.stage) {
            FormiguinhaStage.BASE ->
                "Foque EXCLUSIVAMENTE no JOGO BASE (PKG). Primeiro navegue e clique passo a passo nos links/botões da página até chegar ao destino/host final do jogo base (mocha.my, akirabox.com ou .pkg). NÃO chame save_recipe nem finish antes de executar cliques reais até o destino."
            FormiguinhaStage.UPDATE ->
                "Foque EXCLUSIVAMENTE no UPDATE MAIS ATUAL disponível para \"${task.title}\". Primeiro navegue e clique passo a passo na seção de links até chegar ao destino/host da versão de update mais recente. NÃO chame save_recipe antes de clicar até o destino (só use finish direto se confirmar na página que não existe update)."
            FormiguinhaStage.DLC ->
                "Foque EXCLUSIVAMENTE nas DLCs disponíveis para \"${task.title}\". Primeiro navegue e clique passo a passo na seção de links até chegar ao destino/host da DLC disponível. NÃO chame save_recipe antes de clicar até o destino (só use finish direto se confirmar na página que não existem DLCs)."
        }

        return buildString {
            append("Modo formiguinha (execute um clique/navegação por turno, sem pular etapas).\n")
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
