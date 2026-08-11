# Spec 0005 — Consumo de eventos no Core API

- **Status:** rascunho
- **Data:** 2026-08-11
- **ADRs relacionados:** 0006, 0013, 0015
- **Specs relacionadas:** 0001 (pipeline), 0004 (planos e cota)

## Objetivo

Hoje o pipeline é de mão única: o Core API publica `episode.uploaded.v1` e o episódio fica preso em `AUDIO_PROCESSING` para sempre, porque ninguém escuta a resposta do worker. Esta spec define o outro lado — como o Core API consome `media.transcribing.v1`, `media.processed.v1` e `processing.failed.v1`, o que grava, quando debita a cota e o que faz com uma mensagem que não deveria existir.

É também onde a cota deixa de ser decorativa: a spec 0004 checa saldo no upload, mas o **débito** acontece no consumo de `media.processed`, e sem consumidor o `usage_ledger` tem leitor e nenhum escritor.

## Escopo

**Dentro:** consumo das três filas contratadas (`media-transcribing`, `media-processed`, `processing-failed`), transições de estado resultantes, persistência dos caminhos de blob e da duração, débito de minutos no ledger, política de retry e dead-letter, idempotência sob entrega *at-least-once*, observabilidade do que cai na DLQ.

**Fora:**

- **Mecanismo de consumo** (cliente do SDK, threads, *prefetch*) — é decisão de arquitetura e vai para um ADR próprio na implementação, junto com a extensão do enum `EventType`, hoje só de publicação (regra 1 do projeto).
- **Reprocessamento de `FAILED`** — a máquina de estados já permite (`FAILED → AUDIO_PROCESSING`), mas não existe endpoint em `contracts/openapi/core-api.v1.yaml`. Lacuna registrada abaixo; fechar exige `/contract` + spec própria.
- **Geração de conteúdo** (spec 0003) — esta spec entrega o episódio em `GENERATING` e para aí. Quem consome esse estado é a fatia `content`.
- **Persistência das `metrics`** do `media.processed` (loudness antes/depois, silêncio removido) e do campo `retryable` do `processing.failed` — não há colunas e nada as consome ainda; vão para log/telemetria.
- **Job de limpeza de `PENDING_UPLOAD`** (spec 0001) — não é consumo de evento.
- Reação a eventos publicados pelo próprio Core API: ninguém consome `episode.uploaded.v1` além do worker.

## Comportamento

### Filas e destinos

| Fila | Evento | Efeito no episódio |
|---|---|---|
| `media-transcribing` | `media.transcribing.v1` | `AUDIO_PROCESSING → TRANSCRIBING`, grava `duration_seconds` |
| `media-processed` | `media.processed.v1` | `→ GENERATING`, grava blobs/duração, debita a cota |
| `processing-failed` | `processing.failed.v1` | `→ FAILED` com `stage`, `errorCode`, `errorMessage` |

As filas já existem no emulador local (`infra/servicebus-config.json`) com `MaxDeliveryCount: 5` e `LockDuration: PT1M` — a política descrita aqui assume esses valores, e o IaC de produção deve reproduzi-los.

### `media.transcribing.v1`

Evento de progresso, publicado quando a cadeia FFmpeg termina e a transcrição começa. Transiciona `AUDIO_PROCESSING → TRANSCRIBING` e grava `duration_seconds` do áudio limpo — é o que dá à UI uma estimativa de espera na etapa mais longa do pipeline (Whisper sobre 90 minutos de áudio não é instantâneo).

É **best-effort, por decisão**. Viaja em fila própria, sem garantia de ordem contra o `media.processed`, e nada no pipeline depende dele: perdido, atrasado ou duplicado, o episódio conclui do mesmo jeito. Um evento de progresso que pudesse travar o progresso seria pior que não existir.

### `media.processed.v1`

Numa única transação:

1. Carrega o episódio por `episodeId` — **sem filtro de posse**: quem publicou foi o worker, não um usuário, e o dono é derivado, não informado.
2. Grava `processed_blob_path`, `transcript_blob_path` e `duration_seconds` (do áudio **limpo**, conforme o schema — reescreve o valor que o evento de progresso já tinha gravado, e é o autoritativo).
3. Transiciona até `GENERATING`.
4. Debita a cota (abaixo).

O passo 3 aceita **dois** estados de partida, e essa é a tolerância que torna o evento de progresso dispensável:

