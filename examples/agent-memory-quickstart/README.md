# Kala MCP Quickstart — Real-World Agent Memory Demo

This folder gives you a **copy-pasteable, zero-LLM, time-traveling memory** setup for **Claude Code**, **Claude Desktop**, **Cursor**, and **Docker** — plus a runnable **Before vs After** script (`demo.py`) that drives the real `kala-mcp` server over stdio.

## 1. Run the Live Demo (60 seconds)

Requires Clojure CLI (`clojure`) and Python 3 (stdlib only, zero pip packages):

```bash
python3 examples/agent-memory-quickstart/demo.py
```

Or run it against the standalone jar (`v0.6.1`):

```bash
python3 examples/agent-memory-quickstart/demo.py --jar /path/to/kala-mcp-0.6.1-standalone.jar
```

### What it proves (against a real persisted file store)
1. Session `runbook-keeper` seeds stale deploy config: `"staging-old"` (`t=5`).
2. Session `claude` fixes it to `"staging-eu"` with a guarded **`:db.fn/cas`** transaction (`t=7`).
3. Session `agy` (holding a stale read) attempts `[:db.fn/cas ... "staging-old" "staging-legacy"]` — Kala refuses with **`:transact/cas-failed`** (`:actual "staging-eu"`), preventing a silent overwrite.
4. `context` returns current facts **and** the `:corrections` trail.
5. `history` returns every assertion and retraction (`:added true` / `false`).
6. `read` with `as-of` rewinds straight back to `"staging-old"` (`t=5`) or `"staging-eu"` (`t=7`).

See [`sample-output.txt`](sample-output.txt) for exact captured output from running `demo.py` on this repo.

## 2. Wire Kala into Your Coding Agent

Edit `mcp.edn` if you want a custom store path or session name:

```edn
{:conn {:storage :file :path "./kala-store"}
 :session "dev"}
```

Ready-made configs live in [`configs/`](configs/):

| Client | Config file | Target location |
|---|---|---|
| **Claude Code** | [`configs/claude-code.mcp.json`](configs/claude-code.mcp.json) | `<your-repo>/.mcp.json` |
| **Claude Desktop** | [`configs/claude-desktop.json`](configs/claude-desktop.json) | `claude_desktop_config.json` |
| **Cursor** | [`configs/cursor-mcp.json`](configs/cursor-mcp.json) | `<your-repo>/.cursor/mcp.json` |
| **Docker (stdio)** | [`configs/docker-mcp.json`](configs/docker-mcp.json) | Any MCP client |

> **Building the standalone jar / Docker image (`0.6.1`):**
> - Download `kala-mcp-0.6.1-standalone.jar` from [GitHub Releases](https://github.com/anusornc/kala/releases/tag/v0.6.1) (library jar on [Clojars](https://clojars.org/io.github.anusornc/kala-mcp)), or build a local standalone uberjar & container:
>   ```bash
>   RELEASE_VERSION=0.6.1 clojure -T:build mcp-uberjar
>   docker build --build-arg JAR_FILE=target/kala-mcp-0.6.1-standalone.jar -t kala-mcp:0.6.1 -f docker/Dockerfile .
>   ```
> - Note: the published GHCR container tag currently sits at `ghcr.io/anusornc/kala-mcp:0.5.0`; use the local build above (or the `0.6.1` release standalone jar) for `v0.6.1` fixes and features.

## 3. Sharing One Memory Across Multiple Agents

Peer mode (`{:storage :file :path ...}`) is single-writer. When **Claude Code, Cursor, Grok, or multiple subagents** share the same store concurrently, start **one transactor** and point each agent's `mcp.edn` at it in client mode:

```edn
{:conn {:host "127.0.0.1" :port 4334}
 :session "claude"}
```

See the full four-agent trial write-up in [`docs/research/multi-agent-memory-trial.md`](../../docs/research/multi-agent-memory-trial.md) and the interactive Case Study at [https://anusornc.github.io/kala/case-study.html](https://anusornc.github.io/kala/case-study.html).
