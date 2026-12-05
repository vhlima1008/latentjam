# Análise do LatentJam original para o port Web

Data da auditoria inicial: 2026-12-04  
Validação do port JVM/Web: 2026-12-05. A auditoria preserva o estado original observado antes das adaptações descritas neste repositório.

## Resumo

O LatentJam já separa a lógica musical dos adaptadores de plataforma. O motor SMART, a cadeia de recomendação, os tipos da biblioteca, a leitura de tags e os modelos estão no repositório e podem orientar diretamente a versão Web. No estado inicial auditado, o aplicativo só configurava alvos Android e iOS; o port adicionou um alvo JVM de servidor e a aplicação React/Ktor descritos no relatório do MVP.

A parte neural é tecnicamente portável para Linux: o contrato do encoder é um tensor mono de 320.000 amostras a 32 kHz e um vetor L2 normalizado de 960 dimensões. O modelo de áudio contém a operação ONNX customizada `Q4Conv1x1`; o código C++ e os cabeçalhos ORT usados para registrá-la estão no repositório e o próprio `core/ort-ops` documenta build host com CMake. O que precisa ser substituído no servidor é a decodificação MediaCodec/AVFoundation e a ligação de plataforma ao ONNX Runtime.

O motor de produção não é só uma consulta de vizinhos. SMART recupera candidatos acústicos e de artista, incorpora playlists marcadas, usa sinais semânticos e pessoais e constrói uma cadeia com continuidade, higiene de fila e ordenação de transições. A portagem deve manter essa matemática no Kotlin comum sempre que a configuração JVM permitir; pgvector pode armazenar vetores e acelerar a recuperação, mas não deve redefinir o ranqueador.

## Estrutura e dependências

| Módulo | Responsabilidade | Base reutilizável |
|---|---|---|
| `core/smart` | `SimilarityEngine`, embeddings, índice vetorial, SMART Chain, modelos de texto e artista | A maior parte de `src/commonMain` é Kotlin comum; os adaptadores atuais estão em `androidMain` e `iosMain` |
| `core/library` | Catálogo, agrupamento de artistas/álbuns, playlists e codecs de tags ID3, FLAC, MP4 e Ogg | Modelos e regras em `commonMain`; descoberta dos arquivos é específica de plataforma |
| `core/history` | Eventos de escuta, favoritos, impressões, métricas e evidências pessoais | Regras de domínio em `commonMain`; stores atuais usam arquivos por plataforma |
| `core/playback` | Fila e contratos de reprodução, equalização e transições | Tipos/regras compartilháveis; integração com Media3 e AVAudioEngine é nativa |
| `composeApp` | Interface Compose compartilhada e fluxos de produto | Conceitos visuais e fluxos são referência; Compose não serve como frontend Web React |
| `core/ort-ops` | Operadores ONNX Q4 e dot products LatentJam | `ljq4.cc` é código C++ host; o build CMake host já está documentado |
| `core/audio-dsp` | DSP e componentes C/C++ usados no cliente Android | Reuso seletivo; os bindings e algumas rotinas dependem do NDK/Android |
| `androidApp`, `iosApp` | Empacotamento, recursos e integração nativa | Não são o runtime do servidor |

As dependências Gradle atuais são Kotlin 2.3.10, Gradle 9.4.1, Koin 4.2.1 e ONNX Runtime Android 1.26.0. `settings.gradle.kts` inclui somente módulos do cliente; os plugins Android/Kotlin Multiplatform e os alvos atuais não produzem um artefato JVM de servidor.

## Motor de recomendação e SMART Queue

