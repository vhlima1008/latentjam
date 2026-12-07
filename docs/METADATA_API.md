# Music Metadata API

Versão do contrato: MVP atual do LatentJam Web. Todas as rotas abaixo ficam sob `/api`. IDs e nomes nos exemplos são ilustrativos; eles não representam registros garantidos na biblioteca.

## Autenticação e formatos

- `GET` de biblioteca, pesquisa e artwork exigem o cookie `lj_access` emitido por `POST /api/auth/login`.
- Operações administrativas exigem papel `OWNER`. Membros recebem `403`.
- `POST` administrativo também exige o cookie CSRF `lj_csrf` no header `X-CSRF-Token`.
- Access cookie é HttpOnly, dura 15 minutos e é rotacionado por `POST /api/auth/refresh`; refresh cookie dura 30 dias. Cookies usam `SameSite=Strict` e `Secure` quando `APP_ENV=production`.
- Respostas JSON usam `application/json`. Identificadores de artista/álbum/artwork são UUIDs; ID físico de faixa é SHA-256 hexadecimal de 64 caracteres.
- Paginação: `limit` padrão 50, intervalo 1–200; `offset` padrão 0, máximo 1.000.000. Ordenação é estável por nome/data e ID.
- Campos opcionais ausentes são `null`; coleções ausentes são `[]`. Nenhum DTO público contém caminho absoluto do filesystem.
- Erros têm forma `{"error":"mensagem"}`. Códigos usados: 400 parâmetro/corpo inválido, 401 sem sessão, 403 papel/CSRF/senha temporária, 404 entidade não encontrada, 409 correspondência já revisada, 429 autenticação limitada, 503 provedor/artwork temporariamente indisponível ou serviço de metadados desabilitado. Respostas 503 de imagem incluem `Retry-After`.

## Endpoints de leitura

| Método e rota | Acesso | Contrato |
|---|---|---|
| `GET /api/artists?q=&limit=&offset=` | usuário autenticado | `ArtistSummary[]` locais |
| `GET /api/artists/{id}` | usuário autenticado | `ArtistDetails` |
| `GET /api/artists/{id}/albums?limit=&offset=` | usuário autenticado | álbuns locais do artista |
| `GET /api/artists/{id}/tracks?limit=&offset=` | usuário autenticado | faixas locais disponíveis |
| `GET /api/albums?q=&artistId=&limit=&offset=` | usuário autenticado | `AlbumSummary[]` com faixa local disponível |
| `GET /api/albums/{id}` | usuário autenticado | `AlbumDetails`, incluindo catálogo oficial e biblioteca local separados |
| `GET /api/albums/{id}/tracks` | usuário autenticado | somente faixas locais disponíveis |
| `GET /api/tracks/{id}` | usuário autenticado | `TrackDetails` completo e favorito individual |
| `GET /api/metadata/search?q=&limit=&offset=` | usuário autenticado | pesquisa local agrupada por artista, álbum e faixa |
| `GET /api/artwork/{id}` | usuário autenticado | bytes da imagem; `ETag`, `Content-Type` e cache privado |

`GET /api/library/tracks` continua retornando faixas leves (`TrackSummary`) e tem duas formas de consulta:

- `GET /api/library/tracks?q=&limit=&offset=` retorna a busca paginada existente.
- `GET /api/library/tracks?ids=<sha256>,<sha256>,...` hidrata IDs físicos SHA-256 (64 caracteres hexadecimais) separados por vírgula. Aceita até 500 IDs distintos e devolve cada faixa uma vez, em ordem estável de título e ID. Use essa variante para hidratar `TrackDetails.id` vindo de `/api/artists/{id}/tracks` ou `/api/albums/{id}/tracks`.

O campo `available=false` pode aparecer em endpoints históricos; uma faixa assim não é reproduzível. Os dados de catálogo externo só aparecem quando vinculados a uma entidade local. `officialTracks` nunca implica que a faixa esteja disponível localmente; veja `availableLocally` e `localTrackId`.

