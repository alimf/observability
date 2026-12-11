# Architecture Decision Records

Significant, hard-to-reverse decisions about this system, one file per decision, numbered in order. The format is
based on Michael Nygard's ADR template.

| ADR | Title | Status |
|---|---|---|
| [0001](0001-record-architecture-decisions.md) | Record architecture decisions | Accepted |
| [0002](0002-bounded-contexts-and-responsibilities.md) | Four bounded contexts and their responsibilities | Accepted |
| [0003](0003-database-per-service.md) | Database per service, no shared data ownership | Accepted |
| [0004](0004-acyclic-service-dependencies.md) | Acyclic service dependencies with Ordering as the only orchestrator | Accepted |
| [0005](0005-sku-as-cross-context-product-reference.md) | SKU code as the cross-context product reference | Proposed |
| [0006](0006-order-snapshots-product-and-price.md) | Orders keep immutable product and price snapshots | Accepted |
| [0007](0007-synchronous-order-orchestration-with-reservations.md) | Synchronous order orchestration with expiring stock reservations | Proposed |
| [0008](0008-internal-apis-and-service-authentication.md) | Internal APIs and service-to-service authentication | Proposed |
| [0009](0009-micrometer-meters-through-the-otel-agent-bridge.md) | Micrometer meters exported through the OpenTelemetry agent's bridge, allow-listed | Accepted |
| [0010](0010-metric-ownership-enforced-per-layer.md) | One owner per metric, enforced where each source can be switched off | Accepted |

The overall picture is in [`docs/architecture/service-boundaries.md`](../architecture/service-boundaries.md).

## Statuses

- **Proposed:** recommended and ready to build on, but waiting for the owner's confirmation.
- **Accepted:** agreed. Code and docs must follow it.
- **Superseded by ADR-NNNN:** replaced. The file stays for history.
- **Deprecated:** no longer applies, and nothing replaced it.

## Rules

- Never rewrite an accepted ADR's decision. Write a new ADR that supersedes it, and update both statuses.
- A change that contradicts an ADR either follows the ADR or comes with a new ADR in the same pull request.
- Keep ADRs short: the context that forced the decision, the decision, and its consequences (good and bad).

## Template

```markdown
# ADR-NNNN: <decision as a short phrase>

- Status: Proposed | Accepted | Superseded by ADR-NNNN | Deprecated
- Date: YYYY-MM-DD
- Related: ADR-NNNN, docs/...

## Context
What forces are at play, and what problem needs a decision.

## Decision
What we will do, stated in full sentences ("We will ...").

## Consequences
What becomes easier, what becomes harder, and what follow-up work this creates.

## Alternatives considered
Each option that was rejected, and why.
```
