# CLAUDE.md

@AGENTS.md

## Claude Code specifics

- `.claude/rules/*.md` load automatically (path-scoped through their `paths:` front matter); you don't need to open
  them by hand as the table above tells other agents to.
- Each module's `CLAUDE.md` imports its `AGENTS.md`. Put shared guidance in `AGENTS.md`, and only Claude-specific
  notes here.