`ArtistDetails.externalLinks` pode conter um link opcional `provider: "WIKIPEDIA"` quando um artigo foi resolvido. A biografia consolidada continua em `description`, e `sources` identifica Wikipedia/Wikidata e sua proveniência. O cliente não consulta diretamente as APIs desses provedores.

O endpoint de imagem responde diretamente com bytes, não JSON. Use o `artwork.url` do DTO. Para fontes armazenadas localmente o servidor envia `Cache-Control: private, max-age=86400`; fontes remotas que não podem ser armazenadas usam `private, no-store`. `If-None-Match` pode receber `304`.

Em `TrackSummary.coverUrl`, o servidor prioriza a capa incorporada ao arquivo; depois considera artwork associado à faixa, ao álbum local ligado e, como último fallback, uma fotografia do artista. Se nenhuma fonte existir, o campo é `null`.

Nos cards e detalhes de artista, `artwork` prioriza a fotografia `PHOTO` do próprio artista. Na ausência dela, seleciona a melhor capa existente de álbum ou faixa ligada à discografia: escolha manual e Cover Art Archive têm prioridade, seguidos por Wikimedia Commons e outros provedores; entre candidatos, considera resolução e formato próximo de 1:1. Capa incorporada a uma faixa é a opção seguinte. O último fallback é o avatar com fundo musical genérico local. O DTO reutiliza a URL e a proveniência da imagem original, sem duplicar nem alterar a capa; uma foto de perfil enriquecida posteriormente passa a ter prioridade automaticamente. A interface recorta o artwork como círculo e aplica sobreposições visuais sem texto adicional.

## Administração (Owner)

| Método e rota | Corpo / resposta |
|---|---|
| `GET /api/admin/index` | estado do job de análise mais recente; em instalação sem jobs retorna `200` e `status: "IDLE"`, com métricas zero e sem ID persistido |
| `POST /api/admin/index` | inicia a primeira indexação ou uma nova sincronização; aceita `?refreshMetadata=true` para enfileirar o reprocessamento de metadados de todas as faixas disponíveis após o scanner; responde `202` com `{ "job": IndexJob, "warning": string|null }` |
| `POST /api/admin/index/pause` | solicita pausa do job ativo; sem job ativo retorna `404` |
| `GET /api/admin/metadata/status` | `MetadataStatus` |
| `GET /api/admin/metadata/providers` | `MetadataProviderStatus[]` |
| `GET /api/admin/metadata/unmatched?limit=&offset=` | faixas locais sem match, falhas ou revisão |
| `GET /api/admin/metadata/matches/{trackId}?limit=&offset=` | candidatos pendentes; `trackId` é o SHA-256 da faixa |
| `GET /api/admin/metadata/duplicates?limit=` | grupos por Recording MBID confirmado; somente leitura |
| `POST /api/admin/metadata/artwork/{id}/select` | marca uma imagem já cadastrada como seleção manual |
| `POST /api/admin/metadata/scan` | `{"limit":500}` opcional; enfileira faixas sem correspondência |
| `POST /api/admin/metadata/refresh` | `{"trackIds":["<64 hex>"],"limit":100}`; IDs têm prioridade sobre `limit` |
| `POST /api/admin/metadata/match` | `{"candidateId":"<UUID>"}` confirma candidato pendente |
| `POST /api/admin/metadata/pause` | pausa novas aquisições pelo worker |
| `POST /api/admin/metadata/resume` | retoma o worker |