- `core/smart/src/commonMain/.../DefaultSimilarityEngine.kt` contém o ciclo de inicialização, reconciliação do catálogo, indexação, invalidação de vetores e consultas.
- `VectorIndex` define operações de armazenamento e busca; `InMemoryVectorIndex` implementa a busca local por similaridade cosseno. A abstração permite outro armazenamento sem alterar o contrato do motor.
- `core/smart/src/commonMain/.../chain/SmartChain.kt` monta a fila SMART. A cadeia pontua a relação com a faixa anterior e com a semente, usa recursos acústicos/semânticos e continuidade de fila; módulos como `ThemePool`, `PersonalTerm`, `MetadataRerank`, `RecencyRerank` e `JourneySequencer` tratam sinais e regras adicionais.
- `TrackTypes.kt` define `TrackId`, `TrackDescriptor` e `ListeningContext`; a identidade do arquivo tem `sourceRevision`, para invalidar análises quando os bytes mudam.
- A busca vetorial em memória é exata no contrato atual. Um port pode manter os vetores lidos no Kotlin e chamar o mesmo motor; pgvector é útil para persistência e recuperação, mas deve ser comparado contra o ranking original antes de substituir o caminho de consulta.
- O histórico e a preferência pertencem ao listener. As embeddings representam o arquivo e podem ser compartilhadas pela família; sinais pessoais não devem ser gravados globalmente.

## Pipeline acústico e modelos

1. O backend Android atual abre o `audioUri` com `MediaExtractor` e `MediaCodec`; o iOS usa AVFoundation e o host Swift.
2. Para faixas acima de 10 segundos, a lógica de embedding escolhe recortes determinísticos em 20%, 50% e 80%; faixa curta ou duração desconhecida usa um recorte. Áudio válido é tratado segundo `WindowCoverage` para não embutir silêncio artificial.
3. Cada recorte é convertido para mono/32 kHz e recebe até três tentativas de ganho (1, 0,5 e 0,25) quando a saída do modelo não é utilizável.
4. O encoder `mnv4_audio.onnx` recebe `[1, 320000]` em `waveform` e produz `[1, 960]` em `embedding`. Os vetores dos recortes bem-sucedidos são somados e normalizados em L2.
5. `universal_semantic_head.onnx` classifica embeddings em 27 rótulos. Sua versão declara o encoder no qual foi ajustado; o backend verifica essa relação.
6. O encoder de áudio usa a operação customizada `Q4Conv1x1`. Carregar o grafo sem registrar `libljq4` não é uma prova válida de inferência. `core/ort-ops/src/main/cpp/CMakeLists.txt` tem configuração host; o header C da versão ORT foi vendorizado.
7. Os assets ficam em `androidApp/src/main/assets/ml` e `iosApp/iosApp/ml`. As cópias conferem a mesma família de modelos. A versão do encoder é `mnv4-960-clean-a0-fma-v1-p50q4aq`; o head declara essa mesma versão.

Para Linux, a adaptação direta é FFmpeg invocado com argumentos separados (sem shell), decodificando somente os recortes pedidos para PCM mono/32 kHz, e ONNX Runtime Java/JVM com a biblioteca customizada compilada para a arquitetura da imagem. O contrato tensorial e o operador são reaproveitáveis; o remapeamento de canais e o resampler do FFmpeg não são byte a byte o mesmo caminho de MediaCodec/AVFoundation e precisam de validação de paridade com fixtures reais.

## Biblioteca, metadados e reprodução

- `core/library` possui codecs e modelos de tags reutilizáveis, mas `MusicLibrary` é uma interface: a implementação Android consulta MediaStore e a iOS lê a biblioteca/importações disponíveis ao aplicativo.
- O servidor não deve chamar os adaptadores móveis. Deve enumerar `/music` recursivamente, extrair tags/capas por arquivo e usar tamanho + `mtime` (ou hash quando necessário) como revisão incremental estável. IDs Web devem derivar de um caminho relativo normalizado, sem aceitar caminho recebido do cliente.
- Stores originais de vetor, catálogo e histórico são locais/por dispositivo; não formam um schema de PostgreSQL compartilhado e familiar. O port requer migrations e isolamento por `user_id` para dados pessoais.
- Android toca com Media3/ExoPlayer; iOS usa AVAudioEngine ou MPMusicPlayerController conforme a fonte. Essas APIs não existem no navegador. O player Web deve usar HTMLMediaElement e Web Audio API.
- O projeto original já implementa crossfade, mas parte do comportamento está junto ao player nativo. A regra de duração e os princípios visuais podem ser preservados; a transição Web precisa de duas fontes preparadas e controle de ganho via Web Audio.

## Classificação dos componentes

### Reutilizáveis sem modificações

