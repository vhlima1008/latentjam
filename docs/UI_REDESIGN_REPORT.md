# LatentJam Web — relatório da reformulação

## Escopo entregue

A interface do MVP foi reorganizada como uma aplicação musical responsiva, inspirada nos princípios One UI e nos tokens shadcn existentes. O backend de recomendações, modelos ONNX, autenticação, banco, lógica de sessão do player, dois decks de áudio e AudioContext permaneceram fora da reformulação visual.

## Alterações

- Tokens centralizados para temas claro/escuro, superfícies neutras, azuis Samsung indicados no brief, raios, espaços, foco e transparência. A preferência Claro/Escuro/Sistema é persistida e pré-aplicada em `index.html`.
- AppShell sem abas duplicadas: sidebar de 248px em desktop, rail de 76px em tablet e navegação inferior Início/Buscar/Biblioteca em mobile. O player persiste durante a navegação e muda entre dock, mini-player e player expandido.
- Os cards de identidade/perfil duplicados e o rodapé com Configurações, Administração e estado “Biblioteca privada” foram removidos da sidebar. O perfil no cabeçalho concentra essas opções; Administração permanece exclusiva ao papel Owner.
- O dock desktop deixou de repetir os atalhos de recomendação e Ajustes. A ação “Recomendar” fica no fim da fila do player expandido; Configurações ficam no menu do perfil e no player expandido. Shuffle, ao lado da faixa anterior, permanece como controle separado de ordem aleatória.
- A navegação lateral usa o `ScrollArea` shadcn/Radix, com thumb estilizado e viewport acessível por teclado. A página mantém a rolagem nativa de toque/teclado, com a barra visual principal oculta.
- Início consome o feed personalizado real (`/api/home`), com estados de construção/erro e faixas recomendadas individuais. Mixes abrem uma página de detalhe; artistas e álbuns abrem pelo nome quando o feed não fornece IDs canônicos. Seções vazias não recebem conteúdo fictício.
- O detalhe do mix oferece reprodução normal, reprodução aleatória, inclusão das faixas na fila e salvamento como playlist. A Home busca 12 músicas para a seção que exibe cinco, em vez de transferir uma página maior da biblioteca.
- Músicas, favoritos, artistas, álbuns, playlists e histórico usam componentes compartilhados e listas/grids ajustados ao viewport. A busca, paginação de artistas/álbuns e busca por IDs do histórico reutilizam as APIs atuais.
- Dialog de playlist desktop e bottom sheet mobile mantêm a lista rolável e ações fixas visíveis. A fila usa painel lateral desktop e bottom sheet mobile.
- Configurações agrupadas em Aparência, Reprodução e Conta. Administração Owner organiza Biblioteca e Membros com contadores, progresso e estado vindos da API.
- Feedback passageiro usa Sonner; controles só com ícone têm nome acessível e tooltip Radix. Ícones animados locais substituem os ícones estáticos nas ações principais.
- `Artwork` reserva proporção quadrada também em grids fluidos, trata URL ausente/erro e usa iniciais ou ícone de fallback; imagens não válidas deixam de aparecer como imagem quebrada. Artistas mantêm o recorte circular; capas de álbuns permanecem quadradas.
- A área interna do player expandido limita a wrapper de conteúdo da Radix ScrollArea à largura do viewport. Isso impede a capa, o progresso e as ações da fila de ampliarem a tela mobile.

## Correções funcionais

- A consulta de álbuns agregava por `coalesce(album_artist, artist)` e ordenava por outra expressão de `album_artist`; PostgreSQL rejeitava a consulta. A ordenação foi alinhada ao agrupamento e a rota foi conferida no banco com 60 resultados.
- Seletores de capa de artista/álbum agora só devolvem IDs com capa incorporada disponível; a interface usa fallback no restante.
- A página de histórico deixa de tentar resolver cada ID somente contra as primeiras 1.000 faixas carregadas. A API pode hidratar IDs específicos (limite de 500 por requisição), preservando os registros existentes.
- A API de artistas e álbuns aceita `limit`/`offset` opcionais para carregar mais páginas sem obrigar o cliente a transferir a biblioteca inteira.
- Auditoria do histórico encontrou 3 entradas de faixas marcadas indisponíveis porque os arquivos-fonte não existem mais no acervo montado; todas ainda têm linha correspondente no banco. Os registros foram mantidos e são exibidos discretamente.
- O estado de análise local estava interrompido após reinicialização: 1.661 músicas catalogadas, 134 embeddings prontos, 1.527 pendentes e 0 falhas. A tela não fixa esses números e oferece “Retomar análise”. O backend já preserva embeddings e ignora faixas cujo conteúdo não mudou ao sincronizar de novo; nenhuma análise foi iniciada durante a validação.