- **`TRANSCRIBING`** — caminho normal, o progresso chegou: uma transição.
- **`AUDIO_PROCESSING`** — o progresso se perdeu, ainda está na fila ou foi para a DLQ: **duas** transições no mesmo instante, com a razão dizendo que a de transcrição é retroativa (`"transcription reported complete"`), para que o histórico não sugira uma medição que ninguém fez. É o mesmo idioma que `completeUpload` já usa ao registrar `RECEIVED → AUDIO_PROCESSING` de uma vez.

Nada disso muda o enum `EpisodeStatus`: não existe salto de `AUDIO_PROCESSING` direto para `GENERATING`, e não deve passar a existir — a tolerância vive no serviço, que dá dois passos legais, não na regra de quais passos são legais.

### Débito da cota

- Minutos = `ceil(durationSeconds / 60)` — arredondar para cima é o que faz um episódio de 30 s custar um minuto, e não zero.
- Usuário = dono derivado por `episode → show → user`. O evento não carrega usuário e não deve carregar: o dono pode mudar, o episódio não.
- `period_start` = início do período vigente da assinatura **no momento do consumo**, não no do upload. Um episódio que atravessa a virada do ciclo é cobrado no período em que terminou.
- **No máximo um débito por episódio em toda a sua vida.** Antes de inserir, consulta-se a existência de qualquer linha do ledger para aquele `episode_id`, em qualquer período; havendo uma, o débito é pulado. Isso é mais forte que a constraint `(episode_id, period_start)`, que sozinha deixaria um reprocessamento no mês seguinte cobrar de novo — o custo do reprocessamento é da plataforma, não do criador (spec 0004, e o javadoc de `EpisodeStatus` diz o mesmo). A constraint permanece como rede contra duas entregas simultâneas.
- **O débito nunca aborta o episódio.** Estourar o limite é permitido: o saldo fica negativo e é o próximo `POST /episodes` que recebe `403 PLAN_QUOTA_EXCEEDED` — o overdraft único da spec 0004.

### `processing.failed.v1`

Transiciona para `FAILED` e grava `failed_stage`, `error_code` e `error_message` **como vieram no evento**. O `stage` é do worker, não do episódio: uma falha em `TRANSCRIBING` chega para um episódio que, sem evento de progresso, ainda está em `AUDIO_PROCESSING`. O estado do episódio diz onde ele parou; `failed_stage` diz o que quebrou.

`retryable` não é persistido — não há coluna e não há endpoint de reprocessamento para consumi-lo. Vai para o log, para que a informação exista quando a lacuna for fechada.

### Entrega, retry e dead-letter

A entrega é *at-least-once*: toda mensagem pode chegar mais de uma vez, e o consumidor é escrito para que isso seja irrelevante. O desfecho de cada mensagem é um destes quatro:

| Situação | Desfecho | Por quê |
|---|---|---|
| Processada com sucesso | `complete`, **depois** do commit | Falhar entre commit e settle reentrega a mensagem, e a reentrega é inofensiva; a ordem inversa perderia o efeito |
| Episódio fora do estado esperado — antes **ou** depois dele | `complete`, sem alterar nada, log em `DEBUG` | Reentrega é o funcionamento normal do broker, não um incidente: não pode virar ruído na DLQ |
| Falha transitória — banco indisponível, `BlobAccessException` | `abandon` | Reentrega imediata; esgotado o `MaxDeliveryCount` (5), o próprio broker manda para a DLQ |
| Veneno determinístico — JSON ilegível, payload fora do schema, `eventType` desconhecido, `episodeId` inexistente | `deadLetter` na primeira entrega, com `reason`/`description` | Reentregar cinco vezes algo que falha igual em todas só atrasa a descoberta |

Três consequências que a tabela deixa implícitas e a implementação deve respeitar:

- **DLQ significa "um humano precisa olhar".** Toda mensagem morta sai com log em `ERROR` contendo `eventId`, `episodeId` e o motivo. Uma duplicata jamais chega lá.
- **"Antes do estado esperado" não é impossível.** O `completeUpload` publica o evento e comita depois: publicado com o commit falhando, o worker processa um episódio que continua em `PENDING_UPLOAD`, e o `media.processed` chega para um episódio que nunca saiu do upload. Descartar é o certo — o cliente repete o `upload-complete`, o pipeline recomeça e um `media.processed` novo virá. Descartar **não** é perder trabalho: o áudio limpo e a transcrição estão no blob, nos mesmos caminhos determinísticos.
- **Um `processing.failed` para um episódio em estado não-falível** (`PENDING_UPLOAD`, `IN_REVIEW`, `READY`, ou já `FAILED`) é log em `WARN` + `complete` — não é DLQ. A mensagem é redundante, não acionável; o operador não teria o que fazer com ela.