`metadata/scan` apenas coloca faixas já catalogadas na fila de enriquecimento. Para descobrir novas faixas sincronizadas pelo Syncthing, o Owner usa `POST /api/admin/index?refreshMetadata=true`: depois do scanner sincronizar o catálogo, a aplicação enfileira o reprocessamento de metadados quando `METADATA_ENABLED=true` e segue com a análise acústica ONNX independentemente dessa configuração. Se metadados estiverem desabilitados, a resposta continua `202` e inclui `warning: "Metadados não serão carregados, configure-os caso precise."`; o frontend apresenta o aviso e a análise prossegue. A atualização externa continua assíncrona e não bloqueia o streaming. O parâmetro é opcional; sem ele, a rota mantém o comportamento anterior de `METADATA_AUTO_ENRICH`. A fila é durável e respeita tarefas ativas por faixa.

O estado `IDLE` de `GET /api/admin/index` é uma resposta de inicialização derivada da ausência de linhas em `analysis_jobs`; não é persistido. Os estados de jobs reais continuam trazendo `id` e timestamps próprios. A interface mantém os módulos de indexação e membros independentes, para que falhas ao consultar um módulo não escondam o outro.

A seleção manual recebe somente um UUID de artwork já conhecido pelo servidor; não aceita URL ou caminho. Ela fica acima das capas locais e imagens externas na ordenação, e sua proveniência é `OWNER`.

Corpos administrativos de escrita exigem `Content-Type: application/json`, sessão OWNER e `X-CSRF-Token` igual ao cookie CSRF. Os endpoints retornam `202 Accepted` para operações de fila e `200` para estado/controle.

## DTOs efetivos

### ArtistSummary

```json
{
  "id": "a7a1ce10-3aaf-5a57-94f4-1c5b2279a1a7",
  "name": "Björk",
  "sortName": "Björk",
  "artistType": "Person",
  "musicbrainzId": "a3e4f5de-2d5b-4c24-a3c5-6c5848f94a73",
  "wikidataId": "Q43475",
  "artwork": {
    "id": "06304ce8-0a60-54ec-88f3-6097db9f8b07",
    "url": "/api/artwork/06304ce8-0a60-54ec-88f3-6097db9f8b07",
    "type": "PHOTO",
    "provider": "WIKIMEDIA_COMMONS",
    "sourceUrl": "https://commons.wikimedia.org/wiki/File:Example.jpg",
    "creator": "Example author",
    "attribution": "Example author, CC BY-SA 4.0",
    "license": "CC BY-SA 4.0",
    "licenseUrl": "https://creativecommons.org/licenses/by-sa/4.0/",
    "mimeType": "image/jpeg",
"width": 640,
    "height": 480,
    "storageAllowed": true,
    "selectedManually": false
  },
  "localAlbumCount": 4,
  "localTrackCount": 32,
  "metadataStatus": "MATCHED"
}
```

### ArtistDetails

```json
{
  "id": "a7a1ce10-3aaf-5a57-94f4-1c5b2279a1a7",
  "name": "Björk",
  "sortName": "Björk",
  "aliases": ["Bjork"],
  "members": [],
  "artistType": "Person",
  "country": "Iceland",
  "area": "Reykjavík",
  "beginDate": "1965-11-21",
  "endDate": null,
  "description": null,
  "genres": ["Art pop"],
  "website": "https://example.invalid/",
  "musicbrainzId": "a3e4f5de-2d5b-4c24-a3c5-6c5848f94a73",
  "wikidataId": "Q43475",
  "externalLinks": [{"provider":"MUSICBRAINZ","url":"https://musicbrainz.org/artist/a3e4f5de-2d5b-4c24-a3c5-6c5848f94a73","label":null}],
  "artwork": null,
  "albums": [],
  "localTrackCount": 32,
  "metadataStatus": "MATCHED",
  "updatedAt": "2026-12-05T12:00:00Z",
  "sources": []
}
```

### AlbumSummary

