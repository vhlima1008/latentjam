# API de recomendações

Todos os endpoints abaixo exigem uma sessão autenticada (`lj_access`). O usuário é derivado da sessão; clientes não podem selecionar outro `userId`. Todas as respostas GET pessoais (Home e recomendações) usam `Cache-Control: private, no-store`. Endpoints POST e DELETE exigem o token CSRF (`X-CSRF-Token`) correspondente ao cookie `lj_csrf`.

## Home

### `GET /api/home`

Retorna o snapshot individual atual. Se a revisão estiver vencida ou ainda não existir, a geração é enfileirada no processo e o endpoint não espera o cálculo acústico.

```json
{
  "generatedAt": "2026-12-08T19:20:00Z",
  "personalized": true,
  "learningEnabled": true,
  "profileStatus": "BUILDING",
  "sections": [
    {
      "id": "SMART_MIX",
      "type": "SMART_MIXES",
      "title": "Feito para você",
      "description": "Mixes formados a partir dos seus grupos de afinidade acústica.",
      "personalized": true,
      "items": [
        {
          "id": "a7f84664-0308-4288-b5ae-9b41b06e68a4",
          "type": "MIX",
          "title": "Jazz",
          "description": "Uma seleção acústica ajustada ao que você tem ouvido.",
          "artworkUrl": "/api/tracks/<track-id>/cover",
          "track": null,
          "trackIds": ["<track-id>"],
          "mixId": "a7f84664-0308-4288-b5ae-9b41b06e68a4",
          "trackCount": 25,
          "durationMs": 5820000,
          "artistNames": ["Artista"],
          "available": true
        }
      ],
      "generatedAt": "2026-12-08T19:20:00Z",
      "refreshAt": "2026-12-09T19:20:00Z",
      "context": "Agrupamento acústico da biblioteca."
    }
  ]
}
```

`profileStatus` é `COLD_START`, `BUILDING`, `READY` ou `FAILED`. Se não houver faixas suficientes para uma seção, ela é omitida. `HomeItem.track` contém um `TrackDto` para itens `TRACK`; itens `MIX` devem usar `mixId` e `trackIds`. Itens `ARTIST`/`ALBUM` expõem `artistName`/`albumName`; a identificação é uma agregação de faixas locais e `id` do card não é um UUID de entidade de metadados.

A seção `RECENTLY_ADDED` usa datas conhecidas pelo scanner. Registros que já estavam no catálogo antes da implantação do timestamp permanecem sem data histórica e não são classificados como recentes.

## Listas e detalhes

### `GET /api/recommendations/tracks?trackId=<sha256>&limit=30`

Retorna `TrackDto[]`. `trackId` é opcional; quando informado e `learnFromHabits` estiver habilitado, a classificação combina a vizinhança acústica dessa faixa (55%) com as afinidades acústicas do perfil autenticado (45%). Com o aprendizado desativado, usa somente a faixa como contexto. Sem `trackId`, as recomendações partem do perfil individual quando habilitado. `limit` aceita de 1 a 100 e o padrão é 30. Para similaridade estritamente acústica independente do perfil, use `GET /api/tracks/{id}/similar`.

### `GET /api/recommendations/artists`, `/api/recommendations/albums`, `/api/recommendations/mixes`, `/api/recommendations/weekly`, `/api/recommendations/rediscover`

Retornam `HomeItemDto[]` da seção correspondente, incluindo itens vazios como `[]` durante cold start. A resposta tem o mesmo modelo de `HomeFeed.items`.

### `GET /api/recommendations/mixes/{id}`

Retorna `RecommendationMixDto` quando o UUID pertence ao usuário autenticado:

```json
{
  "id": "a7f84664-0308-4288-b5ae-9b41b06e68a4",
  "title": "Jazz",
  "description": "Uma seleção acústica ajustada ao que você tem ouvido.",
  "artworkUrl": "/api/tracks/<track-id>/cover",
  "trackCount": 25,
  "durationMs": 5820000,
  "artistNames": ["Artista"],
  "tracks": [],
  "personalized": true,
  "generatedAt": "2026-12-08T19:20:00Z",
  "refreshAt": "2026-12-09T19:20:00Z",
  "context": "Similaridade acústica combinada com seu histórico, favoritos e feedback."
}
```

Somente `SMART_MIX` e `WEEKLY_DISCOVERY` possuem detalhe/reprodução de mix. Faixas são sempre filtradas para arquivos disponíveis localmente. UUID inexistente ou de outra conta retorna 404.

### `POST /api/recommendations/mixes/{id}/save`

Cria uma playlist pessoal com as faixas locais do mix e retorna `PlaylistDto` diretamente com HTTP 201. Repetir a operação cria um nome único com sufixo, não altera uma playlist existente.

## Atualização e feedback

### `POST /api/recommendations/refresh`

Solicita atualização sem corpo. Retorna HTTP 202 e `RecommendationRefreshDto` (`status`, `profileStatus`, `requestedAt`). Uma atualização em andamento é coalescida; mudanças durante uma geração causam outra rodada após o snapshot atual.

### `POST /api/recommendations/feedback`

Corpo: `{"trackId":"<sha256>","feedback":"LIKE"}` ou `NOT_INTERESTED`. Retorna HTTP 202 e o feedback salvo. O registro é individual e não remove a faixa da biblioteca.

### `DELETE /api/recommendations/feedback/{trackId}`

Remove o feedback individual para permitir desfazer uma rejeição ou curtida; retorna HTTP 204.

## Erros e estados

- `401`: sessão ausente, inválida ou expirada.
- `403`: token CSRF ausente/inválido para mutações.
- `400`: UUID, hash, feedback ou parâmetro inválido.
- `404`: faixa/mix inexistente, indisponível ou não pertencente à sessão.
- `202`: solicitação assíncrona aceita.
- `201`: playlist criada.
- `204`: feedback removido.

Uma falha de geração é exibida como `profileStatus: FAILED`; o último snapshot persistido e demais seções continuam acessíveis. A tela pode consultar novamente `GET /api/home` enquanto o status for `BUILDING`.
