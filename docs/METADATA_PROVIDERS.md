# Provedores de metadados

Revisão das páginas oficiais: 2026-12-05. O serviço só consulta provedores a partir do backend e apenas durante tarefas explícitas de enriquecimento. Reprodução, listagem e pesquisa comum usam dados persistidos localmente.

| Provedor | Integração | Ativação padrão | Estado de validação |
|---|---|---|---|
| MusicBrainz | identidade e metadados canônicos | habilitado; tarefas sob demanda | busca real HTTP 200 e worker validado; conflito de edição encaminhado para revisão |
| Cover Art Archive | capa por Release / Release Group | habilitado | consulta real, proxy do backend, JPEG, ETag/304 e seleção manual validados |
| Wikidata | enriquecimento por P434 e entidade Q | habilitado | consulta real; ID/campos persistidos pelo worker no fixture |
| Wikimedia Commons | imagem, autor e licença via ImageInfo | habilitado | ImageInfo real; imagem CC BY-SA com restrição pessoal corretamente rejeitada |
| TheAudioDB | informação complementar por MBID | desabilitado | requer chave; sem credencial não validado |
| Last.fm | descrições/tags por MBID | desabilitado | requer chave; ToS e política de cache não validados nesta entrega |
| Fanart.tv | artwork complementar por artista | desabilitado | requer chave; política atual de armazenamento não validada |
| AcoustID | lookup de fingerprint | desabilitado | requer App Key e User Key; consulta live depende de credenciais |

`enabled` no endpoint administrativo representa configuração de runtime, não uma garantia de que uma consulta será bem-sucedida. Provedor opcional desabilitado ou sem credenciais não impede inicialização, scanner, streaming, análise acústica ou navegação local.

## MusicBrainz