```json
{
  "id":"de1546de-6dbd-5dbb-99bd-b3c436ac43ba",
  "title":"Example Album",
  "artistId":"a7a1ce10-3aaf-5a57-94f4-1c5b2279a1a7",
  "artistName":"Björk",
  "releaseType":"Album",
  "releaseDate":"1997-09-22",
  "year":1997,
  "musicbrainzReleaseId":"e0d2f611-e448-4a8f-b9de-b4c5e48e2cf0",
  "musicbrainzReleaseGroupId":"7b8cfc2c-343a-3d20-9e0d-7b54dbcb8bc8",
  "artwork":null,
  "localTrackCount":10,
  "officialTrackCount":10,
  "metadataStatus":"MATCHED"
}
```

### AlbumDetails

```json
{
  "id":"de1546de-6dbd-5dbb-99bd-b3c436ac43ba","title":"Example Album",
  "artistId":"a7a1ce10-3aaf-5a57-94f4-1c5b2279a1a7","artistName":"Björk","artistCredit":"Björk",
  "credits":[{"artistId":"a7a1ce10-3aaf-5a57-94f4-1c5b2279a1a7","name":"Björk","role":"ARTIST","position":0,"joinPhrase":null}],
  "releaseType":"Album","secondaryTypes":[],"releaseDate":"1997-09-22","originalReleaseDate":"1997-09-22",
  "country":"GB","labels":["Example Records"],"barcode":null,"catalogNumber":null,"genres":["Art pop"],"description":null,
  "musicbrainzReleaseId":"e0d2f611-e448-4a8f-b9de-b4c5e48e2cf0","musicbrainzReleaseGroupId":"7b8cfc2c-343a-3d20-9e0d-7b54dbcb8bc8",
  "artwork":null,"backCover":null,"mediumCount":1,"officialTrackCount":10,"localTrackCount":1,"localDurationMs":215000,
  "localTracks":[],
  "officialTracks":[{"mediumNumber":1,"trackNumber":1,"position":1,"title":"Example Song","durationMs":215000,"recordingMbid":"c768a87e-5fa3-47f7-9f4e-d4b8529f8c15","releaseTrackMbid":"5a1bb28d-5b68-4ee5-bbd3-c0f21311ba1a","artistCredit":"Björk","localTrackId":null,"availableLocally":false}],
  "metadataStatus":"MATCHED","updatedAt":"2026-12-05T12:00:00Z","sources":[]
}
```

`localTracks` contain the locally playable `TrackDetails` DTOs. The example is empty only to keep this contract example compact; in a real response a locally cataloged edition is listed there independently of `officialTracks`.

### TrackSummary (`GET /api/library/tracks`)

Exemplo de hidratação de duas faixas locais: `GET /api/library/tracks?ids=aaaaaaaa...aaaaaaaa,bbbbbbbb...bbbbbbbb`.

```json
{
  "id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","title":"Example Song","artist":"Björk",
  "album":"Example Album","albumArtist":"Björk","genre":"Art pop","year":1997,"trackNumber":1,"discNumber":1,
  "durationMs":215000,"mimeType":"audio/flac","coverUrl":"/api/tracks/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/cover",
  "audioUrl":"/api/tracks/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/audio","favorite":false,"available":true
}
```

### TrackDetails

```json
{
  "id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","title":"Example Song","artist":"Björk","album":"Example Album","albumArtist":"Björk",
  "genres":["Art pop"],"composers":[],"releaseDate":"1997-09-22","originalReleaseDate":"1997-09-22","trackNumber":1,"totalTracks":10,"discNumber":1,"totalDiscs":1,
  "durationMs":215000,"referenceDurationMs":215000,"format":"FLAC","codec":"FLAC","bitrate":900000,"sampleRate":44100,"bitDepth":16,"channels":2,
  "replaygainTrackGain":null,"replaygainTrackPeak":null,"musicbrainzReleaseTrackId":"5a1bb28d-5b68-4ee5-bbd3-c0f21311ba1a",
  "musicbrainzRecordingId":"c768a87e-5fa3-47f7-9f4e-d4b8529f8c15","musicbrainzReleaseId":"e0d2f611-e448-4a8f-b9de-b4c5e48e2cf0",
  "musicbrainzReleaseGroupId":"7b8cfc2c-343a-3d20-9e0d-7b54dbcb8bc8","workMbids":[],"isrcs":[],"acoustidId":null,"embeddingAvailable":true,"available":true,
  "artwork":null,"metadataStatus":"MATCHED","matchScore":1.0,"matchMethod":"RECORDING_MBID","favorite":false,"credits":[],"sources":[]
}
```