## Evidências visuais

As imagens foram capturadas com conteúdo real da biblioteca de validação:

| Tela | Evidência |
|---|---|
| Início desktop, claro, 1440×900 | [home-desktop-light-1440x900.png](media/ui-redesign/home-desktop-light-1440x900.png) |
| Início mobile, escuro, 360×800 | [home-mobile-dark-360x800.png](media/ui-redesign/home-mobile-dark-360x800.png) |
| Início personalizado desktop, escuro, 1440×900 | [home-personalized-desktop-dark-1440x900.png](media/ui-redesign/home-personalized-desktop-dark-1440x900.png) |
| Início personalizado tablet, escuro, 768×1024 | [home-personalized-tablet-dark-768x1024.png](media/ui-redesign/home-personalized-tablet-dark-768x1024.png) |
| Início personalizado mobile, escuro, 390×844 | [home-personalized-mobile-dark-390x844.png](media/ui-redesign/home-personalized-mobile-dark-390x844.png) |
| Detalhe do mix desktop, escuro, 1440×900 | [mix-detail-desktop-dark-1440x900.png](media/ui-redesign/mix-detail-desktop-dark-1440x900.png) |
| Detalhe do mix tablet, escuro, 768×1024 | [mix-detail-tablet-dark-768x1024.png](media/ui-redesign/mix-detail-tablet-dark-768x1024.png) |
| Detalhe do mix mobile, escuro, 390×844 | [mix-detail-mobile-dark-390x844.png](media/ui-redesign/mix-detail-mobile-dark-390x844.png) |
| Buscar mobile, escuro, 360×800 | [search-mobile-dark-360x800.png](media/ui-redesign/search-mobile-dark-360x800.png) |
| Biblioteca mobile, escuro, 390×844 | [library-mobile-dark-390x844.png](media/ui-redesign/library-mobile-dark-390x844.png) |
| Player expandido mobile, escuro, 390×844 | [player-expanded-mobile-dark-390x844.png](media/ui-redesign/player-expanded-mobile-dark-390x844.png) |
| Fila mobile, escuro, 390×844 | [queue-mobile-dark-390x844.png](media/ui-redesign/queue-mobile-dark-390x844.png) |
| Fila inline no player expandido mobile, com Recomendar, escuro, 390×844 | [player-queue-end-mobile-dark-390x844.png](media/ui-redesign/player-queue-end-mobile-dark-390x844.png) |
| Edição de playlist desktop, claro, 1440×900 | [playlist-editor-desktop-light-1440x900.png](media/ui-redesign/playlist-editor-desktop-light-1440x900.png) |
| Edição de playlist mobile, escuro, 390×844 | [playlist-editor-mobile-dark-390x844.png](media/ui-redesign/playlist-editor-mobile-dark-390x844.png) |
| Playlists desktop, claro, 1440×900 | [playlists-desktop-light-1440x900.png](media/ui-redesign/playlists-desktop-light-1440x900.png) |
| Álbuns desktop, claro, 1440×900 | [albums-desktop-light-1440x900.png](media/ui-redesign/albums-desktop-light-1440x900.png) |
| Álbuns tablet, escuro, 768×1024 | [albums-tablet-dark-768x1024.png](media/ui-redesign/albums-tablet-dark-768x1024.png) |
| Artistas tablet, escuro, 768×1024 | [artists-tablet-dark-768x1024.png](media/ui-redesign/artists-tablet-dark-768x1024.png) |
| Artistas mobile, escuro, 360×800 | [artists-mobile-dark-360x800.png](media/ui-redesign/artists-mobile-dark-360x800.png) |
| Álbuns mobile, escuro, 360×800 | [albums-mobile-dark-360x800.png](media/ui-redesign/albums-mobile-dark-360x800.png) |
| Sidebar com ScrollArea em overflow, claro, 1280×480 | [sidebar-scrollarea-desktop-light-1280x480.png](media/ui-redesign/sidebar-scrollarea-desktop-light-1280x480.png) |
| Histórico desktop, escuro, 1280×720 | [history-desktop-dark-1280x720.png](media/ui-redesign/history-desktop-dark-1280x720.png) |
| Configurações desktop, claro, 1440×900 | [settings-desktop-light-1440x900.png](media/ui-redesign/settings-desktop-light-1440x900.png) |
| Administração desktop, claro, 1920×1080 | [admin-desktop-light-1920x1080.png](media/ui-redesign/admin-desktop-light-1920x1080.png) |

