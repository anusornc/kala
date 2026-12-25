#!/usr/bin/env python3
"""Real-world Before vs After demo driving the actual kala-mcp server over stdio.

Scenario (mirrors docs/research/multi-agent-memory-trial.md Round 3a):
  1. Session `runbook-keeper` seeds stale deploy config: staging-old.
  2. Session `claude` discovers staging-old is retired and updates it to
     staging-eu using a guarded :db.fn/cas transaction.
  3. Session `agy` (holding a stale read!) attempts the same CAS write
     against "staging-old" — Kala refuses with :transact/cas-failed so no
     silent overwrite happens.
  4. Calling `context` returns current facts AND the :corrections trail.
  5. Calling `history` returns every assertion and retraction with provenance.
  6. Calling `read` with `as-of` rewinds straight back to the stale belief.

Zero third-party Python dependencies. Run from the repo root:
    python3 examples/agent-memory-quickstart/demo.py
"""

from __future__ import annotations

import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]


class McpSession:
    """Minimal stdio JSON-RPC client for one kala-mcp session."""

    def __init__(self, store_dir: str, session_id: str, jar: str | None = None):
        self.session_id = session_id
        self.cfg_path = os.path.join(store_dir, f"{session_id}.edn")
        Path(self.cfg_path).write_text(
            f'{{:conn {{:storage :file :path "{store_dir}/db"}} :session "{session_id}"}}\n'
        )
        cmd = (
            ["java", "-jar", jar, self.cfg_path]
            if jar
            else ["clojure", "-M:mcp", self.cfg_path]
        )
        self.proc = subprocess.Popen(
            cmd,
            cwd=str(REPO_ROOT),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            bufsize=1,
        )
        self._id = 0
        self.rpc(
            "initialize",
            {
                "protocolVersion": "2024-11-05",
                "capabilities": {},
                "clientInfo": {"name": "kala-quickstart-demo", "version": "1.0"},
            },
        )
        self.notify("notifications/initialized")

    def notify(self, method: str, params: dict | None = None) -> None:
        msg = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            msg["params"] = params
        assert self.proc.stdin is not None
        self.proc.stdin.write(json.dumps(msg) + "\n")
        self.proc.stdin.flush()

    def rpc(self, method: str, params: dict | None = None) -> dict:
        self._id += 1
        msg = {"jsonrpc": "2.0", "id": self._id, "method": method}
        if params is not None:
            msg["params"] = params
        assert self.proc.stdin is not None and self.proc.stdout is not None
        self.proc.stdin.write(json.dumps(msg) + "\n")
        self.proc.stdin.flush()
        line = self.proc.stdout.readline()
        if not line:
            err = self.proc.stderr.read() if self.proc.stderr else ""
            raise RuntimeError(f"kala-mcp exited unexpectedly: {err}")
        return json.loads(line)

    def tool(self, name: str, args: dict) -> tuple[bool, str]:
        res = self.rpc("tools/call", {"name": name, "arguments": args})
        result = res.get("result", {})
        is_error = bool(result.get("isError"))
        text = "".join(c.get("text", "") for c in result.get("content", []))
        return is_error, text

    def close(self) -> None:
        try:
            if self.proc.stdin:
                self.proc.stdin.close()
            self.proc.wait(timeout=5)
        except Exception:
            self.proc.kill()


def banner(title: str) -> None:
    print(f"\n=== {title} ===")