### Artwork e proveniência

`Artwork` é o objeto `artwork` dos exemplos acima. `type` é um de `COVER`, `BACK_COVER`, `PHOTO`, `BANNER`, `BACKGROUND`, `THUMBNAIL` ou `PLACEHOLDER`; `storageAllowed` informa a política registrada para a imagem; `selectedManually` indica prioridade Owner. `sourceUrl`, `creator`, `attribution`, `license` e `licenseUrl` podem ser nulos.

```json
{"field":"artwork","provider":"WIKIMEDIA_COMMONS","externalId":"File:Example.jpg","sourceUrl":"https://commons.wikimedia.org/wiki/File:Example.jpg","confidence":1.0,"license":"CC BY-SA 4.0","attribution":"Example author","storageAllowed":true,"verified":true,"fetchedAt":"2026-12-05T12:00:00Z"}
```

## DTOs administrativos

### MetadataStatus

```json
{"tracksTotal":1661,"tracksMatched":0,"tracksNeedsReview":0,"tracksUnmatched":1661,"artistsTotal":0,"artistsEnriched":0,"artistsWithoutArtwork":0,"albumsTotal":0,"albumsEnriched":0,"albumsWithoutArtwork":0,"queued":0,"running":0,"completed":0,"failed":0,"pendingCandidates":0,"paused":false,"lastUpdatedAt":null,"lastSyncAt":null}
```

Os números do exemplo são ilustrativos da estrutura, não dados atuais. A implementação conta apenas arquivos disponíveis na biblioteca para totais locais.

### MetadataMatchCandidate

```json
{"id":"f1690bf6-620c-4bb8-8527-84d2b03d99d7","trackId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","provider":"MUSICBRAINZ","externalId":"c768a87e-5fa3-47f7-9f4e-d4b8529f8c15","score":0.94,"method":"ISRC","evidence":{"title":"1.000","artist":"0.960","duration":"0.980"},"state":"PENDING"}
```

### MetadataProviderStatus

```json
{"provider":"MUSICBRAINZ","enabled":true,"configured":true,"status":"AVAILABLE","requestCount":0,"rateLimitCount":0,"lastSuccessAt":null,"lastErrorAt":null,"lastError":null}
```

Estados de correspondência: `MATCHED`, `NEEDS_REVIEW`, `UNMATCHED`, `FAILED`, `PENDING`. Estados do provedor: `DISABLED`, `NEEDS_CONFIGURATION`, `AVAILABLE`, `DEGRADED`.

### Artwork generated by LatentJam

When the ordered queue exhausts the configured sources without an acceptable match, `artwork` remains present with `provider: "LATENTJAM_FALLBACK"`, `type: "COVER"` (or `AVATAR` for an artist visual), `url: "/api/artwork/{id}"`, `storageAllowed: true`, and MIME `image/png`. Album and track cards use, in order, a locally stored reusable artist photo or a locally bundled licensed music background; the title and artist are overlaid on the image. A generated gradient is the final visual fallback if no asset can be loaded. The visible card contains no LatentJam brand label. The DTO retains the chosen image's source URL, creator, attribution, license and license URL for composite cards. These visuals are not original release covers and can be replaced by a verified album/track match on a later refresh. The frontend can distinguish this provider without knowing external provider contracts. Bundled background sources and terms are listed in [`FALLBACK_ARTWORK_ASSETS.md`](FALLBACK_ARTWORK_ASSETS.md).
