#!/usr/bin/env python3
"""Keeps prompts/ in sync with the prompts typed into AI coding agents for this project.

  record   Append one prompt. Run by the Claude Code UserPromptSubmit hook (.claude/settings.json),
           which passes {"session_id": ..., "prompt": ...} on stdin. Never fails the prompt.
  add NAME Append one prompt read as plain text from stdin, for agents without hooks (Codex, Cursor, ...).
           NAME identifies the session, e.g. "codex-2026-12-09"; reuse it for every prompt of that session.
  rebuild  Regenerate prompts/ from Claude Code's prompt log (~/.claude/history.jsonl). Replaces the
           session files it finds there; keeps files of other sessions (e.g. added by other agents).

Files: prompts/<YYYY-MM-DD>-<session id, 8 chars>.md, one per session, plus prompts/README.md (index).
Obvious secrets (API keys, tokens, private keys) are redacted before anything is written.
"""
import datetime
import glob
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, 'prompts')

SECRETS = [
    re.compile(r'-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----', re.S),
    re.compile(r'\bsk-ant-[A-Za-z0-9_\-]{10,}'),
    re.compile(r'\bsk-[A-Za-z0-9_\-]{20,}'),
    re.compile(r'\b(?:ghp|gho|ghu|ghs|ghr|github_pat)_[A-Za-z0-9_]{20,}'),
    re.compile(r'\bAKIA[0-9A-Z]{16}\b'),
    re.compile(r'\bxox[abprs]-[A-Za-z0-9\-]{10,}'),
    re.compile(r'\beyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}'),  # JWT
]

README_HEAD = """# Prompts

The prompts typed into AI coding agents while building this project, one file per session, oldest first.
Slash commands (`/init`, ...) and `!` shell commands are listed too, marked as commands.

New prompts are appended automatically by a Claude Code hook (`.claude/settings.json` →
`scripts/prompts.py record`). Don't edit these files by hand; see the "Prompt log" convention in `AGENTS.md`.
"""

README_GAPS = """## Gaps

- The project started on 2026-09-21 (first commit), but Claude Code's prompt log for it starts on
  2026-10-25. Prompts from before that date aren't stored on this machine.
- One prompt on 2026-10-25 was a 417-line paste; Claude Code no longer has the pasted text.
"""


def redact(text):
    for pattern in SECRETS:
        text = pattern.sub('[REDACTED]', text)
    return text


def kind(text):
    if text.startswith('/'):
        return 'slash command'
    if text.startswith('!'):
        return 'shell command'
    return None


def entry(when, text, pasted=()):
    text = redact(text.rstrip())
    k = kind(text)
    lines = [f"## {when:%H:%M}" + (f" · {k}" if k else ""), ""]
    if k:
        lines.append(f"`{text}`")
    else:
        lines += ["```text", text.replace("```", "ʼʼʼ"), "```"]
    for content in pasted:
        if content:
            lines += ["", "Pasted text:", "", "```text", redact(content.rstrip()).replace("```", "ʼʼʼ"), "```"]
        else:
            lines += ["", "_The pasted text was not kept by Claude Code and can't be recovered._"]
    return "\n".join(lines) + "\n\n"


def header(when, session_id):
    return f"# Session {when:%Y-%m-%d} ({short(session_id)})\n\n- Session id: `{session_id}`\n\n"


def short(session_id):
    # Claude session ids are UUIDs (first 8 chars are unique enough); keep names like "codex-2026-12-09" whole.
    return session_id[:8] if re.match(r'^[0-9a-f]{8}-', session_id) else re.sub(r'[^A-Za-z0-9_-]', '-', session_id)


def session_file(session_id, when):
    existing = glob.glob(os.path.join(OUT, f"*-{short(session_id)}.md"))
    return existing[0] if existing else os.path.join(OUT, f"{when:%Y-%m-%d}-{short(session_id)}.md")


def write_readme():
    rows, total = [], 0
    for path in sorted(glob.glob(os.path.join(OUT, '[0-9]*.md'))):
        body = open(path, encoding='utf-8').read()
        prompts = re.findall(r'^## \d\d:\d\d\n\n```text\n(.*?)\n', body, re.M)
        total += len(prompts)
        name = os.path.basename(path)
        first = prompts[0] if prompts else (re.findall(r'^`(.+)`$', body, re.M) or [''])[0]
        first = first if len(first) <= 90 else first[:87] + '...'
        rows.append(f"| {name[:10]} | [{name[11:-3]}]({name}) | {len(prompts)} | {first.replace('|', chr(92) + '|')} |")
    text = (README_HEAD + f"\n{total} prompts in {len(rows)} sessions.\n\n"
            + "| Date | Session | Prompts | First prompt |\n|---|---|---|---|\n"
            + "\n".join(rows) + "\n\n" + README_GAPS)
    with open(os.path.join(OUT, 'README.md'), 'w', encoding='utf-8') as f:
        f.write(text)


def record(raw_session=None):
    try:
        if raw_session:
            prompt, session_id = sys.stdin.read(), raw_session
        else:
            data = json.load(sys.stdin)
            prompt, session_id = data.get('prompt') or '', data.get('session_id') or 'unknown'
        if not prompt.strip():
            return
        now = datetime.datetime.now()
        os.makedirs(OUT, exist_ok=True)
        path = session_file(session_id, now)
        new = not os.path.exists(path)
        with open(path, 'a', encoding='utf-8') as f:
            if new:
                f.write(header(now, session_id))
            f.write(entry(now, prompt))
        write_readme()
    except Exception as exception:  # a broken log must never block the user's prompt
        print(f"prompts.py record: {exception}", file=sys.stderr)


def rebuild():
    history = os.path.expanduser('~/.claude/history.jsonl')
    sessions = {}
    for line in open(history, encoding='utf-8'):
        try:
            e = json.loads(line)
        except ValueError:
            continue
        if e.get('project') == ROOT:
            sessions.setdefault(e.get('sessionId', 'unknown'), []).append(e)
    os.makedirs(OUT, exist_ok=True)
    for session_id, items in sessions.items():
        items.sort(key=lambda e: e['timestamp'])
        start = datetime.datetime.fromtimestamp(items[0]['timestamp'] / 1000)
        for old in glob.glob(os.path.join(OUT, f"*-{short(session_id)}.md")):
            os.remove(old)
        with open(os.path.join(OUT, f"{start:%Y-%m-%d}-{short(session_id)}.md"), 'w', encoding='utf-8') as f:
            f.write(header(start, session_id))
            for e in items:
                when = datetime.datetime.fromtimestamp(e['timestamp'] / 1000)
                pasted = [p.get('content', '') for p in (e.get('pastedContents') or {}).values()]
                f.write(entry(when, e['display'], pasted))
    write_readme()
    print(f"rebuilt {len(sessions)} sessions in {OUT}")


if __name__ == '__main__':
    command = sys.argv[1] if len(sys.argv) > 1 else ''
    if command == 'record':
        record()
    elif command == 'add' and len(sys.argv) == 3:
        record(sys.argv[2])
    elif command == 'rebuild':
        rebuild()
    else:
        sys.exit(__doc__)