- API: `https://musicbrainz.org/ws/2/`; operações por Recording MBID, Release Track MBID, Release MBID, Release Group MBID, ISRC e busca textual de Recording/Artist.
- Autenticação: chave não requerida. `METADATA_MUSICBRAINZ_USER_AGENT` deve conter nome/versão e URL de contato, por exemplo `LatentJamWeb/0.1.0 (https://music.vhstudio.com.br)`.
- Limite: o serviço documenta uma média máxima de 1 requisição/s por endereço IP e pede User-Agent que permita contatar o mantenedor. A aplicação compartilha um limitador de um segundo por instância e trata HTTP 429/503 com retry progressivo. Regras do provedor podem mudar.
- Licença: dados core são CC0; dados suplementares seguem CC BY-NC-SA 3.0 e exigem atribuição e compartilhamento conforme a licença. A proveniência identifica MusicBrainz; os campos de relacionamento/tag podem incluir material suplementar.
- Cache: resposta JSON em PostgreSQL por até 90 dias, limitado por `Cache-Control`/`Expires` quando fornecidos e por `no-store`. Resultados 404 ficam em cache negativo por até sete dias.
- Referências oficiais: [API](https://musicbrainz.org/doc/MusicBrainz_API), [limites e User-Agent](https://musicbrainz.org/doc/MusicBrainz_API/Rate_Limiting), [licença dos dados](https://musicbrainz.org/doc/About/Data_License).

## Cover Art Archive

- API: `https://coverartarchive.org/release/{MBID}` e `/release-group/{MBID}`. Primeiro seleciona imagem frontal do Release identificado; Release Group é fallback explicitamente rastreado. Versos ficam separados.
- Autenticação/limite: não é usada chave. Requisições têm timeout e são compartilhadas pelo mesmo cliente HTTP.
- Licença e cache: o Cover Art Archive declara que imagens são protegidas pelos respectivos titulares. Nenhuma permissão CC0 ou de armazenamento é presumida; bytes são encaminhados por proxy com host permitido, tamanho/MIME/dimensões limitados e sem persistir cópia local.
- Referências oficiais: [API](https://musicbrainz.org/doc/Cover_Art_Archive/API), [Cover Art Archive](https://coverartarchive.org/).

## Wikidata

- API: SPARQL `https://query.wikidata.org`/`https://query-next.wikidata.org` para busca única por P434 e `Special:EntityData/{QID}.json` para campos da entidade. São usados P31, P27/P495, P18, P569/P570, P571/P576, P136, P856, P131/P276 e sitelinks quando aplicáveis.
- Autenticação/limite: sem chave. Consulta identificadores exatos em vez de busca por nome, tem cache persistente de até 30 dias e espaçamento de 300 ms nesta aplicação.
- Licença: dados estruturados publicados sob CC0. Texto de namespaces fora do dado estruturado pode ter licença diferente; o serviço usa descrições de entidade estruturada e não copia conteúdo de Wikipédia.
- Imagem: valor P18 apenas nomeia arquivo no Commons. A imagem só é exibida após a etapa Commons validar licença, autoria/atribuição, tipo e dimensões.
- Referência oficial: [licenciamento Wikidata](https://www.wikidata.org/wiki/Wikidata:Licensing).

## Wikimedia Commons

- API: `https://commons.wikimedia.org/w/api.php` com `prop=imageinfo&iiprop=url|size|mime|extmetadata` para o arquivo apontado por P18.
- Licença: cada arquivo é avaliado individualmente. Esta versão aceita armazenamento persistente somente para CC0, domínio público, CC BY e CC BY-SA sem cláusulas NC/ND e exige crédito quando a licença pede atribuição. Restrições, licença ausente/ambígua, MIME não suportado, arquivo inválido ou imagem acima dos limites são rejeitados.
- Cache e atribuição: imagem aceita é armazenada no volume `/data/metadata/artwork`, deduplicada por SHA-256, servida com ETag e acompanhada de autor, licença, URL de origem e atribuição. São aceitos JPEG, PNG e GIF; outros formatos recebem fallback local.
- Referência oficial: [Machine-readable data](https://commons.wikimedia.org/wiki/Commons:Machine-readable_data), que descreve `imageinfo` e `extmetadata` da API.

## TheAudioDB (opcional)

- API: endpoints `artist-mb.php`, `album-mb.php`, `track-mb.php`, usando MusicBrainz IDs.
- Configuração: `METADATA_AUDIODB_ENABLED=false` e `METADATA_AUDIODB_API_KEY=`. Não há chave demo no código. A chave segue o endpoint oficial do provedor, mas é omitida de logs e cache keys persistem somente com hash.
- Limite implementado: espaçamento de 2 s entre consultas (30/minuto). A referência Free Music API e os termos oficiais devem ser relidos antes de habilitar a integração em produção.
- Licença/armazenamento: termos do provedor permitem uso pela API oficial, exigem manter avisos, atribuição da fonte para uso pago e remetem a licenças individuais para arte marcada Creative Commons; artwork de terceiros não é copiado localmente e só passa pelo proxy quando elegível. Não há verificação automática de `strCreativeCommons` em todos os retornos, portanto a integração permanece desativada por padrão.
- Referências oficiais: [API](https://www.theaudiodb.com/free_music_api), [termos](https://www.theaudiodb.com/docs_terms_of_use.php).

## Last.fm (opcional)

- API: `artist.getinfo`, `album.getinfo`, `track.getinfo`, consultados por MBID. O histórico, favoritos, playlists e nome de usuários não são enviados; scrobbling não existe.
- Configuração: `METADATA_LASTFM_ENABLED=false`, `METADATA_LASTFM_API_KEY=`. Requer credencial.
- Cache: requests respeitam `Cache-Control` e `Expires`; a expiração máxima pedida pelo adapter é 24 horas. Cache provider-specific é limitado a 100 MB. Erros/URLs com chave não são registrados nos logs.
- Estado: adapter opcional implementado, mas fica desabilitado porque a página atual de termos não pôde ser validada nesta revisão e não foi fornecida chave. Não habilite sem revisar a política atual de uso, redistribuição, atribuição e armazenamento.
- Referências: [API](https://www.last.fm/api), [termos da API](https://www.last.fm/api/tos).

## Fanart.tv (opcional)

- API: `https://webservice.fanart.tv/v3/music/{artistMBID}` para thumbs, backgrounds e banners.
- Configuração: `METADATA_FANART_ENABLED=false`, `METADATA_FANART_API_KEY=`. Requer chave; nenhuma chave é embutida.
- Cache/arte: metadata response cache por até sete dias, sob as diretivas HTTP. Imagens não são copiadas localmente e dependem da atribuição/política do serviço.
- Estado: adaptador opcional implementado, mas desligado porque os termos atuais de uso e armazenamento não foram confirmados durante esta tarefa. Não habilitar até revisar as regras da conta/API.
- Referência: [API Fanart.tv](https://api.fanart.tv/).

## AcoustID / Chromaprint (opcional)

- API: lookup `https://api.acoustid.org/v2/lookup`; a assinatura é produzida localmente pelo `fpcalc` do Chromaprint. O arquivo completo e o caminho local não saem do servidor. O fingerprint e duração são enviados somente quando o Owner habilitou a integração e uma consulta textual ficou sem candidato confiável.
- Configuração: `METADATA_ACOUSTID_ENABLED=false`, `METADATA_ACOUSTID_API_KEY=`, `METADATA_ACOUSTID_USER_KEY=`. A aplicação key vai em `Acoustid-App-Key` e user key em `Acoustid-User-Key`, nunca na URL. Não existe fingerprint submission.
- Limite implementado: 400 ms entre requests (até 2,5/s), abaixo do guia público de 3 requests/s; 429 respeita `Retry-After` e usa retry progressivo.
- Condições: serviço gratuito é não comercial. A documentação oficial diz que a user key passa a ser exigida para lookups a partir de 2027-01-01. As chaves pertencem ao usuário/aplicação conforme a função e não devem ser compartilhadas no código. Por isso a integração fica desligada sem ambas as chaves.
- Cache: resultado de lookup armazenado por até sete dias, cache key com hash de fingerprint/duração/chaves.
- Referências oficiais: [Web Service, rate limit e chaves](https://acoustid.org/webservice), [Chromaprint](https://acoustid.org/chromaprint).

## Variáveis de ambiente

```dotenv
METADATA_ENABLED=true
METADATA_MUSICBRAINZ_ENABLED=true
METADATA_MUSICBRAINZ_USER_AGENT=LatentJamWeb/0.1.0 (https://music.vhstudio.com.br)
METADATA_COVER_ART_ARCHIVE_ENABLED=true
METADATA_WIKIDATA_ENABLED=true
METADATA_WIKIMEDIA_COMMONS_ENABLED=true
METADATA_AUDIODB_ENABLED=false
METADATA_AUDIODB_API_KEY=
METADATA_LASTFM_ENABLED=false
METADATA_LASTFM_API_KEY=
METADATA_FANART_ENABLED=false
METADATA_FANART_API_KEY=
METADATA_ACOUSTID_ENABLED=false
METADATA_ACOUSTID_API_KEY=
METADATA_ACOUSTID_USER_KEY=
METADATA_WORKER_CONCURRENCY=1
METADATA_CACHE_PATH=/data/metadata/artwork
METADATA_LANGUAGE=pt-BR
METADATA_AUTO_ENRICH=false
METADATA_REQUEST_TIMEOUT_SECONDS=15
```

Limites em runtime: worker concorrente 1–2; timeout HTTP 3–60 s; requests JSON máximo 2 MiB; imagem até 12 MiB antes de validação de formato/dimensões. O enriquecimento automático de todos os novos arquivos está desligado por padrão. Para uso familiar, deixe desligado e solicite lotes pelo Owner depois de revisar o comportamento e os termos do provedor.
