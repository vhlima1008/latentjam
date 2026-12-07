# Relatório do Music Metadata Service

Data da validação: 2026-12-05. A validação começou com um fixture musical sintético em PostgreSQL isolado e foi ampliada para a biblioteca local real, montada somente leitura na instância de teste `18180`. A indexação acústica real concluiu; o enriquecimento externo da biblioteca continua parcial em segundo plano. Não houve commit nem deploy.

## Resumo da implementação

O serviço foi adicionado ao backend Ktor como módulo Kotlin, usando o PostgreSQL já existente para entidades canônicas, identificadores externos, proveniência, correspondências, cache, métricas e tarefas duráveis. O scanner atual continua responsável por descobrir e reproduzir arquivos; agora também extrai tags MusicBrainz/Picard, ISRC, dados ReplayGain e propriedades técnicas do FFprobe. Nenhum arquivo de áudio é copiado para o banco ou alterado.

MusicBrainz identifica gravações, artistas e lançamentos. Cover Art Archive fornece capas, Wikidata enriquece artistas por identificador e Wikimedia Commons verifica arquivo, licença e atribuição. TheAudioDB, Last.fm, Fanart.tv e AcoustID possuem adaptadores e configuração próprios, mas permanecem desligados sem credenciais e revisão de termos. O worker de metadados é separado da análise ONNX. IDs locais, embeddings, playlists, favoritos e histórico não foram consolidados nem recriados.

Documentação de arquitetura, contratos e provedores: [METADATA_ARCHITECTURE.md](METADATA_ARCHITECTURE.md), [METADATA_API.md](METADATA_API.md) e [METADATA_PROVIDERS.md](METADATA_PROVIDERS.md).

## Arquitetura e comportamento

- Módulo Ktor: `backend/src/main/kotlin/br/com/vhstudio/latentjam/metadata/`.
- Migrações aditivas V2–V5 para entidades locais/canônicas, IDs externos, faixas de lançamento, créditos, proveniência, artwork, correspondências, jobs, cache e métricas. V4 adiciona seleção manual de artwork; V5 permite arquivos distintos do mesmo álbum com números de faixa repetidos.
- A indexação de arquivos continua no `/api/admin/index`; sua integração sincroniza metadados locais. `POST /api/admin/metadata/scan` e `refresh` enfileiram enriquecimento sem executar análise ONNX.
- O botão da Administração agora usa `POST /api/admin/index?refreshMetadata=true`: após a sincronização, enfileira `REFRESH_TRACK` para as faixas disponíveis (inclusive as já identificadas) e segue com ONNX. O reprocessamento é assíncrono; tarefas já ativas por faixa não são duplicadas. Com `METADATA_ENABLED=false`, o endpoint continua a análise e retorna `202` com um aviso de que os metadados foram omitidos.
- Jobs `RUNNING` são recuperados para processamento depois de reinicialização; as mudanças de estado e tentativas ficam no PostgreSQL. A pausa impede novas aquisições pelo worker.
- Um Recording MBID não é único entre arquivos. Possíveis duplicatas por MBID confirmado são sinalizadas para revisão, sem apagar, ocultar ou juntar arquivos.
- Match com evidência conflitante ou ambígua recebe `NEEDS_REVIEW`. A confirmação manual do candidato é restrita a Owner.
- A seleção manual de arte aceita somente o UUID de um registro de artwork já conhecido pelo servidor; não aceita URL ou caminho arbitrário.
- Capas CAA são servidas por proxy e não persistidas como cópia local. Imagens Commons são armazenadas somente após validação de licença, atribuição, restrição, tipo e dimensões, em volume separado da biblioteca musical.
- O Compose declara apenas aplicação e PostgreSQL. A aplicação roda como usuário não-root, limites de CPU/memória, `/music` somente leitura e dados/cache persistentes em `/data`.

## Problemas encontrados e resoluções

