# ADR-0018: Auditoria de timestamps com Clock injetado

- **Status:** aceito
- **Data:** 2026-08-13
- **Substitui / Substituído por:** —

## Contexto

As quatro entidades que carregam o par `created_at`/`updated_at` (`users`, `subscriptions`, `shows`, `episodes`) repetiam o mesmo gancho `@PreUpdate` lendo `Instant.now()`, enquanto o `created_at` vinha de um parâmetro `Instant now` que o serviço tirava do `Clock` injetado. O `Clock` é bean desde o começo por um motivo concreto: o roll-over do período de cobrança precisa ser testável sem esperar um mês. Com duas fontes de tempo na mesma linha, uma linha escrita sob relógio fixo se contradiz — `created_at` na data do teste, `updated_at` na hora de parede. Hoje isso é latente, porque nenhum teste de integração fixa o relógio no contexto, e nenhuma regra de negócio lê `updated_at`: a ordenação de episódios usa `created_at` e a trilha de "quando o episódio mudou de estado" é a tabela `episode_state_transitions`, escrita com `clock.instant()` explícito. Mas a duplicação existia em quatro lugares e a inconsistência apareceria no primeiro teste que fixasse o relógio.

## Decisão

Usaremos **Spring Data JPA Auditing** com um `DateTimeProvider` ligado ao bean `Clock` para carimbar `created_at` e `updated_at`, e nenhuma entidade lerá o relógio do sistema. Timestamps que são fato de negócio — quando um estado mudou, quando um perfil de voz foi editado — continuam argumento explícito escrito pelo serviço.

## Alternativas consideradas

- **Manter `@PreUpdate` com `Instant.now()`** — é o estado anterior e não custava nada para escrever. Rejeitada porque replica a mesma linha em quatro entidades e mantém `updated_at` fora do alcance do `Clock`, que é justamente o mecanismo que o resto do serviço usa para ser testável.
- **Exigir `Instant` nos métodos de transição da entidade** — a alternativa "purista": nenhum gancho de framework, tudo passado como argumento. Rejeitada porque empurra uma preocupação de persistência para dentro da assinatura de `transitionTo`, e a premissa dela não vale aqui: `EpisodeEntity` não é um POJO de domínio, vive em `persistence` por decisão do ADR-0013, e a regra de estado já está em `EpisodeStatus`, enum puro testável sem Spring. Pagaríamos ruído em todo call site para tornar testável um campo que nenhum teste de domínio deveria olhar.
- **Default do banco ou trigger** — o schema já tem `default now()` nas colunas, mas o Hibernate envia `null` explícito e o default nunca dispara; fazer valer exigiria trigger. Rejeitada porque poria a regra fora do alcance do `Clock` injetado, tornando o timestamp impossível de fixar em teste — o oposto do problema que se quer resolver.
- **`@MappedSuperclass` com os dois campos** — eliminaria a repetição das anotações também. Rejeitada porque amarraria quatro agregados de features diferentes a uma hierarquia comum por causa de duas colunas, contra o package-by-feature do ADR-0013. Anotar cada entidade custa três linhas e não cria acoplamento entre fatias.

## Consequências

- Uma única fonte de tempo para as colunas de housekeeping, e timestamps determinísticos sob relógio fixo. `JpaAuditingIT` prova isso movendo o relógio entre a criação e a atualização, o que um `Clock.fixed` não conseguiria demonstrar — com relógio parado não dá para distinguir "carimbado a partir do relógio" de "nunca carimbado".
- Os construtores perderam o parâmetro `Instant now`. Isso não é cosmético: o `AuditingHandler` sobrescreve o que o construtor tivesse atribuído, então manter o parâmetro seria uma assinatura mentirosa.
- Fica pior: os campos passam a ser preenchidos por um listener invisível no construtor. Uma entidade construída fora do contexto Spring nasce com `created_at`/`updated_at` nulos, e o `EpisodeEntityTest` roda exatamente assim. É aceitável porque nenhum teste de domínio olha esses campos — e um que passasse a olhar estaria testando o Hibernate, não a regra.
- Fica pior: as entidades passam a depender de anotações do Spring Data no subpacote `persistence`. Não fere o ADR-0013, que proíbe anotação de framework no `domain`, mas é mais um framework tocando o mapeamento.
- Risco assumido: as entidades têm ID atribuído e não têm `@Version`, então `save()` passa por `merge()` e o carimbo cai na cópia gerenciada devolvida, não na instância passada. Os três call sites atuais usam o retorno de `save()`; um call site novo que guarde a instância construída vai levar `created_at` nulo para a resposta, e nada no compilador avisa.
- Em `UserProvisioner`, o `created_at` do usuário e o início do período de cobrança viraram duas leituras separadas do relógio em vez de um `now` compartilhado. Idênticos sob relógio fixo, microssegundos de diferença em produção; nenhuma regra compara os dois.
