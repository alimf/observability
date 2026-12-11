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
Background-task notifications are not logged (nobody typed them). Git operations are not logged either: `!git ...`/`!gh ...` shell commands, git slash commands (/ship, /steward, /commit, ...)
and prompts that only ask for git work ("commit and push", "open a PR", "merge the PR", "delete the branch"), or for
git work after a short follow-up of at most FOLLOW_UP_WORDS words ("yes fix the test, then commit, push and open a PR").
A prompt that asks for more work than that ("add the flag to the gateway, commit and push") is kept whole.
Local-environment housekeeping is not logged either: `!docker ...` commands, prompts that only stop or remove Docker
things ("stop the containers", "remove the images too", "prune the build cache too"), and a bare confirmation right
after one ("yes remove them"). They change no project file, so no commit needs to point at them.
"""
import datetime
import glob
import json
import os
import re
import sys
import tempfile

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

GIT_SLASH_COMMANDS = {'ship', 'ship-local', 'steward', 'commit', 'commit-push-pr', 'pr', 'push', 'merge', 'rebase',
                      'branch', 'review-pr', 'pr-comments'}
GIT_SHELL_COMMANDS = {'git', 'gh'}
# Git words and phrases; "<name> branch" also removes the branch's name.
GIT_WORDS = re.compile(r"\b(?:[\w./-]+\s+)?branch(?:es)?\b|\bpull\s+requests?\b|\b(?:git|gh|prs?|commit\w*|push\w*"
                       r"|merg\w*|rebas\w*|stash\w*|checkout|cherry-pick\w*|amend\w*|squash\w*|fetch\w*|pull\w*|tag)\b",
                       re.I)
# Words that carry no task of their own next to a git request ("yes, commit both together", "push it and open a PR").
FILLER = set("""yes y yeah yep ok okay sure please pls now then and also too it them this that these those the a an
all both together everything changes change open create delete remove do go ahead keep to on of new local remote main
origin up again with just me for latest current one""".split())
# A git request may carry a short follow-up ("fix the test, then commit"); longer prompts describe real work.
FOLLOW_UP_WORDS = 3


# Local-environment housekeeping: stopping or removing Docker things. The nouns are Docker-specific ("build cache",
# not "cache"), and at most HOUSEKEEPING_EXTRA_WORDS other words may stand next to them, so code work such as
# "remove the cache from ProductService" stays in the log.
HOUSEKEEPING_SHELL_COMMANDS = {'docker'}
HOUSEKEEPING_VERBS = re.compile(r"\b(?:stop\w*|start\w*|restart\w*|remov\w*|delet\w*|prun\w*|clean\w*|clear\w*"
                                r"|purge\w*|wip\w*|kill\w*|shut|tear|down|rm|rmi)\b", re.I)
HOUSEKEEPING_NOUNS = re.compile(r"\b(?:build\s+cache|containers?|volumes?|images?|networks?|docker|compose|stack)\b",
                                re.I)
CONFIRMATION = re.compile(r"^\s*(?:yes|y|yeah|yep|ok|okay|sure|go ahead)\b", re.I)
HOUSEKEEPING_EXTRA_WORDS = 1


def is_system_event(text):
    """Background-task notifications reach the hook like prompts, but nobody typed them."""
    return text.lstrip().startswith('<task-notification>')


def is_git_operation(text):
    """True for a prompt that asks for git work and at most a short follow-up, which the log leaves out."""
    text = text.strip()
    if text.startswith('/'):
        return text[1:].split(maxsplit=1)[0].lower() in GIT_SLASH_COMMANDS if len(text) > 1 else False
    if text.startswith('!'):
        words = text[1:].split()
        return bool(words) and words[0] in GIT_SHELL_COMMANDS
    if not GIT_WORDS.search(text):
        return False
    rest = re.findall(r"[a-z0-9']+", GIT_WORDS.sub(' ', text.lower()))
    return sum(word not in FILLER for word in rest) <= FOLLOW_UP_WORDS


def is_housekeeping(text, after_housekeeping=False):
    """True for a prompt that only stops or removes Docker things, or confirms such a request right after one."""
    text = text.strip()
    if text.startswith('!'):
        words = text[1:].split()
        return bool(words) and words[0] in HOUSEKEEPING_SHELL_COMMANDS
    if text.startswith('/') or not HOUSEKEEPING_VERBS.search(text):
        return False
    rest = re.findall(r"[a-z0-9']+", HOUSEKEEPING_NOUNS.sub(' ', HOUSEKEEPING_VERBS.sub(' ', text.lower())))
    if sum(word not in FILLER for word in rest) > HOUSEKEEPING_EXTRA_WORDS:
        return False
    return bool(HOUSEKEEPING_NOUNS.search(text)) or (after_housekeeping and bool(CONFIRMATION.match(text)))


def housekeeping_marker(session_id):
    """Remembers, between hook runs, that the session's last prompt was housekeeping (for "yes remove them")."""
    return os.path.join(tempfile.gettempdir(), f"prompts-housekeeping-{short(session_id)}")


