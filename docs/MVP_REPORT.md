# Relatório do MVP Web

Atualizado em 2026-12-05. Este relatório registra a validação local do port; não representa uma implantação em produção.

## Resumo

O repositório agora contém o player React/TypeScript e a API Ktor/JVM na mesma imagem, o alvo JVM do motor SMART original, PostgreSQL com pgvector, FFmpeg e o operador ONNX C++ original. A autenticação privada, a biblioteca local, extração de capas e reprodução por HTTP Range foram exercitadas em containers.

A prova de inferência concluiu três arquivos WAV sintéticos: três embeddings persistidos, duas faixas semelhantes retornadas e duas faixas produzidas pela SMART Queue. O modelo acústico original também processou 134 MP3 reais da biblioteca indicada pelo usuário, `/home/vhlima/Músicas`; os 134 embeddings de áudio permanecem persistidos. Os metadados dos 1.661 MP3 suportados foram indexados e estão disponíveis na interface. A última análise foi interrompida pela recriação do container durante a build, depois de 134 faixas, e o backend registrou corretamente o job como interrompido. Ela pode ser solicitada novamente pela Administração.

O ambiente pode ser aberto localmente em `http://127.0.0.1:18080`. O Owner de validação é `demo-owner`; a senha de teste foi fornecida na conversa e não está gravada no repositório.

## Arquitetura executada

- **Aplicação:** frontend estático servido pelo Ktor, API autenticada, streaming, catálogo, indexador e motor SMART no mesmo container, executado como UID 10001.
- **Motor:** código comum de `core/smart` compilado pelo novo alvo `core/smart-jvm`; ONNX Runtime JVM 1.26.0, modelo de áudio original e `libljq4.so` compilada de `core/ort-ops`.
- **Dados:** PostgreSQL 17 com pgvector, migração SQL versionada, papéis e sessões, catálogo, vetores, playlists, favoritos, histórico, preferências e progresso de análise.
- **Áudio:** scanner recursivo sob `/music`; FFprobe para tags, duração e capa incorporada; FFmpeg para decodificação PCM, capa e transcodificação quando necessária.
- **Containers:** `application` e `database`; banco não publica porta no host. O container de aplicação monta `/home/vhlima/Músicas` como `/music`, somente leitura. A seleção da origem local é feita em `MUSIC_HOST_PATH`, não por um seletor de caminhos no navegador.
- **Rede:** a publicação de desenvolvimento é `127.0.0.1:18080 -> 8080`; o Compose de produção prevê `dokploy-network` e as labels de Traefik, mas não foi implantado nem testado em produção.

## Decisões técnicas

- Os módulos móveis permanecem no lugar. A UI Web substitui Compose; FFmpeg substitui MediaCodec/AVFoundation; o adapter JVM substitui o backend ONNX Android/iOS.
- O cálculo SMART permanece no Kotlin original. pgvector guarda embeddings; recomendações e SMART Queue foram executadas pelo `SimilarityEngine` original.
- A biblioteca é um volume read-only; o backend aceita apenas IDs de faixas do catálogo e resolve caminhos relativos sob `/music`.
- Uma descoberta da prova de inferência mostrou que fechar `SessionOptions` podia descarregar a biblioteca dos operadores ainda referenciada pela sessão ONNX. O adapter JVM agora mantém `libljq4` carregada pelo tempo de vida da JVM.
- O processo registra jobs de análise interrompidos como `FAILED` na inicialização seguinte, em vez de deixá-los indefinidamente como `RUNNING`.
- As capas MP3 usam a primeira stream de vídeo já identificada pelo FFprobe como arte incorporada. O FFmpeg precisa sobrescrever o arquivo temporário que a API cria antes de iniciar a extração.
- Integrações externas permanecem fora da configuração padrão. A pesquisa de fontes, licenças, limites e privacidade está em [`docs/EXTERNAL_APIS.md`](EXTERNAL_APIS.md).

## Funcionalidades e validação

