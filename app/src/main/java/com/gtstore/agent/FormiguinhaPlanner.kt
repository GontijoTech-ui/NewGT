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
        maxCatalogItems: Int = 50
    ): String {
        val existing = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
        val alreadyHasStage = existing.any { item ->
            val matchesTitle = item.title.contains(task.title, ignoreCase = true) ||
                (!task.sourceUrl.isNullOrBlank() && item.sourceUrl.equals(task.sourceUrl, ignoreCase = true))
            val matchesType = when (task.stage) {
                FormiguinhaStage.BASE -> item.type.equals("GAME", ignoreCase = true) || item.category.equals("gd", ignoreCase = true)
                FormiguinhaStage.UPDATE -> item.type.equals("UPDATE", ignoreCase = true) || item.category.equals("gp", ignoreCase = true)
                FormiguinhaStage.DLC -> item.type.equals("DLC", ignoreCase = true) || item.category.equals("ac", ignoreCase = true)
            }
            matchesTitle && matchesType
        }

        val catalogHint = if (existing.isEmpty()) {
            "Catálogo atual: vazio."
        } else {
            val sample = existing.takeLast(maxCatalogItems).joinToString(" | ") {
                "${it.title} [${it.type} v${it.version.ifBlank { "-" }}]"
            }
            "Itens recentes no catálogo (evite duplicar): $sample"
        }

        val targetHint = if (!task.sourceUrl.isNullOrBlank()) {
            "Abra ou localize a página do jogo em ${task.sourceUrl} (ou busque \"${task.title}\" na categoria PS4 de superpsx.com)."
        } else {
            "Acesse https://www.superpsx.com, vá na categoria PS4 e abra a página do jogo \"${task.title}\"."
        }

        val stageInstruction = when (task.stage) {
            FormiguinhaStage.BASE ->
                "Foque EXCLUSIVAMENTE no JOGO BASE (PKG). Vá até a aba/seção de links, siga até o destino/host do jogo base e chame save_recipe usando a URL do jogo em superpsx.com. Depois chame finish."
            FormiguinhaStage.UPDATE ->
                "Foque EXCLUSIVAMENTE no UPDATE MAIS ATUAL disponível para \"${task.title}\". Vá até a aba/seção de links, escolha a versão de update mais recente, siga até o destino/host e chame save_recipe usando a URL do jogo em superpsx.com. Se não houver update, use finish informando que não há update. Depois chame finish."
            FormiguinhaStage.DLC ->
                "Foque EXCLUSIVAMENTE nas DLCs disponíveis para \"${task.title}\". Vá até a aba/seção de links, siga até o destino/host da DLC disponível e chame save_recipe usando a URL do jogo em superpsx.com. Se não houver DLCs, use finish informando que não há DLCs. Depois chame finish."
        }

        return buildString {
            append("Modo formiguinha (um passo por vez, sem pressa).\n")
            append("Domínios autorizados: superpsx.com, mocha.my, akirabox.com\n")
            append("Título alvo: ${task.title} | Etapa atual: ${task.stage.label}\n")
            append(targetHint).append("\n")
            append(stageInstruction).append("\n")
            if (alreadyHasStage) {
                append("Aviso: já existe um registro semelhante para ${task.stage.label} no catálogo — confirme se há versão nova/diferente ou finalize com finish.\n")
            }
            append(catalogHint)
        }
    }
}
