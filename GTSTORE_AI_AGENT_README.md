# GTSTORE AI Agent — etapa inicial de integração

## O que foi adicionado

- Cartão ATIVAR/DESATIVAR AGENTE na Dashboard.
- Preferência persistente para estado ligado/desligado.
- Agendamento periódico com WorkManager, intervalo de 10 horas e requisito de rede.
- Auditoria inicial ao ativar e auditoria periódica dos links já armazenados em `CatalogItem.url`.
- Registro de resultado resumido em SharedPreferences e detalhes no `AppLogger`.

## Limites desta etapa

Esta versão é uma base operacional de agendamento e auditoria de disponibilidade HTTP. Ela **não** contém ainda modelo GGUF/llama.cpp, automação WebView, rastreamento de tokens, descoberta de jogos ou atualização/substituição automática de URLs. A auditoria usa HTTP HEAD; alguns servidores bloqueiam HEAD, então esses casos aparecem como não verificáveis e não são tratados como links expirados.

A navegação por WebView depende de uma Activity visível; o Worker executa apenas tarefas de rede em segundo plano. O Android pode atrasar o ciclo periódico por Doze, economia de bateria ou restrições do fabricante. Dez horas é o intervalo solicitado, não um horário exato garantido.

## Como testar

1. Abra o GTSTORE.
2. Na tela inicial, toque em ATIVAR AGENTE.
3. O WorkManager agenda uma auditoria inicial e as seguintes a cada 10 horas (aproximadamente).
4. Consulte o resumo no cartão e os detalhes no log do aplicativo.
5. Toque em DESATIVAR AGENTE para cancelar os trabalhos futuros.

## Próximas etapas

1. Definir e testar uma fonte de catálogo cujo acesso e reutilização sejam autorizados.
2. Implementar scanner paginado e extração de metadados para essa fonte.
3. Integrar a navegação WebView em primeiro plano e recuperação de tarefas interrompidas.
4. Integrar modelo local GGUF e validar saídas estruturadas contra uma lista de ações permitidas.
5. Implementar atualização de URL somente após validar o novo link e preservar o anterior em histórico.

## Build

Foi tentado `./gradlew assembleDebug`, mas o ambiente de execução não tinha acesso à internet para baixar a distribuição Gradle 8.13 (`UnknownHostException: services.gradle.org`). Portanto, esta alteração ainda precisa ser compilada pelo GitHub Actions do projeto.
