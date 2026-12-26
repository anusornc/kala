# `kala-memory` — Python Client (Zero Dependencies)

A thin, stdlib-only Python wrapper around `kala-mcp` over stdio JSON-RPC.
No EDN hand-typing, no LLM API keys, no external pip packages.

## Install

From the Kala repo root (Python 3.10+):

```bash
pip install ./clients/python
```

You also need one way to launch `kala-mcp`:
- **Clojure CLI** (default): `clojure -M:mcp`
- **Standalone jar** (`v0.6.0` from [GitHub Releases](https://github.com/anusornc/kala/releases/tag/v0.6.0)): pass `jar="/path/to/kala-mcp-0.6.0-standalone.jar"`
- **Docker**: pass `docker_image="kala-mcp:0.6.0"` (after building from `docker/Dockerfile`)

## Quickstart

```python
from kala_memory import CasFailedError, KalaMemory, kw

with KalaMemory(store_path="./kala-store", session="claude") as mem:
    mem.define_attr(":proj/deploy-target", "string", "one")
    mem.define_ident(":proj/runbook")
    mem.add(":proj/runbook", ":proj/deploy-target", "staging-old")

    # Guarded compare-and-swap update
    mem.cas(":proj/runbook", ":proj/deploy-target", "staging-old", "staging-eu")

    # Concurrent stale write is rejected loudly
    try:
        mem.cas(":proj/runbook", ":proj/deploy-target", "staging-old", "staging-legacy")
    except CasFailedError as err:
        print(f"Blocked stale write; live value is {err.actual!r}")

    # Belief state + corrections + history + Datalog recall
    print(mem.context(cap=20))
    print(mem.history(entity=":proj/runbook"))
    print(mem.read(":proj/runbook", as_of=5))
    print(mem.recall("[:find ?v :where [:proj/runbook :proj/deploy-target ?v]]"))
```

## Multi-Agent Mode (Shared Store)

Start one transactor (`clojure -M:transactor tx.edn`) and point every Python worker at it in client mode:

```python
with KalaMemory(host="127.0.0.1", port=4334, token="secret", session="worker-1") as mem:
    mem.add(":proj/runbook", ":proj/deploy-target", "staging-eu")
```

## Run Tests (Live against `kala-mcp`)

```bash
python3 -m unittest discover -s clients/python/tests -v
```