## Validação executada

- `npm run build` no estágio frontend da imagem: TypeScript e Vite concluídos; bundle JS de 717,06 kB (209,22 kB gzip), com aviso de chunk acima de 500 kB.
- `podman build --format docker -t localhost/latentjam-web:ui-redesign .`: build completo do Dockerfile, compilação nativa e `bash gradlew -p backend test installDist --no-daemon --no-configuration-cache` concluídos com sucesso. Após os últimos ajustes exclusivamente visuais, `npm run build` e `podman build --target frontend-build` também passam; o backend não foi alterado depois do build completo. O host não tem `javac`, por isso o teste Gradle foi executado no JDK definido pela imagem.
- Aplicação em container isolado com banco/acervo de validação em modo de leitura; saúde HTTP 200. A instância local que já estava ativa não foi substituída.
- Navegador Playwright/Chrome: login, Home e detalhe do mix, busca real por “100 Roses”, lista de 60 álbuns sem erro de consulta, reprodução real por mais de 7 segundos com dois elementos de áudio, histórico, temas, configurações e administração. Crossfade real validado no container de produção de teste: com a preferência existente de 5 segundos, “100 Roses” avançou para “Risk”. Sem erros JavaScript nem respostas 5xx da API.
- `ScrollArea` testado com overflow na sidebar: thumb Radix visível e `scrollbar-width: none` no viewport. O uso de roda, teclado e touch mantém o scroll nativo acessível por baixo do controle visual.
- Viewports conferidos sem overflow horizontal: 360×800, 390×844, 768×1024, 1280×720, 1440×900 e 1920×1080. Artwork de artistas e álbuns medido em viewport tablet e mobile com proporção 1:1; dialog de playlist não foi cortado em 1440×900 (700×780) nem no sheet mobile 390×844 (rodapé acessível).
- Instância full stack isolada autenticada: Home `READY` com 20 faixas recomendadas individuais; detalhe de mix com 5 faixas. Home e mix verificados em 1440×900, 768×1024, 390×844 e 360×800 sem overflow horizontal. As quatro ações do mix cabem em mobile e tablet. “Adicionar à fila” incluiu cinco faixas, “Tocar aleatoriamente” ativou shuffle e iniciou uma faixa da seleção, deixando quatro próximas.
- Player expandido e fila inline conferidos em 390×844: capa, título, progresso, controles, ações por faixa e botão “Recomendar” permanecem dentro da tela; não há overflow horizontal. O fetch da Home entrega 12 músicas e a seção mostra cinco.
- `GET /api/library/tracks?limit=1` e `GET /api/recommendations/tracks?trackId=<faixa da biblioteca>&limit=10` retornaram HTTP 200; a rota contextual devolveu dez faixas.
- A janela Vite de validação usa proxy Node: uma tentativa inicial de áudio direto encontrou cabeçalhos incompatíveis no proxy; o fallback existente para `/transcode` reproduziu a faixa. Reprodução contínua e troca de tela mantêm os dois elementos de áudio montados.

## Limitações e pendências

- O chunk inicial inclui a coleção de ícones animados e Motion; pesa 204,57 kB gzip e gera aviso de tamanho. Não foi feita divisão adicional para evitar mudanças maiores no carregamento desta tarefa.
- A aplicação testada ainda informa a análise como interrompida após a reinicialização anterior. A ação de retomar foi mantida disponível e não foi acionada para não iniciar processamento do acervo durante a validação.
- As 24 faixas da fixture visual não têm capas disponíveis; as telas exibem o fallback musical consistente, sem imagens quebradas. Não foram introduzidas capas fictícias para as capturas.
- As três faixas ausentes no histórico refletem arquivos removidos do acervo de validação; seus eventos não foram apagados.
- O teste real de crossfade gerou um evento normal de reprodução no histórico do usuário local `demo-owner`; os dados de histórico não foram removidos.
- `oneuiweb.dev` não respondeu no provedor de pesquisa desta sessão; o repositório OneUI-Web, README, implementação CSS e licença MIT foram consultados diretamente.
- O comando Docker CLI não está instalado neste host; a imagem foi compilada e executada com Podman usando o mesmo Dockerfile.
- Não houve deploy.
