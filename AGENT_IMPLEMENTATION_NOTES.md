# GTSTORE AI Agent - implementação inicial

## Comportamento incluído
- O botão ATIVAR AGENTE solicita uma URL HTTP/HTTPS do catálogo Homebrew.
- A URL é persistida em `GTSTORE_AI_AGENT` e reutilizada nas execuções seguintes.
- WorkManager agenda uma execução inicial e uma execução periódica a cada 10 horas (intervalo aproximado, sujeito às políticas do Android).
- O worker percorre até 60 páginas públicas do domínio inicial, com profundidade máxima 3.
- Links de download `.pkg` encontrados em páginas percorridas podem estar em CDN externo; o agente não percorre páginas de outros domínios.
- Cada link candidato é passado ao `CatalogManager.registerOrUpdateCaptured`, que usa `RemotePkgReader` para validar se o conteúdo é um PKG reconhecível antes do cadastro.
- Ao final, o worker audita os links que já estão no catálogo e grava resumo no log/preferências.
- Desativar o agente cancela os trabalhos únicos e periódicos.

## Limitações conhecidas desta versão
- A varredura em segundo plano usa HTML público estático (Jsoup); páginas que constroem todo o catálogo via JavaScript, exigem login, CAPTCHA ou interação complexa podem não ser lidas.
- Esta entrega ainda não incorpora pesos GGUF nem um LLM local. A interpretação é baseada em regras e validação pelo `RemotePkgReader`; o motor de IA local real é uma etapa separada.
- Não há garantia de que todo token possa ser renovado: isso depende de a fonte publicar um novo link público e identificável.
- O WorkManager não executa em horário exato; Doze, bateria e conectividade podem atrasar a janela de 10 horas.
- A fonte deve ser um catálogo Homebrew que o usuário tenha autorização para consultar e cujos arquivos tenha autorização para cadastrar/distribuir.

## Build
Execute `./gradlew assembleDebug` no GitHub Actions ou em ambiente Android/Gradle com acesso aos repositórios Maven.