| Área | Estado observado |
|---|---|
| Login do Owner | Login local retornou HTTP 200; Owner provisionado pelo comando local interativo. |
| Acesso anônimo | `GET /api/library/tracks` sem sessão retornou HTTP 401. |
| Biblioteca real | Scanner descobriu 1.661 MP3; API retornou título, artista, álbum, gênero, ano, duração e URL de capa para faixas com arte incorporada. |
| Capas | O endpoint autenticado para uma faixa da biblioteca respondeu HTTP 200, `image/jpeg`, 19.316 bytes. A extração via FFmpeg usa a primeira stream de imagem incorporada. |
| Streaming | WAV sintético aceitou Range e retornou HTTP 206 (100 bytes). MP3 da biblioteca local aceitou Range e retornou HTTP 206, `audio/mpeg` (4.096 bytes). |
| ONNX original | Três arquivos WAV de tom sintetizado foram decodificados/analisados: `succeeded=3`, `failed=0`; os embeddings foram persistidos. Isso prova integração do pipeline, não qualidade de recomendação musical real. |
| Similaridade acústica | Consulta sobre um fixture retornou dois vizinhos com scores observados de 0,9655 e 0,9130. |
| SMART Queue | Endpoint retornou duas faixas para a semente sintética, via engine original. |
| Embeddings reais | O banco contém 134 vetores `audio`, 1.661 vetores `text` e 1.572 vetores `semantic_text`; os embeddings de áudio correspondem ao processamento de arquivos da biblioteca real. |
| Persistência | Owner, catálogo, vetores e jobs sobreviveram à recriação do container de aplicação. O job mais recente tem `total=1661`, `metadata_processed=1661`, `succeeded=134`, `failed=0` e foi encerrado como `FAILED` com motivo `Interrupted by application restart`; os 134 vetores existentes foram preservados. |
| Interface | HTML servido em HTTP 200; frontend compilou e o container está saudável. Chromium headless validou o fluxo de Administração em banco limpo: estado inicial, primeira indexação, polling, conclusão e isolamento de falha do módulo de indexação. Não houve validação manual em diferentes navegadores/dispositivos. |

## Comandos locais

Na validação desta sessão:

```sh
http://127.0.0.1:18080
```

O container escuta `8080`; a porta do host é configurada por `APP_BIND_PORT`. O Compose local usa a variável `MUSIC_HOST_PATH=/home/vhlima/Músicas`, e o mount dentro do container é `/music:ro`. Para outra instalação, veja o procedimento e o provisionamento inicial em [`README.md`](../README.md). A porta 5432 do banco não é publicada.

## Testes e builds

- `:smart-jvm:jvmTest`: 759 testes passaram em 100 suites.
- `./gradlew -p backend test installDist --no-daemon --no-configuration-cache`: build e testes do backend passaram.
- `npm run build`: TypeScript e Vite concluíram com sucesso.
- `podman build --format docker --tag localhost/latentjam-web:local --file Dockerfile .`: compilou React, `libljq4`, backend e produziu a imagem local. O container foi recriado com a imagem final; aplicação e banco aparecem saudáveis.
- Testes de Range e caminhos de mídia fazem parte dos testes Kotlin. As verificações HTTP/ONNX descritas acima foram feitas contra os containers reais; não foram substituídas por mocks.
- Regressão de instalação limpa: banco PostgreSQL isolado, Owner provisionado e autenticado, `GET /api/admin/index` retornou `IDLE` sem gravar job fictício; início via UI catalogou 25 faixas e persistiu 25 embeddings. O status atualizou por polling; erro HTTP 503 injetado no módulo de indexação não escondeu a seção de membros. Detalhes em [`BUGFIX_INITIAL_INDEXING.md`](BUGFIX_INITIAL_INDEXING.md).

## Consumo observado

