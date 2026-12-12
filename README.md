# HQTranslate

Tradutor offline de tela para **HQs e Mangás** no Android, projetado especialmente para celulares com **4 GB de RAM**.

## Principais recursos
- **Botão lateral flutuante:** clique para traduzir a tela atual sem sair do seu leitor de HQ/Mangá.
- **Auto-ocultar ao rolar:** mexeu o dedo para cima ou para baixo, a tradução some automaticamente.
- **Cache inteligente de tela (`dHash` 64-bit):** se clicar novamente no botão lateral na mesma página, restaura a tradução anterior instantaneamente sem gastar CPU.
- **Detecção em grade ("quadradinhos") + ML Kit OCR offline:** encontra as caixas de texto e amostra a cor de fundo do balão para aplicar uma máscara limpa.
- **Ordem de leitura automática (HQ vs. Mangá):** analisa se a tela é preto e branco (**Mangá ← direita para esquerda**) ou colorida (**HQ → esquerda para direita**), com opção de troca rápida segurando o botão lateral.
- **Arquitetura em 2 estágios + memória de contexto:**
  1. **Estágio 1 (instantâneo, ~50 MB RAM):** tradutor neural offline (ML Kit EN → PT) mostra a máscara em milissegundos.
  2. **Estágio 2 (Mini-LLM Revisora):** compara o texto original em inglês, o rascunho em português, o histórico das falas anteriores e o glossário para polir apenas as falas que precisam de ajuste (aceita arquivo local `.task` de Mini-LLM MediaPipe GenAI ou roda no modo revisor leve zero-RAM).
- **Filtro de Onomatopeias (SFX):** ignora sons soltos (*BOOM, CRACK, WHOOSH*) para não cobrir a arte.
- **Mini-Glossário por HQ:** cadastre nomes de personagens, gênero (*Ele/Ela*) e termos fixos por obra.
- **Gestão Inteligente de RAM (4 GB):** descarrega automaticamente a Mini-LLM da RAM após minutos de inatividade (padrão: 2 min) e responde a `onTrimMemory`.
- **Espiar original:** pressione e segure qualquer balão traduzido para ver o texto original em inglês.

## Como baixar o APK pronto pelo GitHub
1. Abra a aba **Actions** deste repositório.
2. Clique no workflow **Build Android APK** mais recente com status verde.
3. Baixe o artefato **HQTranslate-debug-apk**, extraia o `app-debug.apk` e instale no seu Android.
