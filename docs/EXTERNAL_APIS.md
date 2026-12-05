# APIs públicas para enriquecimento musical

Pesquisa realizada em 2026-12-05. Estas integrações são opcionais e não fazem parte do caminho obrigatório do player. O Compose atual usa rede interna para aplicação e banco, sem saída geral para a Internet; portanto, nenhuma chamada externa está ativa nesta build.

## Mapeamento de necessidades

| Necessidade | Fonte recomendada | Uso previsto | Limites e cuidados | Estado |
|---|---|---|---|---|
| Metadados, artistas, aliases, álbuns, IDs e ISRC | [MusicBrainz Web Service](https://musicbrainz.org/doc/MusicBrainz_API) | Procurar artistas, gravações, lançamentos e release groups. Preferir IDs MusicBrainz/ISRC presentes nas tags; quando não houver, sugerir correspondências por título, artista e duração. | A regra operacional publicada é em média 1 requisição/s por IP; usar `User-Agent` informativo com nome, versão e contato. O uso gratuito da API é para fins não comerciais. A base mistura dados CC0 e dados suplementares CC BY-NC-SA 3.0; registrar a origem dos campos antes de persistir ou redistribuir. | Candidato para enriquecimento opt-in; não conectado. |
| Capas de álbum | [Cover Art Archive](https://musicbrainz.org/doc/Cover_Art_Archive/API) | Usar MBID de release ou release group para procurar frente de capa, apenas quando não houver imagem incorporada no arquivo local. | A resposta pode ser 404 quando a comunidade não escolheu imagem. A capa tem direitos próprios; a API não transforma a imagem em material livre. Guardar URL, origem e atribuição se a integração for habilitada. | Candidato opcional; capa incorporada local é prioritária. |
| Retrato de artista | [Wikidata SPARQL/API](https://www.wikidata.org/wiki/Wikidata:SPARQL_query_service/API) para obter um identificador/arquivo, e [Wikimedia Commons `imageinfo`](https://www.mediawiki.org/wiki/Prop=imageinfo) para URL e licença | Resolver o artista por QID e buscar a imagem P18; pedir `extmetadata` apenas para poucos resultados e mostrar crédito/licença. | Correspondência de identidade pode ser ambígua; licenças e restrições são por imagem. O limite publicado para clientes anônimos é ~4 consultas/s, no máximo 240/min e ~18 simultâneas. O WDQS está migrando do endpoint v1 para v2 (QLever), com cronograma que afeta 2027; confirmar o endpoint vigente ao implementar. Exigir identificação, cache e respeito a 429. | Candidato opcional; não conectado. |
| Letras simples ou sincronizadas | [LRCLIB API](https://lrclib.net/docs) | Pesquisa sob demanda por faixa usando título, artista, álbum e duração. | A API é pública e não exige chave para uso anônimo, mas pede identificação do cliente, limita taxa e exige respeito a `Retry-After`. A documentação acessível não concede uma licença geral para reproduzir letras; há uma questão pública sem resposta conclusiva sobre os direitos do conteúdo. Não exibir nem persistir letras até haver autorização/licença clara. | Não habilitar neste MVP; somente reavaliar após esclarecer direitos. |
| Identificação/deduplicação acústica | [Chromaprint](https://acoustid.org/chromaprint) local; opcionalmente [AcoustID Web Service](https://acoustid.org/webservice) para mapear fingerprint a MusicBrainz ID | Calcular fingerprint local sem enviar áudio; comparar localmente para sugerir gravações provavelmente iguais. Uma consulta AcoustID pode recuperar IDs quando a pessoa habilitar expressamente o envio do fingerprint. | AcoustID limita a cerca de 3 chamadas/s por pessoa, restringe o serviço gratuito a uso não comercial e, a partir de 2027-01-01, exige uma chave AcoustID do usuário nas consultas. Fingerprint continua sendo dado derivado do áudio: não enviar automaticamente. | Deduplicação exata local é recomendada; AcoustID permanece opt-in e futuro. |

## Ordem recomendada

1. **Já no player local:** continuar priorizando tags e capas incorporadas. Calcular SHA-256 local para agrupar arquivos idênticos sem API e permitir ocultar/ignorar duplicatas; nunca excluir o arquivo. O índice atual já extrai tags e mostra capa incorporada.
2. **Primeiro enriquecimento remoto opcional:** MusicBrainz para IDs/metadados, seguido pelo Cover Art Archive como fallback apenas quando faltar arte local. Mostrar correspondência e origem antes de aplicar; não substituir tags automaticamente.
3. **Imagens de artistas:** Wikidata + Commons somente depois de resolver identidade, gravar licença/crédito e validar o novo endpoint WDQS da migração.
4. **Fingerprint remoto:** Chromaprint local para candidatos; AcoustID só com opt-in explícito, user key e rede de saída ativada pelo Owner.
5. **Letras:** deixar desativadas por enquanto. A documentação descreve endpoints e limites, mas não concede licença geral suficiente para reprodução/cache das letras; exigir uma validação de direitos antes da implementação.

As integrações remotas não foram habilitadas nesta build. O Compose mantém a rede privada sem egress, então nada é enviado a esses provedores e a interface não depende deles para listar/reproduzir a biblioteca.

MusicBrainz diferencia gravações e obras; ISRC identifica uma gravação, enquanto remixes, edições e remasterizações podem ter códigos diferentes. Por isso, nenhum ID isolado deve apagar ou ocultar automaticamente outra faixa. O motor acústico LatentJam segue sendo a fonte das recomendações; esses serviços não substituem embeddings ou SMART Queue.

## Regras de integração

1. Tags locais e capas incorporadas são a primeira fonte; manter o filesystem somente leitura.
2. APIs externas devem ser habilitadas por Owner, com indicação dos campos enviados. Nunca enviar arquivos de áudio, histórico de escuta, preferências ou nomes de usuário.
3. As chamadas partem do backend, com limite global de concorrência, identificação do cliente, cache por identificador e backoff para 429/503. O frontend não chama esses provedores diretamente.
4. Manter `source`, identificador externo, confiança da correspondência e data de consulta junto aos campos enriquecidos. Não sobrescrever automaticamente valores locais; apresentar conflito e permitir confirmação.
5. Arte externa só pode ser reaproveitada com sua licença e crédito associados. A ausência de capa compatível deve resultar no placeholder atual.
6. Duplicatas exatas por SHA-256 podem ser agrupadas localmente. Fingerprints acústicos e embeddings geram candidatos; mostrar uma revisão para a família e permitir ocultar ou ignorar. Nunca remover arquivos nem fundir registros automaticamente.
7. Não habilitar letras até esclarecer os direitos de reprodução, persistência e cache. Não oferecer busca em massa de letras durante a indexação.
8. A rede do Compose fica sem egress por padrão. Habilitar provedores exige uma decisão de configuração separada; o player e as recomendações continuam funcionando sem eles.

## Brief visual para a tarefa “Assuma o visual da plataforma”

- Manter o player e a biblioteca como experiência principal; não transformar a tela em painel administrativo genérico.
- Na área Owner, prever opções desligadas por padrão para fontes opcionais, estado da sincronização, rate limits e privacidade do que será enviado.
- Em faixa, álbum e artista, reservar espaço para “origem dos dados”, grau de correspondência e confirmação de conflitos; não preencher com resultados fictícios.
- Prever revisão de duplicatas com categorias claras: arquivo idêntico, fingerprint correspondente e apenas sugestão acústica. A ação é ocultar/ignorar, nunca apagar arquivo.
- Não desenhar letras funcionais até aprovação dos direitos. Em retratos de Commons, apresentar atribuição e licença junto à imagem.
- A escolha da pasta local continua sendo configuração de implantação (`MUSIC_HOST_PATH`) e bind mount somente leitura, não um seletor de caminhos arbitrários no navegador.

## Referências de licenças e políticas

- [Licença dos dados MusicBrainz](https://musicbrainz.org/doc/About/Data_License): core data CC0; dados suplementares CC BY-NC-SA 3.0.
- [Uso de capas no MusicBrainz](https://musicbrainz.org/doc/Cover_Art): a página destaca que capas têm questões próprias de copyright/licença.
- [Metadados Commons](https://www.mediawiki.org/wiki/Extension:CommonsMetadata/en): `imageinfo` pode fornecer autor, crédito, termos, URL da licença, atribuição requerida e restrições; nem todos os campos são confiáveis em imagens multilicenças.
- [Limites do Wikidata Query Service](https://www.wikidata.org/wiki/Wikidata:SPARQL_query_service/API): limites são operacionais e sujeitos a mudança.

Esta matriz é uma avaliação técnica, não parecer jurídico. Ela registra candidatos públicos e as condições que precisam ser resolvidas antes de ativar cada um.