- Regras puras de seleção/ranqueamento, normalização e estruturas de domínio de `core/smart/src/commonMain` quando compiladas num alvo JVM compatível.
- Modelos originais e versões associadas, com seus avisos ao lado dos arquivos.
- Regras puras de tags, agrupamento e formatação de `core/library/src/commonMain`.
- Regras de histórico, favoritos e preferências de `core/history/src/commonMain`, separadas de seus stores móveis.
- Código C++ Q4/ORT em `core/ort-ops`, sujeito a build e comparação na imagem Linux escolhida.

### Reutilizáveis mediante adaptação

- `SimilarityEngine` e `SmartChain`: requerem alvo JVM, implementações JVM das declarações `expect`, backend ONNX JVM, clock e armazenamento persistente.
- Pré-processamento acústico: preservar dimensões, recortes, tentativas de ganho, cobertura e normalização; trocar MediaCodec/AVFoundation por FFmpeg e medir diferenças.
- Catálogo e histórico: preservar os tipos/regras, trocar arquivos locais e stores em memória por PostgreSQL e migrations.
- Biblioteca: adaptar leitura dos codecs e IDs para paths controlados sob a raiz montada, em modo read-only.
- Player, fila e crossfade: preservar a experiência e os comportamentos de alto nível; substituir as APIs nativas por HTMLMediaElement/Web Audio.
- Interface: reaproveitar logo, tipografia permitida, cores e fluxos visuais; implementar React/TypeScript e componentes shadcn/ui.

### Incompatíveis com Web/JVM sem substituição

- `MediaExtractor`, `MediaCodec`, `Context`, `Uri`, `ContentResolver`, MediaStore, Media3, WorkManager, `ActivityManager` e APIs equivalentes do Android.
- AVFoundation, MusicKit e chamadas Swift/CocoaPods da integração iOS.
- Compose Multiplatform como implementação da UI Web React.
- Persistência ligada a arquivos internos e permissões dos aplicativos móveis.

### Componentes que precisam ser substituídos

- Descoberta por MediaStore/MusicKit: scanner recursivo da biblioteca montada.
- Decodificação: FFmpeg com execução de processo sem shell e limites de concorrência/tempo.
- Sessão mobile de ONNX: ONNX Runtime JVM/Linux, carregado uma vez por processo, com `libljq4` registrado.
- Player nativo: endpoints autenticados com Range e player de navegador com Web Audio.
- Stores móveis: PostgreSQL/pgvector e migrations, mantendo embeddings compartilhados e dados do usuário isolados.
- Interface Compose: frontend React/TypeScript/shadcn servido pelo Ktor.
- Sessões locais: autenticação privada OWNER/MEMBER com tokens rotativos e autorização na API.

## Licenciamento

O código original declara Apache-2.0 (`LICENSE`, `NOTICE`). O `LICENSE-MODEL.txt` ao lado dos modelos informa Apache-2.0 para os modelos LatentJam e CC0-1.0 para `music_entities_250k.bin`, além de atribuições para FMA, EfficientAT, timm, MiniLM e outros insumos. Os cabeçalhos e avisos de terceiros de `core/ort-ops/src/main/cpp/vendor` também precisam acompanhar qualquer redistribuição. A licença da fonte ALSINA da página em `website/fonts` é separada e deve ser mantida se essa fonte for reutilizada. Esta auditoria não substitui revisão jurídica de um pacote de distribuição final.

## Estratégia de port baseada na auditoria

1. Preservar este monorepo e adicionar `frontend/` e `backend/` sem mover os módulos móveis.
2. Manter backend e frontend na imagem de aplicação; usar somente um segundo container PostgreSQL com pgvector.
3. O alvo Gradle JVM foi adicionado em `core/smart-jvm` e usa diretamente as implementações `commonMain` do motor. `:smart-jvm:jvmTest` passou com 759 testes; `backend test installDist` também concluiu com sucesso.
4. A inferência foi validada em Linux no container com o encoder original `mnv4_audio.onnx`, FFmpeg e `libljq4`. A primeira execução revelou que fechar `SessionOptions` descarregava a biblioteca dos operadores enquanto uma sessão ainda mantinha callbacks; a adaptação JVM agora mantém a biblioteca carregada durante a vida do processo. Três arquivos WAV sintéticos foram decodificados e analisados, e o motor retornou embeddings utilizáveis.
5. O vetor float32 original é persistido em PostgreSQL/pgvector, mas o ranking e as consultas da SMART continuam pelo motor Kotlin original. A consulta de similaridade e a geração de SMART Queue foram exercitadas com os embeddings gerados no container.
6. O ambiente implementa autenticação privada, catálogo, streaming HTTP Range e análise assíncrona limitada. Os resultados e limites medidos constam em `docs/MVP_REPORT.md`; as diferenças de resampling e a qualidade de recomendação em bibliotecas musicais reais ainda requerem validação com a coleção do usuário.