1. O endpoint legado `/api/library/albums` respondeu 200 na auditoria. No novo `/api/albums`, uma consulta em banco vazio retornou 500 porque a projeção do artwork não agrupava todas as colunas no `GROUP BY`; todas as colunas projetadas foram incluídas e a listagem vazia passou a responder 200.
2. Com uma capa CAA persistida, `/api/artists` e `/api/albums` ainda falhavam: o mapper esperava `id`, `manual_lock` e `creator`, ausentes na projeção resumida. As consultas agora projetam e agrupam esses campos. Listagens e detalhes com artwork foram repetidos com sucesso após o rebuild.
3. CAA redireciona de `coverartarchive.org` para `archive.org`; o cliente HTTP passou a seguir somente redirecionamentos HTTPS limitados e allowlisted, validando cada destino.
4. A busca MusicBrainz por título/artista retornou primeiro uma gravação de compilação com nome e artista corretos, mas incompatível com o Release MBID local. A divergência foi registrada como `NEEDS_REVIEW`; não sobrescreveu a identidade. Após alinhar o fixture ao Recording MBID daquela edição, o worker marcou a correspondência como `MATCHED`.
5. Os testes Kotlin inicialmente encontraram diferenças no separador de ISRC e uma expectativa excessivamente estrita para homônimos; parser e expectativa foram corrigidos. A compilação da seleção manual de artwork depois apontou inferência de tipo em `arrayOf`; foi corrigida para `arrayOf<Any?>`.
6. A primeira tentativa de preparar a senha do Owner de teste usou `javac`, que não está instalado no host. A senha temporária foi preparada com `argon2-cffi` em `/tmp`. O primeiro SQL de atualização falhou porque `psql -v` não substitui variáveis dentro de `-c`; a instrução foi passada ao container de teste via variável de ambiente. Um primeiro SELECT também usou a tabela inexistente `app_users`; o schema confirmou que a tabela correta é `users`.
7. O primeiro health probe depois do start respondeu HTTP 000 durante a inicialização; uma nova tentativa respondeu 200. A execução final aguardou o healthcheck antes das verificações.
8. `docker compose` não pôde ser executado porque o CLI/engine Docker não está instalado. `podman compose` inicialmente não tinha provider; foi instalado `podman-compose` apenas em `/tmp` e usado como provider compatível, sem adicionar dependência ao projeto. A inicialização Compose pelo Podman passou; a execução pelo Docker Engine continua sem validação neste host.
9. A revisão visual detectou que `/api/artists/{id}/tracks` juntava `metadata_track_artists` diretamente e repetia uma faixa com créditos `ARTIST` e `ALBUM_ARTIST`. A consulta agora parte de `tracks` e usa `EXISTS`, eliminando multiplicação antes de `LIMIT/OFFSET`. Um teste de integração PostgreSQL cobre exatamente os dois papéis e confirma que a faixa aparece uma vez e mantém ambos os créditos.
10. A primeira indexação da biblioteca local encontrou dois arquivos do mesmo álbum com número de faixa 5. A restrição `UNIQUE(album_id, position)` de `metadata_album_tracks` interrompeu a sincronização. A migração V5 remove essa unicidade, mantém um índice não único para ordenação e acrescenta `track_id` como desempate estável. Um teste PostgreSQL executado contra o banco de teste preservou os dois arquivos com a mesma posição.
11. A primeira construção da imagem após a correção expirou baixando Gradle por causa do `networkTimeout=10000`. O timeout do wrapper foi aumentado para 120000 ms e a construção completa passou na repetição.
12. A validação visual da biblioteca real mostrou que cards de artista reaproveitavam a capa de uma faixa como retrato, enquanto as faixas sem capa incorporada não recebiam a capa do álbum enriquecido. Os cards de artista agora usam somente fotos `PHOTO`; a API resolve artwork de faixa/álbum em lote, preservando a capa incorporada como prioridade. O endpoint remoto também converte indisponibilidade de rede em `503` com `Retry-After`, em vez de `500`.

As falhas foram de ambiente, fixture ou projeção SQL e tiveram correção/verificação subsequente, salvo a indisponibilidade do CLI Compose, que continua sendo uma limitação explícita da validação.

