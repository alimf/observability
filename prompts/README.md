# Prompts

The prompts typed into AI coding agents while building this project, one file per session, oldest first.
Slash commands (`/init`, ...) and `!` shell commands are listed too, marked as commands. Git operations
(`!git`/`!gh` commands, `/ship`, and prompts that only say "commit", "push", "open a PR", "merge", ..., perhaps after
a short follow-up like "yes fix the test, then commit and push") are left out, and so is local-environment
housekeeping (`!docker` commands, "stop the containers", "remove the images too", "yes remove them" right after).

New prompts are appended automatically by a Claude Code hook (`.claude/settings.json` →
`scripts/prompts.py record`). Don't edit these files by hand; see the "Prompt log" convention in `AGENTS.md`.

54 prompts in 11 sessions.

| Date | Session | Prompts | First prompt |
|---|---|---|---|
| 2026-10-25 | [7e48c13f](2026-10-25-7e48c13f.md) | 3 | [Pasted text #1 +417 lines] |
| 2026-11-07 | [9c7a0d7a](2026-11-07-9c7a0d7a.md) | 1 | follow industry standard microservice architecture as a senior software architect, rest... |
| 2026-12-05 | [cd75a0b8](2026-12-05-cd75a0b8.md) | 3 | read the project create file named PLAN.md add next 10 things to be implemented to make... |
| 2026-12-06 | [1da0c021](2026-12-06-1da0c021.md) | 0 | /model |
| 2026-12-06 | [f2a8405b](2026-12-06-f2a8405b.md) | 0 | /logout |
| 2026-12-08 | [c5287881](2026-12-08-c5287881.md) | 8 | want to upgrade spring boot latest stable version, so I can use spring ai latest featur... |
| 2026-12-09 | [ca26e0b3](2026-12-09-ca26e0b3.md) | 10 | think like solution archtecht in software industry. Add some convention that should be ... |
| 2026-12-10 | [6f2fcc7b](2026-12-10-6f2fcc7b.md) | 14 | modify the process not include git operation related prompts or command to prompts folder |
| 2026-12-11 | [2ad9e1d6](2026-12-11-2ad9e1d6.md) | 5 | Introduce Micrometer as a complementary metrics instrumentation library based on the ap... |
| 2026-12-12 | [a72beac5](2026-12-12-a72beac5.md) | 7 | some of the rule files under .claude and agent.md and claude.md in the projects and ser... |
| 2026-12-14 | [b18b9a97](2026-12-14-b18b9a97.md) | 3 | Introduce or extend the root Makefile to provide a consistent interface for Docker-base... |

## Gaps

- The project started on 2026-09-21 (first commit), but Claude Code's prompt log for it starts on
  2026-10-25. Prompts from before that date aren't stored on this machine.
- One prompt on 2026-10-25 was a 417-line paste; Claude Code no longer has the pasted text.
