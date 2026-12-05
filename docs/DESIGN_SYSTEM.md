# LatentJam Web — sistema visual One UI

Este documento descreve a linguagem visual usada no frontend atual. A implementação adapta princípios de Samsung One UI ao LatentJam; não reproduz ativos, fontes proprietárias ou marcas da Samsung.

## Referências

- Diretrizes oficiais consultadas: [One UI](https://developer.samsung.com/one-ui/index.html), [cores do sistema](https://developer.samsung.com/one-ui/color/system.html), [temas](https://developer.samsung.com/one-ui/color/theme.html), [profundidade visual](https://developer.samsung.com/one-ui/structure/visual-depth.html), [layout](https://developer.samsung.com/one-ui/layout/basic.html), [listas](https://developer.samsung.com/one-ui/comp/list.html) e [telas grandes](https://developer.samsung.com/one-ui/largescreen-and-foldable/large_screen_layout.html).
- [SamsungInternet/OneUI-Web](https://github.com/SamsungInternet/OneUI-Web) foi estudado como referência de áreas de visualização e interação, agrupamentos e espaçamento. Sua folha global não foi importada.
- O `DESIGN.md` de [samsung-oneui-design-system](https://github.com/qshim/samsung-oneui-design-system) foi usado apenas como referência comunitária complementar.
- Foram avaliados [shadcn/ui](https://ui.shadcn.com/docs/registry/getting-started), [Origin UI](https://github.com/shadcn/originui), [coss ui](https://github.com/cosscom/coss), [ReUI](https://github.com/keenthemes/reui) e [tweakcn](https://tweakcn.com/). O projeto já usa React 19, Tailwind CSS 4 e primitives Radix; não houve benefício em adicionar outra coleção completa nem o editor tweakcn à produção.

## Tokens

Os valores são centralizados em `frontend/src/styles/tokens.css` e `themes.css`, integrados ao tema Tailwind CSS 4 e às variáveis semânticas esperadas pelos componentes shadcn.

| Token | Claro | Escuro |
|---|---|---|
| `--background` | `#F2F2F7` | `#000000` |
| `--foreground` | `#171717` | `#FAFAFA` |
| `--surface` / `--card` | `#FFFFFF` | `#171717` |
| `--surface-elevated` / `--popover` | `#FAFAFA` | `#202020` |
| `--surface-hover` | `#E9E9ED` | `#282828` |
| `--muted-foreground` | `#606060` | `#A3A3A3` |
| `--border` | `#E2E2E5` | `#2C2C2C` |
| `--primary` | `#0072DE` | `#3E91FF` |
| `--primary-action` | `#0381FE` | `#0381FE` |
| `--primary-control` | `#3E91FF` | `#3E91FF` |

Az superfícies permanecem neutras; o azul marca seleção, ativação, foco, progresso e ação. O foreground dos botões azuis é `#07111F`, conferindo contraste AA no azul de ação. Para texto pequeno em fundos claros, `--accent-foreground` usa `#005DBB`.

Tokens semânticos adicionais mantêm mapeamento de shadcn: `--card-foreground`, `--popover-foreground`, `--primary-foreground`, `--secondary`, `--secondary-foreground`, `--muted`, `--accent`, `--accent-foreground`, `--destructive`, `--destructive-foreground`, `--input` e `--ring`.

### Profundidade e transparência

`GlassSurface` aplica `--glass-background`, `--glass-border` e `--glass-blur` de forma seletiva no player, barra superior e navegação inferior. O ponto de partida é blur de 20px com preenchimento translúcido de 84%; não há blur aplicado a linhas ou cards da biblioteca. Sem `backdrop-filter`, a superfície fica opaca. A preferência persistida “Reduzir transparência” e `prefers-reduced-transparency` desativam o desfoque.

### Raio e espaçamento

- Raios: 8px (`--radius-sm`), 12px (`--radius-md`), 16px (`--radius-lg`), 24px (`--radius-xl`), 28px (`--radius-panel`) e pill (`--radius-pill`).
- Espaçamento: escala em múltiplos de 4px/8px, de `--space-1: 4px` até `--space-12: 48px`.
- Alvos de interação principais têm ao menos 44px de altura/largura; ícones compactos ficam dentro de hit areas maiores.

## Tipografia

Usa-se `Inter, Roboto, ui-sans-serif, system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif`. Não há fonte externa baixada: cada plataforma usa a primeira opção disponível. Títulos de página são fluidos e objetivos; metadados usam `--muted-foreground`; duração, volume e progresso usam numerais tabulares.

## Temas

As opções são claro, escuro e sistema. `frontend/index.html` aplica a preferência salva antes da inicialização do React para evitar flash de tema. A preferência e “Reduzir transparência” são guardadas no `localStorage`; modo sistema acompanha `prefers-color-scheme`. O contraste azul/texto é decidido por token semântico, não pelo uso automático de texto branco.

## Componentes reutilizáveis

| Área | Componentes | Responsabilidade |
|---|---|---|
| One UI | `GlassSurface`, `PageHeader`, `FocusBlock`, `EmptyState`, `SettingsGroup`, `SettingsItem` | Superfícies, hierarquia de páginas, estado inicial e grupos de configuração. |
| Música | `Artwork`, `TrackRow`, `ArtistCard`, `AlbumCard`, `PlaylistCard` | Dimensões estáveis, fallback/erro de imagem, listas e grids do acervo. |
| Interação | `IconTooltipButton`, `Tooltip`, `Dialog`, `DropdownMenu`, `Switch`, `Slider`, `Toaster` | Acessibilidade de ícones, popovers, dialogs, controles e notificações. |
| Rolagem | `ScrollArea` | Viewport da sidebar e rail com thumb estilizado, suporte a toque e rolagem por teclado. |
| Experiência | `AppShell`, navegação compacta/inferior, `QueuePanel`, player dock/mini-player/player expandido | Navegação por viewport e reprodução persistente. |

Botões sem texto visível recebem nome acessível e tooltip Radix. Feedback passageiro usa Sonner. A capa `Artwork` reserva proporção e tamanho antes de carregar, usa lazy loading fora do conteúdo prioritário e oferece fallback consistente.

## Layout responsivo

- A partir de 1100px, a sidebar desktop tem 248px, com barra contextual, conteúdo e player persistente.
- Entre 640px e 1099px, a sidebar vira rail de 76px; os grids usam a largura disponível.
- Até 639px, a sidebar é substituída por Início/Buscar/Biblioteca no rodapé, com mini-player acima e player expandido em tela cheia. O layout respeita safe areas e alvos de toque.
- Dialogs de playlist viram bottom sheet em mobile; a fila vira sheet; o conteúdo e rodapé permanecem utilizáveis sem scrolls aninhados.
- Animações reduzem com `prefers-reduced-motion`; há teste visual nos viewports de 360×800, 390×844, 768×1024, 1280×720, 1440×900 e 1920×1080.

## Acessibilidade

O sistema mantém estado com texto/ícone além de cor, `focus-visible`, labels e nomes acessíveis, controles por teclado, proporção estável de imagens e suporte a leitor de tela. Há estilos para movimento reduzido, transparência reduzida e escala tipográfica fluida. Azul de ação claro usa foreground escuro; texto secundário é separado do texto principal por token.

## Componentes externos, código e licenças

- React, Tailwind CSS, Radix UI e Sonner permanecem nas versões compatíveis declaradas em `frontend/package.json`; não foram adicionadas coleções completas de componentes.
- `ScrollArea` usa `@radix-ui/react-scroll-area` como primitive para compor o padrão shadcn e substituir a barra nativa da navegação lateral. Radix Primitives: [MIT](https://github.com/radix-ui/primitives/blob/main/LICENSE).
- Wrappers shadcn/Radix mantêm a abordagem de código aberto e são adaptados neste repositório. Radix Primitives: [MIT](https://github.com/radix-ui/primitives/blob/main/LICENSE). O modelo shadcn permite copiar/adaptar componentes sob [MIT](https://vercel.com/i/what-is-shadcn).
- Os ícones animados locais foram adaptados da coleção [lucide-animated](https://github.com/pqoqubbw/icons), licenciada sob [MIT](https://github.com/pqoqubbw/icons/blob/main/LICENSE); a dependência `motion` já existia no frontend.
- OneUI-Web foi consultado sob [MIT](https://github.com/SamsungInternet/OneUI-Web/blob/main/LICENSE), sem copiar estilos globais.
- Não foi incorporado código de Origin UI, coss ui ou ReUI. tweakcn foi apenas referência para organizar tokens, sem dependência de produção.
