package com.gtstore.agent

import android.content.Context
import com.gtstore.LocalAIEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Liga o AgentLoop ao seu LocalAIEngine (llama.cpp via JNI), com sampling restrito pela gramática. */
class LocalAgentLlm(
    private val context: Context,
    private val maxTokens: Int = 220,
    private val temperature: Float = 0.1f
) : AgentLlm {

    override suspend fun next(prompt: String): String = coroutineScope {
        val finished = AtomicBoolean(false)
        // Se a coroutine for cancelada (botão Parar) enquanto o nativo gera, interrompe o decode.
        val watcher = launch(Dispatchers.Default) {
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                if (!finished.get()) LocalAIEngine.cancelGeneration()
                throw e
            }
        }
        try {
            LocalAIEngine.generateConstrained(context, prompt, AgentProtocol.GRAMMAR, maxTokens, temperature)
        } finally {
            finished.set(true)
            watcher.cancel()
        }
    }

    override fun stop() = LocalAIEngine.cancelGeneration()
}