Durante a leitura e análise de metadados de `/home/vhlima/Músicas`, `podman stats` registrou em uma amostra aproximadamente 377 MB usados pela aplicação (limite configurado em 1,5 GiB) e 40 MB pelo banco (limite de 768 MiB); uma leitura registrou CPU média da aplicação em 54,6%. A amostra incluiu subprocessos FFprobe sequenciais e I/O de cerca de 1,16 GB. Esses valores são observações do ambiente de desenvolvimento, não benchmark da VPS e não previsão de duração para a análise neural de todas as faixas.

## Limitações e trabalho pendente

- A análise neural completa da coleção de 1.661 faixas não foi executada. Foram analisadas 134 faixas reais antes de uma recriação da aplicação interromper o job; embeddings já persistidos permanecem no banco. O Owner pode solicitar nova análise para continuar.
- A UI ainda não escolhe uma pasta do filesystem. A origem é a variável `MUSIC_HOST_PATH` do host que executa o Docker; para segurança, não há endpoint para fornecer caminho arbitrário.
- Não foi feita inspeção visual real em desktop/mobile nem teste manual de autoplay, reprodução em background e crossfade no navegador.
- Criação de membros, renovação/revogação de refresh token, separação completa entre dois usuários, playlist/favoritos/histórico e edição de playlists não foram exercitados de ponta a ponta nesta sessão.
- A indexação de novos arquivos sincronizados após a indexação inicial não foi testada; o scanner usa tamanho e `mtime` para evitar reprocessar arquivos inalterados.
- O funcionamento atrás de Traefik/Dokploy, HTTPS, backups/restores e comportamento em reinicializações da VPS não foi validado.
- Nenhuma API pública de letra, metadados ou imagens está conectada. A rede padrão do Compose não permite egress. LRCLIB requer esclarecimento de direitos antes de exibir letras; AcoustID requer consentimento e usa chave do usuário a partir de 2027-01-01.
- Não foi feita comparação numérica de áudio entre o FFmpeg Linux e a decodificação Android/iOS em músicas reais.

## Checklist dos critérios de aceitação

Legenda: **OK** = validado; **Parcial** = código presente ou caminho básico verificado, mas falta validação integral; **Pendente** = sem evidência suficiente.

- [x] Imagem Docker multi-stage construída; build Compose local iniciado com PostgreSQL e aplicação.
- [x] PostgreSQL/pgvector saudável; dados persistem após recriação do container da aplicação.
- [x] Owner provisionado e login validado.
- [ ] Owner cria membros e membros autenticam: implementação presente, sem teste integrado nesta sessão.
- [x] Sem cadastro público; APIs de dados exigem sessão.
- [x] Biblioteca reconhecida e metadados disponíveis.
- [x] Capa incorporada extraída e servida pela API (HTTP 200, JPEG).
- [x] Streaming com Range validado para WAV e MP3 local.
- [x] Modelo ONNX original executou em WAVs sintéticos e em 134 MP3s reais; embeddings foram gravados.
- [x] Similaridade acústica e SMART Queue exercitadas no fixture sintético.
- [ ] Crossfade, playlists, favoritos, histórico e isolamento entre dois membros: código presente; teste visual/integrado pendente.
- [ ] Indexação neural dos 1.661 arquivos e validação de atualização incremental após nova sincronização: parcial; 134 faixas reais já analisadas, job reiniciável.
- [ ] Consumo observado no host de produção: pendente; só há medição local.
- [ ] Traefik/Dokploy com domínio real e HTTPS: configuração preparada; implantação não executada.

## Próximos passos recomendados

1. Abrir o player local, conferir capas e fluxo de navegação na tela do usuário.
2. Executar a análise neural da coleção completa quando houver disponibilidade de CPU; o Owner pode retomá-la pela Administração.
3. Validar criação de membro, playlists, favoritos, histórico, crossfade e dados isolados com duas contas de teste.
4. Antes de produção, testar Dokploy/Traefik, HTTPS, backup, restauração e consumo da análise neural na VPS.
5. Manter letras fora do MVP até a autorização estar clara; adicionar enriquecimento externo somente como opt-in, conforme [`docs/EXTERNAL_APIS.md`](EXTERNAL_APIS.md).