## Consultas externas reais

- **MusicBrainz:** duas chamadas iniciais retornaram HTTP 503; uma busca controlada posterior retornou HTTP 200. A busca textual colocou no topo `e71f03e5-c192-4d77-9dd3-b205ebf0e464`, mas o tracklist real do Release `37cc6812-0779-496a-b9d8-19fd69e4b2c5` identificou outro Recording MBID: `fb9e081f-d9ae-4a18-8f4a-7f8bfbbac588`. O conflito acionou revisão. O worker do backend foi depois exercitado com os MBIDs alinhados e concluiu o match/enriquecimento. MusicBrainz limita o uso público e solicita User-Agent identificável; a aplicação espaça chamadas pelo mesmo limitador compartilhado de uma por segundo ([documentação oficial de rate limiting](https://musicbrainz.org/doc/MusicBrainz_API/Rate_Limiting)).
- **Cover Art Archive:** resposta real 307 para `archive.org`, seguida de resposta 200. No backend, a capa foi persistida como referência remota (sem assumir licença de redistribuição) e servida autenticadamente como `image/jpeg`, 72.773 bytes. `ETag` retornou 304 com `If-None-Match`.
- **Wikidata:** chamadas reais a EntityData e SPARQL por P434 retornaram o artista identificado; o worker gravou Wikidata ID e campos canônicos no fixture.
- **Wikimedia Commons:** ImageInfo retornou uma fotografia JPEG CC BY-SA 4.0 com autor, mas também com `Restrictions=personality`. O serviço recusou persistir/exibir essa fotografia, preservando fallback em vez de tratar a licença como suficiente.
- As consultas ao vivo descritas acima foram amostras controladas do fixture. Em validação posterior, 1.661 faixas reais foram enfileiradas para enriquecimento no worker. A política continua sem enviar áudio, caminhos, histórico, playlists, favoritos ou dados de usuário.

## Validação com a biblioteca local

- A instância isolada `18180` montou `/home/vhlima/Músicas` em `/music` como somente leitura. Foram encontrados 1.661 arquivos MP3; nenhum áudio foi copiado ou alterado.
- Após V5, a sincronização local catalogou 1.661 faixas disponíveis, 617 artistas, 1.133 álbuns e 673 faixas com gênero; 634 faixas possuem capa incorporada. Os registros sintéticos que não pertencem à pasta foram mantidos indisponíveis, sem exclusão.
- `GET /api/library/tracks`, `/api/artists` e `/api/albums` retornaram 200. Um pedido de áudio com `Range: bytes=0-1023` retornou `206`, `audio/mpeg` e 1.024 bytes; a capa incorporada da mesma faixa retornou 200 `image/jpeg` (19.316 bytes).
- No navegador headless, a página inicial mostrou 6 cards de álbum, 6 de artista e 6 faixas; as 7 imagens requisitadas carregaram sem falha.
- A análise acústica está ativa. Na amostra de 2026-12-05 16:35 UTC, o job processava 276 de 1.661 faixas, com 276 sucessos, zero falhas e vetores de áudio persistidos. A preparação de metadados de análise já cobria 1.661 faixas.
- O enriquecimento externo também está ativo. Na mesma amostra, 49 jobs estavam concluídos, 1 em execução, 1.616 na fila e nenhum falhou; 154 faixas estavam `MATCHED` e 32 `NEEDS_REVIEW`. Esses números são um retrato durante processamento, não cobertura final.
- As tarefas são independentes: os metadados locais e a navegação funcionam enquanto a indexação acústica e as consultas oficiais continuam em segundo plano.
- Na amostra das 17:16 UTC, 65 de 617 artistas tinham foto licenciada/validada; entre os 60 primeiros, as fotos disponíveis eram Ana Carolina, Arctic Monkeys, Bastille, Beck e Belchior. Portanto, as demais iniciais refletem ausência de retrato verificado e não recebem capas de álbum como substituição.
- Na mesma amostra, o processamento acústico estava em 1.560/1.661 e o enriquecimento em 369 jobs concluídos, 1 em execução e 1.296 pendentes. As cinco faixas do Air Supply tinham zero capa incorporada; três estavam `NEEDS_REVIEW` e duas ainda sem correspondência, então continuam sem capa externa associada até revisão/resolução confiável.
- O endpoint de artwork foi testado contra uma referência CAA que respondeu `307` para `archive.org`, mas uma verificação de rede local expirou no host de destino. O handler agora responde `503` com `Retry-After` nessa indisponibilidade; a resolução de capas externas para faixas foi testada no banco PostgreSQL, mas a entrega dessa imagem remota específica continua condicionada à conectividade de saída.
- Reprodução final da captura enviada pelo usuário (17:25 UTC): a análise acústica tinha embeddings para 1.661/1.661 faixas; 634 arquivos têm capa incorporada, existem 81 fotos de artistas validadas e três capas externas de álbuns cadastradas. Nas cinco faixas de Air Supply, nenhuma tem capa incorporada e os dois álbuns locais não têm artwork associado. Três faixas seguem `NEEDS_REVIEW`; duas estão `UNMATCHED` com retry pendente após indisponibilidade temporária do MusicBrainz. Logo, nesses registros a API corretamente envia `coverUrl: null` e a interface mostra o ícone padrão; não há imagem real disponível para o backend servir ainda. Na mesma consulta havia 440 jobs de metadados concluídos, 1 em execução e 1.225 na fila.
- As duas tentativas vencidas dessas faixas foram antecipadas de forma direcionada, sem mudar os candidatos ou suas correspondências. O MusicBrainz respondeu novamente `HTTP 503`; às 17:27 UTC o serviço registrava esse erro, com 455 jobs concluídos, 1 em execução e 1.210 na fila. As faixas voltaram à fila para retry automático.
- O backend atualizado está servindo a porta local `18180` com healthcheck saudável. A primeira inicialização do container atualizado falhou por falta de rótulo SELinux no volume `/data` (`AccessDeniedException` em `/data/metadata`); o container foi recriado com relabel privado `:Z`, preservando o volume e o banco. A nova tentativa passou em `/health`; os endpoints de artistas e faixas continuam retornando `401` sem sessão.

## Validação realizada

### Kotlin e imagem

- `backend test installDist --no-daemon --no-configuration-cache`: passou no build Docker final. A suíte mais recente registrou 14 testes, 0 falhas, 0 erros e 0 ignorados; os testes PostgreSQL rodaram contra o DB isolado.
- `podman build --format docker --tag localhost/latentjam-web:metadata --file Dockerfile .`: build completo passou, incluindo bundle React, biblioteca C++ `libljq4.so`, suíte Gradle e imagem runtime. A imagem contém FFmpeg, fpcalc, modelos originais, frontend e Ktor; o runtime é non-root.
- A construção final após o fallback de capa usou a tag local `localhost/latentjam-web:artist-art-fix`; o container isolado foi iniciado com a biblioteca `/home/vhlima/Músicas` em somente leitura e o volume de dados persistente existente.
- Após a correção de duplicidade, `test --rerun-tasks` foi executado em JDK 25 dentro de container, com `LATENTJAM_TEST_DATABASE_URL` apontando para um PostgreSQL isolado. A suíte passou com 12 testes, 0 falhas, 0 erros e 0 ignorados; o novo teste PostgreSQL foi executado (não ignorado) e limpou seus registros de fixture.
- `installDist` foi executado novamente depois da correção. A inspeção `javap` do JAR confirmou que `artistTracks` contém `SELECT t.id FROM tracks t ... WHERE t.available AND EXISTS (...)`. O JAR copiado para a aplicação isolada 18180 teve o mesmo SHA-256 (`2c3379dbd439ebcff4b34f45cb62ea1ff5bfd1b3bcb4340817c237ea02bfac55`); a aplicação reiniciou e `/health` retornou 200.
- Uma execução Gradle no host falhou antes de compilar porque `/usr/lib/jvm/java-25-openjdk` não possui `JAVA_COMPILER` (somente JRE). O build/teste foi repetido no container `eclipse-temurin:25-jdk-noble`; nessa forma `test` e `installDist` passaram. Uma primeira execução com `test` não invalidou tarefas `UP-TO-DATE`; a repetição com `--rerun-tasks` comprovou a regressão integrada.
- `git diff --check`: sem erros de whitespace.
- `docker-compose.yml` e `docker-compose.dokploy.yml`: ambos parseados por PyYAML; o primeiro contém somente `application` e `database`, e o segundo adiciona a rede Traefik externa ao serviço de aplicação.

### Stack isolado e API

Um DB e uma aplicação de teste foram iniciados em rede e volumes Podman próprios, na porta local `18180`, sem tocar nos containers de validação existentes nem na biblioteca do usuário. Observações:

- Healthcheck 200; migrations V1–V5 aplicadas; extensão `vector` disponível.
- Sem sessão, `/api/artists`, `/api/albums` e `/api/admin/metadata/status` retornaram 401.
- Login Owner, login de Member, criação de membro, troca obrigatória de senha temporária, autorização Owner/MEMBER, validação CSRF, rotação de refresh token, rejeição do refresh token anterior e logout foram exercitados com sucesso nesta stack isolada.
- Listagens de artistas e álbuns, status, detalhes de artista/álbum/faixa responderam 200 com o fixture. Album detail expôs uma faixa local e dez faixas oficiais, separadamente.
- A imagem CAA foi entregue autenticadamente; a segunda requisição condicional retornou 304. A seleção manual retornou `selectedManually=true` e foi refletida no detalhe do álbum.
- Depois do JAR atualizado, `/api/artists/{id}/tracks` retornou uma faixa única para o fixture com ambos os papéis; a tela de artista exibiu uma linha, e `/api/library/tracks?ids=<sha256>` hidratou o mesmo ID com 200. A navegação de álbum por UUID, sua listagem de faixas e artwork continuaram funcionando.
- Depois de reiniciar DB e aplicação, healthcheck, login e consultas permaneceram funcionais. Artist/album, tracklist oficial e seleção manual persistiram.
- O worker real processou o fixture sintético de ponta a ponta com consultas MusicBrainz/CAA/Wikidata. Depois, a biblioteca local foi sincronizada e o processamento real foi iniciado; na amostra registrada acima, ambos os workers ainda estavam em execução.
- A revisão visual conjunta conferiu a navegação por UUID, artwork, hidratação de faixas locais e ausência de duplicatas. A inspeção informou layout desktop claro e mobile escuro sem overflow.

Também foi executado o `docker-compose.yml` com `podman-compose 1.6.0` temporário, usando imagem já construída, banco e volumes novos, porta local `18181` e biblioteca montada somente leitura. O comando `up -d --no-build --wait --wait-timeout 120` concluiu; app e banco ficaram saudáveis, `/` e `/health` retornaram 200, endpoints privados anônimos retornaram 401, migrations V1–V4 e extensão `vector` estavam presentes. O overlay Dokploy foi validado por `config`, sem anexá-lo à rede externa.

### Recursos observados

Durante a indexação real, uma amostra instantânea de `podman stats` em 2026-12-05 16:35 UTC mostrou a aplicação em 472,3 MB e 89,6% de CPU; o DB em 79,2 MB e 0,3% de CPU. O limite reportado pelo ambiente local era 16,61 GB, portanto esses números não estimam o comportamento na VPS de 4 GB nem são benchmark. O Compose configura limites de produção de 1,5 GiB/1,5 CPU para aplicação e 768 MiB/0,5 CPU para PostgreSQL. Não foi medido uso com outros serviços concorrentes.

## Cobertura e limitações

- Precisão final do resolver ainda não medida. A correspondência confiável exige IDs ou revisão de candidatos ambíguos; o caso da compilação comprovou que o score bruto do catálogo não basta. A biblioteca real está sendo processada e já mostrou candidatos `NEEDS_REVIEW`.
- A indexação acústica e o enriquecimento externos da biblioteca continuam em andamento; os números reais acima são parciais e podem mudar enquanto os jobs avançam.
- Não havia credenciais para TheAudioDB, Last.fm, Fanart.tv ou AcoustID; adaptadores/configuração existem, mas integrações live não estão validadas e permanecem desligadas. Os termos de Last.fm e Fanart.tv precisam de revisão antes de habilitar. TheAudioDB não verifica automaticamente a licença individual de toda resposta visual.
- Commons aceita raster JPEG/PNG/GIF sob a política licenciada desta versão; SVG, WebP, restrições de personalidade e licença ausente/ambígua recebem fallback.
- A API apresenta as entidades locais ligadas à biblioteca; discografia externa completa não é implementada. Uma faixa oficial de um álbum não significa disponibilidade local: use `availableLocally`/`localTrackId`.
- Listas devem ser paginadas por `limit`/`offset`; `GET /api/artists/{id}` inclui até 200 álbuns locais. Limiares de confiança ainda precisam de calibração com a coleção real.
- O stack Compose iniciou com Podman Compose compatível; o CLI/engine Docker não existe neste host, então a execução literal pelo Docker Engine continua por verificar. Não foi realizado deploy Dokploy. A validação visual conjunta foi concluída no frontend responsivo, com a página de artista sem faixas duplicadas.
- As estatísticas de memória e CPU da VPS não foram medidas. Números do Podman acima são apenas a observação pontual do fixture de teste.

## Checklist de aceitação

- [x] Serviço integrado ao Ktor, PostgreSQL e scanner; IDs locais e dados pessoais preservados.
- [x] Migrations V2–V5 aplicadas no DB isolado; V5 preserva arquivos diferentes com posições locais repetidas.
- [x] Backend compilado, testes Gradle passaram e imagem Docker completa construída.
- [x] Autenticação Owner/MEMBER, autorização e isolamento básico exercitados; endpoints de catálogo e administração sem sessão retornam 401.
- [x] MusicBrainz consultado ao vivo e pelo worker; conflito de Release encaminhado à revisão.
- [x] CAA consultado ao vivo, imagem entregue via endpoint autenticado, ETag/304 e seleção manual verificados.
- [x] Wikidata consultado ao vivo e gravado no fixture; imagem Commons restrita rejeitada.
- [x] DTOs de artista, álbum e faixa e contratos administrativos documentados; frontend navega em UUIDs locais, artwork e hidratação por `/api/library/tracks?ids=` sem consulta externa.
- [x] Regressão visual de duplicidade corrigida: papéis `ARTIST` + `ALBUM_ARTIST` retornam uma faixa, verificado por teste PostgreSQL e página de artista.
- [x] Jobs, cache e relacionamentos persistem em PostgreSQL; nenhuma modificação na biblioteca musical.
- [~] Reconhecimento de tags Picard coberto pelo parser; não foi encontrado/validado um arquivo real com todas as variantes de tags.
- [~] Adaptadores opcionais implementados, mas live validation aguarda credenciais e revisão dos termos.
- [~] Compose YAML parseado e stack iniciado via `podman-compose` temporário; Docker Engine e deploy Dokploy não estavam disponíveis para validação literal.
- [~] Biblioteca real montada em modo somente leitura; indexação acústica e enriquecimento de metadados em execução, sem resultados finais de precisão/cobertura.
- [~] Uso de recursos observado durante a indexação real em host local; VPS de produção ainda não medida.

## Próximos passos

1. Em host com Docker Engine, validar a inicialização literal com `docker compose up` e o overlay Dokploy.
2. Aguardar a conclusão dos jobs reais e avaliar candidatos `NEEDS_REVIEW` antes de confirmar correspondências ambíguas.
3. Revisar os termos/atribuições dos provedores opcionais e só então considerar habilitá-los.
4. Medir recursos sob concorrência real da VPS antes de aumentar limites ou worker concurrency.
