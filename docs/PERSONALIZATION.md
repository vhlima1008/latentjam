# Personalização musical

## Arquitetura

O catálogo, os arquivos, metadados, capas e embeddings acústicos continuam compartilhados. O estado de recomendação é privado por `user_id` em `user_taste_profiles`, `user_recommendation_sets`, `user_recommendation_items` e `recommendation_feedback`. Chaves estrangeiras removem os dados derivados quando uma conta é removida. Todas as rotas obtêm o usuário da sessão autenticada; não recebem `userId` do navegador.

O backend mantém o `PersonalModel` e `PersonalInputs` de `core/smart` para a SMART Queue. A formação de grupos usa `LibraryWorlds.discover` e `WorldNamingGroups` do motor original sobre os vetores acústicos existentes. A ordenação dos sinais pessoais adiciona uma camada pequena no backend; similaridade e sequência de faixas continuam vindo de `SimilarityEngine`, `audioNeighbours` e `continueSmartQueue`. Nenhum modelo é treinado ou substituído.

## Sinais e pesos atuais

Os pesos estão centralizados em `PersonalTasteScorer.kt` e são evidências de ordenação, não probabilidades:

| Sinal | Peso/efeito |
|---|---:|
| Faixa concluída | `+1,2` antes da recência |
| Reprodução de pelo menos 20% | `+0,25 + fração ouvida` |
| Ignorada antes de 10% | `-0,25`; pode reduzir a influência acústica de vizinhas |
| Reprodução interrompida antes de 20%, sem skip explícito | neutra |
| Repetições | multiplicador `1 + ln(contagem) × 0,25` |
| Recência | meia-vida de 90 dias |
| Favorito | `+2,5` |
| Faixa em playlist pessoal | `+0,75` |
| Feedback “Gostei” | `+2` |
| “Não tenho interesse” | peso negativo de pelo menos `-3` e exclusão como resultado |

O histórico usa `eventId` único para que heartbeats e conclusão atualizem o mesmo evento; esse ID impede duplicação de interações repetidas pelo player. Os heartbeats persistem o tempo ouvido, mas, com o aprendizado habilitado, só invalidam o perfil ao atingir 20% da duração, ao concluir ou ao pular a faixa. Assim, o player não dispara novos agrupamentos a cada atualização de progresso e interrupções curtas permanecem neutras. Quando `learn_from_habits=false`, reproduções ainda são registradas se `save_history=true`, mas não invalidam nem agendam rebuild do perfil. Reativar o aprendizado invalida a revisão uma vez. Mudanças de crossfade também não invalidam o perfil. O backend combina a afinidade dos seeds pessoais com até 120 vizinhas acústicas por seed. Uma lista pessoal e favoritos influenciam o ranker da Home; playlists e histórico também continuam entrando no `PersonalModel` original da SMART Queue.

Quando `save_history=false`, eventos de reprodução não são registrados. Quando `learn_from_habits=false`, o backend passa histórico, favoritos e playlists vazios ao `PersonalModel`, não usa feedback pessoal no ranker e oculta seções personalizadas. Recomendações a partir de uma faixa explícita combinam 55% da afinidade acústica do contexto e 45% dos vizinhos do perfil individual. Com o aprendizado desativado, permanecem estritamente acústicas. A rota `/api/tracks/{id}/similar` continua oferecendo similaridade acústica sem personalização.

## Afinidades, coleções e diversidade

O agrupamento acústico é calculado em segundo plano a partir das embeddings já indexadas. De 1 a 6 grupos podem gerar SMART Mixes, desde que haja evidência pessoal e pelo menos cinco faixas locais. Cada coleção contém até 25 faixas e chama a SMART Queue original para ordenar suas candidatas. Faixas em uma coleção são distribuídas entre mixes para reduzir sobreposição. Por artista, a Home limita a três recomendações por lista.

“Descobertas da semana” usa a chave da semana ISO e mantém a mesma seleção até a semana seguinte. Prefere faixas ainda não ouvidas próximas das afinidades acústicas; no cold start, tenta cobrir vários grupos acústicos. Se ainda não há embeddings, a seção pode ficar vazia. “Adicionadas recentemente” usa apenas faixas descobertas depois da instalação do timestamp de catálogo; entradas anteriores sem data confiável ficam fora dessa seção até que sejam realmente adicionadas como novos arquivos.

“Redescubra sua biblioteca” utiliza faixas do histórico individual anteriores aos últimos 30 dias. “Continue ouvindo” seleciona eventos de reprodução incompletos do próprio usuário. Artistas e álbuns recomendados são agregados das faixas acústicas recomendadas e incluem apenas entidades com mídia local reproduzível.

## Atualização e privacidade

O GET da Home compara a revisão individual e a revisão da biblioteca, retorna o snapshot persistido e agenda uma atualização em background quando necessário. Interações musicais significativas invalidam a revisão enquanto o aprendizado está habilitado; mudanças em preferências relevantes também invalidam. Perfis sem novas interações são atualizados no máximo uma vez ao dia, e a seleção semanal é trocada pela primeira geração da semana ISO. O processamento é serial por usuário, retoma perfis interrompidos como `COLD_START` ou `READY` e grava conjuntos em uma transação. Uma alteração ocorrida durante a geração marca o snapshot para nova atualização. O cache nunca é compartilhado entre usuários.

Os sinais pessoais não são enviados a provedores externos. A geração usa o PostgreSQL e os embeddings locais. Não há serviço de mensageria ou container adicional. A atualização do perfil não reanalisa nem recalcula os embeddings acústicos.