## Camada de metadados adicionada ao port

A auditoria dos metadados do cliente indicou que os codecs de tags do módulo `core/library` são úteis como referência, mas o backend já tinha um scanner com FFprobe e IDs de arquivo próprios. A implementação Web mantém esse scanner e amplia sua saída para variantes de tags Picard, identificadores MusicBrainz/ISRC/AcoustID e propriedades técnicas. Não grava tags nos arquivos nem altera `tracks.id`, embeddings, histórico, playlists ou favoritos.

O Music Metadata Service agora é um módulo Ktor independente dos contratos dos provedores. Usa MusicBrainz para identidade, Cover Art Archive para capas, Wikidata e Wikimedia Commons para enriquecimento contextual e imagens com licença/atribuição verificadas. TheAudioDB, Last.fm, Fanart.tv e AcoustID são adaptadores configuráveis, desativados por padrão quando não há configuração explícita. PostgreSQL guarda relacionamentos canônicos, proveniência, resultados de correspondência, artwork permitido, cache e jobs duráveis; o processamento de metadados é separado da fila ONNX.

O MBID de recording não é chave única para arquivos: o ID físico local continua sendo o SHA-256 do caminho relativo, e a duplicidade por gravação confirmada é apenas sinalizada para revisão. Correspondências ambíguas permanecem pendentes. A API entrega DTOs internos e não devolve respostas brutas de provedores; consultas de navegação usam o PostgreSQL e a reprodução não depende de disponibilidade externa.

Estado da validação externa: MusicBrainz retornou HTTP 503 em duas chamadas iniciais e HTTP 200 em consulta posterior. O primeiro candidato textual era de outra edição e foi encaminhado a revisão; com o Recording MBID alinhado ao Release, o worker do backend concluiu o match. Wikidata e Cover Art Archive também tiveram respostas 2xx reais. O Commons retornou uma imagem CC BY-SA com restrição de personalidade e a política a rejeitou corretamente. A imagem CAA foi entregue pelo endpoint autenticado do backend. A implementação, contratos, termos consultados e limitações estão em [`docs/METADATA_ARCHITECTURE.md`](METADATA_ARCHITECTURE.md), [`docs/METADATA_API.md`](METADATA_API.md), [`docs/METADATA_PROVIDERS.md`](METADATA_PROVIDERS.md) e [`docs/METADATA_REPORT.md`](METADATA_REPORT.md).

## Evidências consultadas

- `settings.gradle.kts`, `gradle/libs.versions.toml` e os `build.gradle.kts` dos módulos.
- `README.md`, seção “How SMART works”, “One engine, two platforms” e “Project layout”.
- `core/smart/src/commonMain/.../SimilarityEngine.kt`, `DefaultSimilarityEngine.kt`, `TrackTypes.kt`, `VectorIndex.kt` e `chain/SmartChain.kt`.
- `core/smart/src/androidMain/.../EmbeddingBackend.android.kt` e `AndroidAudioDecoder.kt`.
- `core/ort-ops/src/main/cpp/CMakeLists.txt`, `ljq4.cc` e `vendor/onnxruntime/onnxruntime_c_api.h`.
- Assets e avisos em `androidApp/src/main/assets/ml` e `iosApp/iosApp/ml`.
- `core/library`, `core/history` e `core/playback`, incluindo os alvos Android/iOS.
- `core/smart-jvm`, `backend`, `frontend`, Docker Compose e os testes do container usados na validação Linux de 2026-12-05.
