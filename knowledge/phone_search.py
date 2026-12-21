"""Offline search in reviewed LindaAI documents. No device or network access."""
from array import array
import argparse
import hashlib
import math
import os
from pathlib import Path
import re
import sqlite3
import sys

ROOT = Path(__file__).resolve().parents[1]
SOURCES = ("PHONE.md", "VOICE-USB.md", "BACKLOG.md", "KNOWLEDGE.md",
           "desktop/kernel/kuroneko/LOCAL-USB.md", "README.md", "desktop/README.md",
           "desktop/kernel/kuroneko/README.md", "PHONE-HISTORY.md")
REV = "0dc5580a448e4284468b8909bae50fa925907bc5"
MODEL = Path.home() / ".cache/huggingface/hub/models--intfloat--multilingual-e5-large/snapshots" / REV
DB = ROOT.parent / ".codex-memory/index.sqlite3"
ALIASES = {"хенди": "handy", "хэнди": "handy", "джарвис": "jarvis", "джарвиса": "jarvis",
           "юсб": "usb", "редми": "redmi", "чатгпт": "chatgpt", "линда": "lindaai"}
STOP = set("что это где для есть как или при почему какой после было уже сейчас чтобы нужно найти лежит".split())


def terms(text):
    words = re.findall(r"[^\W_]+", text.lower().replace("ё", "е"))
    return {ALIASES.get(w, w) for w in words if len(w) > 1 and w not in STOP}


def chunks(root=ROOT):
    # No directory crawl. Never follow links embedded in Markdown.
    for name in SOURCES:
        path = root / name
        if path.resolve(strict=True) != path:
            raise ValueError(f"Недопустимая ссылка {name}")
        title = ""
        fenced = False
        for n, line in enumerate(path.read_text(encoding="utf-8-sig").splitlines(), 1):
            line = line.strip()
            if line.startswith("```"):
                fenced = not fenced
                continue
            if fenced:
                continue
            if line.startswith("#"):
                title = line.lstrip("# ").strip()
                continue
            if line.startswith(("|---", "> [")) or not terms(line):
                continue
            if name == "PHONE-HISTORY.md" and "codex://threads/" not in line:
                continue
            for offset in range(0, len(line), 800):
                part = line[offset:offset+800]
                key = hashlib.sha256(f"{REV}\n{title}\n{part}".encode()).hexdigest()
                yield name, n, title, part, key


def encoder():
    if not (MODEL / "model.safetensors").is_file():
        raise FileNotFoundError(f"Нет локальной модели {MODEL}")
    os.environ.update(HF_HUB_OFFLINE="1", TRANSFORMERS_OFFLINE="1", HF_HUB_DISABLE_TELEMETRY="1",
                      HF_HUB_DISABLE_PROGRESS_BARS="1", TRANSFORMERS_VERBOSITY="error")
    import torch
    torch.set_num_threads(min(6, os.cpu_count() or 1))
    from transformers import AutoModel, AutoTokenizer
    tok = AutoTokenizer.from_pretrained(MODEL, local_files_only=True, trust_remote_code=False)
    model = AutoModel.from_pretrained(MODEL, local_files_only=True, trust_remote_code=False,
                                      use_safetensors=True).eval()

    @torch.inference_mode()
    def encode(texts):
        data = tok(texts, padding=True, truncation=True, max_length=512, return_tensors="pt")
        mask = data.attention_mask.unsqueeze(-1)
        pooled = (model(**data).last_hidden_state * mask).sum(1) / mask.sum(1)
        return [v.tobytes() for v in torch.nn.functional.normalize(pooled, dim=1).float().numpy()]
    return encode


