# ADR-0001: Record architecture decisions

- Status: Accepted
- Date: 2026-12-09
- Related: [`docs/adr/README.md`](README.md)

## Context

The system is growing from three services to five, and both people and AI coding agents change it. Decisions
such as service boundaries, data ownership and integration style are currently spread across README tables,
`AGENTS.md` notes and code comments. Agents in particular need one place that says what was decided and why, so a
change doesn't quietly undo an earlier trade-off.

## Decision

We will record architecturally significant decisions as ADRs in `docs/adr/`, numbered in order, using the template
in `docs/adr/README.md`. A decision is significant if it is hard to reverse or affects more than one service: service
boundaries, data ownership, integration style, security model, cross-cutting technology choices.

`AGENTS.md` points agents at this folder. Any change that contradicts an accepted ADR must either be rejected or come
with a superseding ADR in the same pull request.

## Consequences

- Rationale survives after the conversation or pull request that produced it.
- Reviewers and agents can check a change against explicit decisions.
- Writing an ADR adds a small cost to significant changes, which is intended.

## Alternatives considered

- **Keep decisions in README and `AGENTS.md`:** those files describe the current state, not why it is that way or
  what was rejected. They're also already long.
- **A wiki outside the repository:** it drifts from the code and isn't visible to coding agents.