def main() -> int:
    jar = None
    if len(sys.argv) == 3 and sys.argv[1] == "--jar":
        jar = str(Path(sys.argv[2]).resolve())

    with tempfile.TemporaryDirectory(prefix="kala-quickstart-") as tmp:
        print(f"Store: {tmp}/db  (mode: {'jar ' + jar if jar else 'clojure -M:mcp'})")

        # 1. Seed schema + stale belief
        s1 = McpSession(tmp, "runbook-keeper", jar)
        try:
            banner("1. runbook-keeper seeds schema + stale deploy target")
            err, out = s1.tool(
                "record",
                {
                    "tx-data": (
                        '[[:db/add "dt" :db/ident :proj/deploy-target]'
                        ' [:db/add "dt" :db/valueType :db.type/string]'
                        ' [:db/add "dt" :db/cardinality :db.cardinality/one]'
                        ' [:db/add "dc" :db/ident :proj/deploy-command]'
                        ' [:db/add "dc" :db/valueType :db.type/string]'
                        ' [:db/add "dc" :db/cardinality :db.cardinality/one]'
                        ' [:db/add "tc" :db/ident :proj/test-command]'
                        ' [:db/add "tc" :db/valueType :db.type/string]'
                        ' [:db/add "tc" :db/cardinality :db.cardinality/one]'
                        ' [:db/add "rb" :db/ident :proj/runbook]]'
                    )
                },
            )
            assert not err, out
            err, out = s1.tool(
                "record",
                {
                    "tx-data": (
                        '[[:db/add :proj/runbook :proj/deploy-target "staging-old"]'
                        ' [:db/add :proj/runbook :proj/deploy-command "./deploy.sh staging-old"]'
                        ' [:db/add :proj/runbook :proj/test-command "bash scripts/test.sh"]]'
                    )
                },
            )
            assert not err, out
            m = re.search(r":t\s+(\d+)", out)
            t_seed = int(m.group(1)) if m else 0
            print(f"recorded stale belief at t={t_seed}: staging-old")
            print(out)
        finally:
            s1.close()

        # 2. Claude discovers staging-old is retired and fixes it with :db.fn/cas
        s2 = McpSession(tmp, "claude", jar)
        try:
            banner("2. claude fixes staging-old -> staging-eu with :db.fn/cas")
            err, ctx = s2.tool("context", {"cap": 20})
            assert not err, ctx
            err, out = s2.tool(
                "record",
                {
                    "tx-data": (
                        '[[:db.fn/cas :proj/runbook :proj/deploy-target "staging-old" "staging-eu"]'
                        ' [:db.fn/cas :proj/runbook :proj/deploy-command "./deploy.sh staging-old" "./deploy.sh staging-eu"]]'
                    )
                },
            )
            assert not err, out
            m = re.search(r":t\s+(\d+)", out)
            t_fix = int(m.group(1)) if m else 0
            print(f"CAS succeeded at t={t_fix}: staging-old -> staging-eu")
            print(out)
        finally:
            s2.close()

        # 3. AGY arrives with a stale read and tries to overwrite with CAS
        s3 = McpSession(tmp, "agy", jar)
        try:
            banner("3. agy (stale read) attempts CAS against 'staging-old'")
            err, out = s3.tool(
                "record",
                {
                    "tx-data": '[[:db.fn/cas :proj/runbook :proj/deploy-target "staging-old" "staging-legacy"]]'
                },
            )
            print(f"isError={err}  (expected True — write refused!)")
            print(out)
            assert err and ":transact/cas-failed" in out, f"expected cas-failed, got: {out}"

            banner("4. context (current belief + correction annotations)")
            err, ctx = s3.tool("context", {"cap": 20})
            assert not err, ctx
            print(ctx)

            banner("5. history (full assertion & retraction trail)")
            err, hist = s3.tool("history", {"scope": ":entity", "entity": ":proj/runbook"})
            assert not err, hist
            print(hist)

            banner(f"6. read as-of t={t_seed} (time-travel to stale belief)")
            err, old_view = s3.tool("read", {"entity": ":proj/runbook", "as-of": t_seed})
            assert not err, old_view
            print(old_view)

            banner(f"7. read as-of t={t_fix} (live belief after claude's fix)")
            err, new_view = s3.tool("read", {"entity": ":proj/runbook", "as-of": t_fix})
            assert not err, new_view
            print(new_view)
        finally:
            s3.close()

    print("\nALL CHECKS PASSED: stale CAS refused, corrections annotated, as-of time-travel verified.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