O trabalho por mensagem é uma transação curta, bem dentro do `LockDuration` de 1 minuto. Concorrência baixa e configurável: o serviço escala a zero (ADR-0005) e o gargalo do pipeline é o worker, não o consumo.

### Idempotência, em uma frase

O guarda é o **estado do episódio**, não uma tabela de mensagens vistas: `media.transcribing` só age sobre um episódio em `AUDIO_PROCESSING`, `media.processed` sobre um em `AUDIO_PROCESSING` ou `TRANSCRIBING`, `processing.failed` só sobre um estado falível, e o débito só sobre um episódio sem linha no ledger. Não há deduplicação por `eventId` porque não é preciso haver — o que se protege é o efeito, e cada efeito já tem uma condição própria.

Um caso aceito para o MVP: um `media.processed` atrasado da execução anterior, chegando depois de um reprocessamento, é indistinguível do novo — os caminhos de blob são determinísticos e o conteúdo é equivalente. O episódio termina em `GENERATING` de qualquer forma.

## Critérios de aceite

- [ ] `media.transcribing.v1` move o episódio de `AUDIO_PROCESSING` para `TRANSCRIBING` e grava `duration_seconds`; o `media.processed.v1` seguinte fecha em `GENERATING` com **uma** transição.
- [ ] Perdido o `media.transcribing.v1`, o `media.processed.v1` ainda leva o episódio de `AUDIO_PROCESSING` a `GENERATING`, registrando as duas transições — o pipeline não depende do evento de progresso.
- [ ] `media.transcribing.v1` chegando depois do `media.processed.v1` (fora de ordem) é descartado sem alterar estado nem ir para a DLQ.
- [ ] `media.processed.v1` grava `processed_blob_path`, `transcript_blob_path` e `duration_seconds`.
- [ ] O mesmo `media.processed.v1` entregue duas vezes produz **uma** linha no `usage_ledger` e nenhuma transição extra.
- [ ] Um episódio de 1 830 s debita 31 minutos (`ceil`), atribuídos ao dono do show e ao período vigente da assinatura.
- [ ] Episódio que estoura o limite conclui em `GENERATING`, o saldo fica negativo e o `POST /episodes` seguinte responde `403 PLAN_QUOTA_EXCEEDED`.
- [ ] `GET /me` reflete o débito imediatamente após o consumo.
- [ ] Reprocessar um episódio `FAILED` e concluí-lo não gera segundo débito — inclusive se a conclusão cair no período seguinte.
- [ ] `processing.failed.v1` leva a `FAILED` com `stage`, `errorCode` e `errorMessage` do evento, visíveis em `GET /episodes/{id}`.
- [ ] Mensagem com JSON inválido ou `data` fora do schema vai para a DLQ **na primeira entrega**, com log em `ERROR`, e nenhum episódio muda de estado.
- [ ] `media.processed.v1` com `episodeId` inexistente vai para a DLQ; não derruba o consumidor nem trava a fila.
- [ ] Falha transitória do banco no meio do consumo devolve a mensagem à fila, e a reentrega seguinte conclui com sucesso — sem débito duplicado.
- [ ] `processing.failed.v1` para um episódio já `FAILED` é aceito e descartado com log em `WARN`, sem ir para a DLQ.
- [ ] O handler é testável sem broker: um teste de fatia entrega o payload diretamente e verifica estado, transições e ledger. A entrega real pela fila é coberta por `emulatorTest` (ADR-0015).

## Questões em aberto

- ~~**`TRANSCRIBING` não tem quem o escreva ao vivo.**~~ **Resolvido em 2026-08-11:** `contracts/events/media.transcribing.v1.json` e a fila `media-transcribing`. O estado passou a ser alcançado por evento, e a spec acima descreve tanto o caminho com ele quanto o sem.
- **Não há endpoint de reprocessamento.** A máquina de estados permite `FAILED → AUDIO_PROCESSING` e o `retryable` do evento diz quando vale a pena, mas o contrato REST não expõe nada — hoje só um `INSERT` manual na fila reprocessa um episódio. Precisa de `/contract` e provavelmente de uma regra de limite (reprocessar sem teto é um jeito de gastar cota alheia).
- **`metrics` do `media.processed` sem destino.** Loudness antes/depois e segundos de silêncio removidos são exatamente o que dá ao criador a sensação de que algo aconteceu com o áudio dele. Merecem colunas e um lugar na tela de revisão — ou merecem sair do contrato.
- **Alerta sobre a DLQ.** Log em `ERROR` é o mínimo; com Application Insights no ar, a DLQ com profundidade > 0 deveria disparar alerta. Fica para quando houver IaC.