def vectors(path, docs, encode, update=False):
    if not path.exists() and not update:
        return {}
    if path == DB:
        # The trusted project helper creates this private, Git-ignored directory.
        owner = "codex-project-memory-v1:" + hashlib.sha256(ROOT.parent.as_posix().casefold().encode()).hexdigest()
        if (not path.parent.is_dir() or path.parent.resolve() != path.parent or
                not path.is_file() or
                any(p.is_symlink() or p.resolve() != p or not p.is_file() or p.stat().st_nlink != 1
                    for p in path.parent.iterdir()) or
                (path.parent / "owner").read_text(encoding="ascii") != owner or
                (path.parent / ".gitignore").read_text(encoding="ascii").strip() != "*"):
            raise ValueError("Проверьте .codex-memory и профиль проекта")
    path.parent.mkdir(parents=True, exist_ok=True)
    con = sqlite3.connect(path, timeout=15) if update else sqlite3.connect(path.as_uri()+"?mode=ro", uri=True)
    try:
        if update:
            con.execute("CREATE TABLE IF NOT EXISTS passages (digest TEXT PRIMARY KEY, vec BLOB NOT NULL)")
        elif not con.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='passages'").fetchone():
            return {}
        cache = {k: v for k, v in con.execute("SELECT digest,vec FROM passages") if len(v) == 4096}
        if not update:
            return cache
        wanted = {k: f"passage: {title}\n{part}" for _, _, title, part, k in docs}
        missing = sorted(wanted.keys() - cache.keys(), key=lambda k: len(wanted[k]))
        if not missing and len(cache) == len(wanted):
            return cache
        for start in range(0, len(missing), 8):
            keys = missing[start:start+8]
            cache.update(zip(keys, encode([wanted[k] for k in keys]), strict=True))
        with con:
            con.execute("DELETE FROM passages")
            con.executemany("INSERT INTO passages VALUES (?,?)", ((k, cache[k]) for k in wanted))
        return {k: cache[k] for k in wanted}
    finally:
        con.close()


def rank(query, docs, cache, query_vector=None):
    words = terms(query)
    tokens = [terms(title + " " + part) for _, _, title, part, _ in docs]
    weights = {w: math.log((len(docs)+1)/(1+sum(w in row for row in tokens))) + 1 for w in words}
    total = sum(weights.values()) or 1
    q = array("f", query_vector) if query_vector else None
    hits = []
    for doc, row in zip(docs, tokens):
        name, line, title, part, key = doc
        match = sum(weights[w] for w in words & row) / total
        exact = query.casefold() in part.casefold()
        if not match and not exact and q is None:
            continue
        score = match + .4 * exact + .55 * (query.casefold() in title.casefold())
        if q is not None:
            cosine = sum(a*b for a, b in zip(q, array("f", cache[key]), strict=True))
            score = cosine + .075 * score
        if name == "PHONE-HISTORY.md":
            score *= .96
        if name in ("PHONE.md", "VOICE-USB.md", "BACKLOG.md"):
            score *= 1.015
        hits.append((score, doc))
    return sorted(hits, key=lambda hit: -hit[0])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("queries", nargs="*")
    parser.add_argument("--limit", type=int, default=4, choices=range(1, 21), metavar="N")
    parser.add_argument("--semantic", action="store_true")
    parser.add_argument("--build", action="store_true")
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    if not (args.queries or args.check or args.build):
        parser.error("Укажите поисковый запрос, --build или --check")
    docs = list(chunks())
    model = None

    def encode(texts):
        nonlocal model
        if model is None:
            model = encoder()
        return model(texts)

    cache = {}
    if args.check or args.build or args.semantic:
        cache = vectors(DB, docs, encode, update=args.build or args.semantic)
        if args.check or args.build:
            stale = len(set(cache) ^ {d[-1] for d in docs})
            print(f"{DB}\nДокументов {len(SOURCES)}, фрагментов {len(docs)}, векторов {len(cache)}, расхождений {stale}")
            if stale:
                return 1
    for query in args.queries:
        if not query.strip():
            parser.error("Пустой запрос")
        q = encode(["query: " + query])[0] if args.semantic else None
        hits = rank(query, docs, cache, q)
        print(f"\n{query}")
        if not hits:
            print("Совпадений нет. Попробуйте --semantic.")
        for _, (name, n, title, part, _) in hits[:args.limit]:
            print(f"{name}:{n}  {title}\n  {part}")
    return 0


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    try:
        sys.exit(main())
    except (ImportError, OSError, sqlite3.Error, ValueError) as error:
        sys.exit(f"{error}\nПроверьте KNOWLEDGE.md. Поиск слов работает без модели.")
