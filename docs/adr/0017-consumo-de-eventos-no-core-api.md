# ADR-0017: Consumo de eventos no core-api

- **Status:** aceito
- **Data:** 2026-08-11
- **Substitui / Substituído por:** —

## Contexto

A spec 0005 define o comportamento do consumo — quem transiciona o quê, quando debita, o que morre na DLQ — e deixou explicitamente para um ADR o **mecanismo**: qual cliente recebe a mensagem, quem decide o desfecho dela e onde o contrato é verificado. O ADR-0015 já fixou o publicador no SDK do Azure com connection string, então a escolha aqui é menos sobre o que é possível e mais sobre o que é coerente com o que já existe.

Duas forças novas. Primeira: a spec exige quatro desfechos distintos por mensagem (`complete`, `abandon`, `deadLetter` imediato, e `complete` silencioso para o que é redundante), e desfecho errado tem consequência assimétrica — reentregar veneno atrasa a descoberta, matar uma duplicata gera alarme falso. Segunda: `contracts/README.md` manda o consumidor validar antes de processar, e até aqui a validação de schema só existia em teste (`RecordingEventPublisher`), onde nenhuma mensagem de verdade passa.

Uma terceira força é ambiental: o Spring Boot 4 é recente, e as integrações de terceiros que embrulham o Service Bus andam atrás dele.

## Decisão

Usaremos o **`ServiceBusProcessorClient` do próprio SDK**, um por fila, com *auto-complete desligado* e o desfecho de cada mensagem decidido por um **dispatcher puro** — uma classe sem SDK que devolve `COMPLETE`, `ABANDON` ou `DEAD_LETTER` — cabendo ao adapter apenas aplicar o veredito. A validação contra os JSON Schemas de `contracts/events/` passa a rodar **em produção, antes do handler**, e não só nos testes.

## Alternativas consideradas

- **Spring Cloud Azure (`spring-cloud-azure-starter-servicebus`)** — daria `@ServiceBusListener` e configuração declarativa, e é o que a maioria dos projetos Spring usaria. Rejeitada por duas razões independentes: a matriz de compatibilidade dela persegue o Spring Boot, e apostar a fatia inteira numa integração que pode não suportar o Boot 4 é risco sem retorno; e a granularidade de settlement que a spec 0005 exige é justamente o que a camada declarativa esconde. Somando-se ao ADR-0015, que já usa o SDK cru para publicar, o starter traria uma segunda forma de falar com o mesmo broker.
- **JMS (`spring-cloud-azure-starter-servicebus-jms`)** — API familiar, mas troca o modelo de settlement do Service Bus por `acknowledge`/rollback de sessão JMS. Dead-letter deixa de ser uma operação explícita com motivo e vira efeito colateral de contagem de entrega — exatamente a distinção que a spec quer poder fazer.
- **`ServiceBusReceiverClient` (pull) num laço próprio** — daria controle total, e é o que o `ServiceBusEventPublisherEmulatorIT` usa para inspecionar filas. Rejeitada para produção porque significaria escrever à mão o *thread pool*, a renovação de lock e a reconexão que o processor já traz prontos.
- **Validar só com Jackson estrito** (`FAIL_ON_UNKNOWN_PROPERTIES` mais campos obrigatórios) — não exigiria dependência nova em runtime e pegaria a maioria dos payloads errados. Rejeitada porque não cobre o que o schema diz além da forma: `format: uuid`, o enum de `stage`, `maxLength` do `errorMessage`. "O consumidor valida contra o contrato" viraria "o consumidor valida contra o que o Jackson entende do contrato", que é uma promessa mais fraca do que a que o `contracts/README.md` faz.
- **Deduplicar por `eventId` numa tabela de mensagens processadas** — a defesa clássica contra entrega repetida. Rejeitada porque cada efeito desta fatia já tem uma condição própria de idempotência (estado do episódio, unicidade no ledger), e uma tabela de dedup seria uma segunda fonte de verdade sobre "isto já aconteceu", com retenção e limpeza próprias, protegendo algo que já está protegido.

## Consequências

- O desfecho de cada mensagem vira **testável sem broker**: o dispatcher é uma função de mensagem para veredito, então cada linha da tabela de settlement da spec 0005 é um teste unitário de milissegundos. É o mesmo movimento do ADR-0015 ao pôr a tradução de falha no adapter — a lógica que importa não depende de infraestrutura para ser exercitada.
- Em compensação, ciclo de vida é problema nosso: o processor é um bean com `SmartLifecycle`, e subir/parar junto com o contexto é código que o starter teria dado de graça. A configuração `lavra.messaging.consumer.enabled` existe para que os testes de fatia não abram conexão nenhuma — os handlers são chamados diretamente. Não é bypass de perfil no sentido que o ADR-0012 proíbe: não desliga regra de negócio nem de segurança, desliga um cliente de rede.
- O `json-schema-validator` sai do escopo de teste e entra no runtime, com os schemas de `contracts/events/` copiados para os resources do serviço. Custo: uma dependência a mais e a validação por mensagem. Ganho: mensagem fora do contrato morre na DLQ com o erro do schema no log, em vez de virar `NullPointerException` três camadas adiante.
- **Os schemas passam a ser artefato de runtime, não só de build.** Editar um arquivo em `contracts/events/` muda o que o serviço aceita em produção — que é o objetivo, e também o risco: afrouxar um schema para "destravar" uma mensagem é agora uma mudança de uma linha. A regra de imutabilidade do `contracts/README.md` é o que segura isso, e ela é convenção, não mecanismo.
- Enums separados para o que se publica (`EventType`) e o que se consome (`ConsumedEventType`): `publish` não aceita um evento que só entra, e o compilador é quem garante. O preço é a assimetria de nomes, aceita para não renomear o que já está em uso.
- A busca do episódio pelo consumidor usa `select ... for update`: sem usuário na mensagem, não há a trava natural que o `findOwned` dá, e duas entregas simultâneas da mesma mensagem escreveriam duas linhas idênticas no histórico. Serializar por episódio custa pouco no volume deste produto e fecha a corrida para os três handlers de uma vez; a constraint do ledger permanece como rede.
- Um teste com o emulador continua obrigatório e continua fora do `gradle test` (ADR-0015): sem ele, nome de fila errado só apareceria quando o media-worker existisse.