README_HEAD = """# Prompts

The prompts typed into AI coding agents while building this project, one file per session, oldest first.
Slash commands (`/init`, ...) and `!` shell commands are listed too, marked as commands. Git operations
(`!git`/`!gh` commands, `/ship`, and prompts that only say "commit", "push", "open a PR", "merge", ..., perhaps after
a short follow-up like "yes fix the test, then commit and push") are left out, and so is local-environment
housekeeping (`!docker` commands, "stop the containers", "remove the images too", "yes remove them" right after).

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


# The hook gets pasted text inline, wrapped in these tags; the log keeps only the text.
PASTE_TAG = re.compile(r'^[ \t]*</?pasted_content\b[^>\n]*>[ \t]*\n?', re.M)
PASTE_PLACEHOLDER = re.compile(r'\[Pasted text #(\d+)(?: \+\d+ lines)?\]')


def expand_pastes(text, pasted):
    """Puts each pasted text where Claude Code's "[Pasted text #N +M lines]" placeholder stands."""
    missing = False

    def paste(match):
        nonlocal missing
        content = pasted.get(match.group(1))
        if content:
            return content.rstrip()
        missing = True
        return match.group(0)

    return PASTE_PLACEHOLDER.sub(paste, PASTE_TAG.sub('', text)).strip(), missing


def entry(when, text, pasted=None):
    text, missing = expand_pastes(text.rstrip(), pasted or {})
    text = redact(text)
    k = kind(text)
    lines = [f"## {when:%H:%M}" + (f" · {k}" if k else ""), ""]
    if k:
        lines.append(f"`{text}`")
    else:
        lines += ["```text", text.replace("```", "ʼʼʼ"), "```"]
    if missing:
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
        if not prompt.strip() or is_system_event(prompt) or is_git_operation(prompt):
            return
        marker = housekeeping_marker(session_id)
        if is_housekeeping(prompt, os.path.exists(marker)):
            open(marker, 'w').close()
            return
        if os.path.exists(marker):
            os.remove(marker)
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
        for old in glob.glob(os.path.join(OUT, f"*-{short(session_id)}.md")):
            os.remove(old)
        kept, after_housekeeping = [], False
        for e in sorted(items, key=lambda e: e['timestamp']):
            text = e.get('display', '')
            if is_git_operation(text):
                continue
            after_housekeeping = is_housekeeping(text, after_housekeeping)
            if not after_housekeeping:
                kept.append(e)
        items = kept
        if not items:
            continue
        start = datetime.datetime.fromtimestamp(items[0]['timestamp'] / 1000)
        with open(os.path.join(OUT, f"{start:%Y-%m-%d}-{short(session_id)}.md"), 'w', encoding='utf-8') as f:
            f.write(header(start, session_id))
            for e in items:
                when = datetime.datetime.fromtimestamp(e['timestamp'] / 1000)
                pasted = {str(p.get('id', key)): p.get('content', '') for key, p in (e.get('pastedContents') or {}).items()}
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
