"""Live integration & unit tests for kala_memory (zero mocks for MCP)."""

from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

CLIENT_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = CLIENT_DIR.parents[1]
sys.path.insert(0, str(CLIENT_DIR))

from kala_memory import CasFailedError, KalaMemory, edn_encode, kw  # noqa: E402
from kala_memory.client import extract_t  # noqa: E402


class EdnEncodeTest(unittest.TestCase):
    def test_escapes_strings_and_separates_keywords(self) -> None:
        self.assertEqual(edn_encode(kw(":proj/runbook")), ":proj/runbook")
        self.assertEqual(edn_encode(":not-a-keyword"), '":not-a-keyword"')
        self.assertEqual(edn_encode('a"b\\c\nd\te'), '"a\\"b\\\\c\\nd\\te"')
        self.assertEqual(edn_encode(True), "true")
        self.assertEqual(edn_encode(False), "false")
        self.assertEqual(edn_encode(None), "nil")
        self.assertEqual(edn_encode([kw("db/add"), 1, kw("p/n"), "x"]), '[:db/add 1 :p/n "x"]')
        self.assertEqual(edn_encode({kw("a"): 1}), "{:a 1}")
        self.assertEqual(edn_encode({1}), "#{1}")


class LiveKalaMemoryTest(unittest.TestCase):
    def test_end_to_end_persistence_cas_and_time_travel(self) -> None:
        with tempfile.TemporaryDirectory(prefix="kala-py-test-") as tmp:
            db_dir = Path(tmp) / "db"

            # Session 1: seed schema + stale deploy target
            with KalaMemory(store_path=db_dir, session="runbook-keeper", cwd=REPO_ROOT) as mem:
                mem.define_attr(":proj/deploy-target", "string", "one")
                mem.define_attr(":proj/deploy-command", "string", "one")
                mem.define_ident(":proj/runbook")
                seed_res = mem.record([
                    [kw("db/add"), kw(":proj/runbook"), kw(":proj/deploy-target"), "staging-old"],
                    [kw("db/add"), kw(":proj/runbook"), kw(":proj/deploy-command"), "./deploy.sh staging-old"],
                ])
                t_seed = extract_t(seed_res)
                self.assertIsNotNone(t_seed)

            # Session 2: CAS fix succeeds
            with KalaMemory(store_path=db_dir, session="claude", cwd=REPO_ROOT) as mem:
                fix_res = mem.cas(":proj/runbook", ":proj/deploy-target", "staging-old", "staging-eu")
                t_fix = extract_t(fix_res)
                self.assertIsNotNone(t_fix)
                assert t_seed is not None and t_fix is not None
                self.assertGreater(t_fix, t_seed)

            # Session 3: stale CAS raises CasFailedError, time-travel + recall + history work
            with KalaMemory(store_path=db_dir, session="agy", cwd=REPO_ROOT) as mem:
                with self.assertRaises(CasFailedError) as ctx_err:
                    mem.cas(":proj/runbook", ":proj/deploy-target", "staging-old", "staging-legacy")
                self.assertEqual(ctx_err.exception.actual, "staging-eu")
                self.assertEqual(ctx_err.exception.old, "staging-old")

                ctx_doc = mem.context(cap=20, with_t=True)
                self.assertIn("staging-eu", ctx_doc)
                self.assertIn(":corrections", ctx_doc)

                old_view = mem.read(":proj/runbook", as_of=t_seed)
                self.assertIn("staging-old", old_view)
                new_view = mem.read(":proj/runbook", as_of=t_fix)
                self.assertIn("staging-eu", new_view)

                hist = mem.history(entity=":proj/runbook")
                self.assertIn(":added true", hist)
                self.assertIn(":added false", hist)

                turns = mem.turns(session_id="claude")
                self.assertIn(f"[{t_fix} 1", turns)

                recalled = mem.recall(
                    '[:find ?v :where [:proj/runbook :proj/deploy-target ?v]]'
                )
                self.assertIn("staging-eu", recalled)


if __name__ == "__main__":
    unittest.main()
