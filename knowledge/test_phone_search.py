"""Run with py -3.12 -I -B LindaAI/knowledge/test_phone_search.py. No model needed."""
from array import array
from pathlib import Path
import runpy
import tempfile
import unittest

api = runpy.run_path(str(Path(__file__).with_name("phone_search.py")))
chunks, rank, vectors = (api[name] for name in ("chunks", "rank", "vectors"))


def vec(i):
    values = array("f", [0.0]) * 1024
    values[i] = 1.0
    return values.tobytes()


class SearchTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()
        for name in api["SOURCES"]:
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("", encoding="utf-8")
        (self.root / "private.log").write_text("privateMarker", encoding="utf-8")
        self.phone = self.root / "PHONE.md"
        self.phone.write_text("# Телефон\nЁмкость Handy 2348\n[Отчёт](private.log)", encoding="utf-8")
        (self.root / "BACKLOG.md").write_text("## USB-01\nДиктовка", encoding="utf-8")

    def test_keywords_and_links(self):
        docs = list(chunks(self.root))
        for word in ("емкость", "ХЭНДИ", "Хенди", "2348"):
            self.assertEqual(rank(word, docs, {})[0][1][:2], ("PHONE.md", 2))
        self.assertEqual(rank("USB-01", docs, {})[0][1][0], "BACKLOG.md")
        self.assertFalse(rank("privateMarker", docs, {}))

    def test_semantic_without_shared_word(self):
        docs = list(chunks(self.root))
        cache = {d[-1]: vec(int(d[0] == "BACKLOG.md")) for d in docs}
        self.assertEqual(rank("фраза", docs, cache, vec(1))[0][1][0], "BACKLOG.md")

    def test_incremental_rebuild_and_failure(self):
        db = self.root / "test.sqlite3"
        old = list(chunks(self.root))
        before = vectors(db, old, lambda texts: [vec(0) for _ in texts], update=True)
        self.phone.write_text("# Телефон\nИзменение", encoding="utf-8")
        new = list(chunks(self.root))
        self.assertEqual(before, vectors(db, new, None))
        with self.assertRaises(RuntimeError):
            vectors(db, new, lambda _: self.fail_encoding(), update=True)
        self.assertEqual(before, vectors(db, new, None))
        calls = []
        def encode(texts):
            calls.extend(texts)
            return [vec(1) for _ in texts]
        after = vectors(db, new, encode, update=True)
        self.assertEqual(["passage: Телефон\nИзменение"], calls)
        self.assertEqual(set(after), {d[-1] for d in new})
        self.assertEqual(after, vectors(db, new, None, update=True))

    def fail_encoding(self):
        raise RuntimeError("offline")


if __name__ == "__main__":
    unittest.main()
