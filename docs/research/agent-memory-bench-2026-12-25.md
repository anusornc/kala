# Agent Memory Benchmark (Group A: Self-Hosted, Zero-LLM) — 2026-12-25

Measured on commit `0c2b852` on idle Linux VM `ethereum-2` (`10.1.161.102`, `Intel(R) Xeon(R) Silver 4214 @ 2.20GHz`, 16 vCPU, 15 GiB RAM) inside Docker (`clojure:temurin-21-tools-deps-bookworm`, `node:22-bookworm-slim`, `python:3.12-slim`).

## Scope & Fairness Note

- **Included (apples-to-apples, zero LLM API key required):**
  - **Kala** (`kala.memory` library + `kala-mcp` over stdio JSON-RPC)
  - **Official MCP Memory** (`@modelcontextprotocol/server-memory` over stdio JSON-RPC, JSONL file)
  - **LangGraph `InMemoryStore`** (Python structured KV, no embeddings) + **SQLite (`WAL + synchronous=FULL`)** durable KV baseline
- **Excluded from raw latency charts (different category):**
  - **Zep / Graphiti**, **mem0**, and **Letta (MemGPT)** run **LLM extraction + embedding calls** per write (hundreds of ms to seconds) and require external graph/vector DBs or an agent server. Comparing a 1–20 ms deterministic structured write against an LLM API call would be misleading.

---

## Results at `n = 200` and `n = 1,000` Facts / Turns

### Exact Recall / Structured Lookup (Kala scales O(log N); JSONL/KV filters scan O(N))

| System | `n = 200` mean / p50 / p95 | `n = 1,000` mean / p50 / p95 | Notes |
|---|---:|---:|---|
| **Kala `memory` (`:file`, Datalog)** | **57.6 / 50.5 / 73.7 µs** | **45.7 / 36.2 / 58.9 µs** | Indexed `AVET` lookup, `as-of` capable |
| **Kala `memory` (`:memory`, Datalog)** | 182.1 / 150.8 / 361.0 µs | **61.8 / 42.0 / 92.3 µs** | Indexed `AVET` lookup (JIT warms by `n=1000`) |
| **Kala `kala-mcp` (`recall`, stdio)** | **690.2 / 569.9 µs / 1.02 ms** | **462.7 / 313.6 / 424.5 µs** | End-to-end JSON-RPC over stdio |
| Official MCP Memory (`search_nodes`, stdio) | 911.0 / 846.2 µs / 1.34 ms | 2.30 / 2.20 / 2.83 ms | Linear scan (**7.0× slower p50 at `n=1000`**) |
| LangGraph `InMemoryStore.search(filter)` | 332.3 / 328.5 / 359.8 µs | 1.95 / 1.59 / 2.51 ms | Linear scan (**38× slower p50 at `n=1000`**) |
| LangGraph `InMemoryStore.get(key)` | **2.6 / 2.5 / 2.7 µs** | **3.8 / 3.6 / 4.5 µs** | Direct dict key lookup (volatile, no query) |
| SQLite `SELECT ... WHERE k = ?` | **9.3 / 8.4 / 9.7 µs** | **6.7 / 6.2 / 6.8 µs** | Primary-key KV lookup (no history/joins) |

### Write / Turn Latency & Durability

| System | `n = 200` mean / p50 / p95 | `n = 1,000` mean / p50 / p95 | Durability & semantics |
|---|---:|---:|---|
| LangGraph `InMemoryStore.put` | **7.1 / 6.1 / 9.6 µs** | **9.7 / 9.0 / 12.8 µs** | Volatile RAM only; overwrites in place |
| **Kala `memory/record` (`:memory`)** | 1.72 / 1.41 / 2.03 ms | 1.87 / 1.59 / 4.01 ms | Immutable tx, schema check, provenance, `as-of` |
| Official MCP Memory (`create_entities`, stdio) | 4.80 / 2.02 / 20.35 ms | 7.99 / 3.65 / 32.92 ms | Rewrites full JSONL file (O(N), no `as-of`/provenance) |
| SQLite (`WAL + FULL` sync, Python) | 10.57 / 7.75 / 32.22 ms | 6.38 / 5.14 / 17.06 ms | Durable flat KV row; overwrites in place |
| **Kala `memory/record` (`:file`)** | 15.27 / 14.16 / 27.54 ms | 25.16 / 20.03 / 57.46 ms | Durable: Java ser + `fsync` file + `fsync` dir |
| **Kala `kala-mcp` (`record`, stdio)** | 21.65 / 18.25 / 46.96 ms | 18.15 / 15.90 / 38.09 ms | End-to-end JSON-RPC + durable `:file` store |

### Context Read & Disk Size (`n = 1,000`)

| System | Context / Full-graph read (p50 / p95) | Disk footprint (`n = 1,000`) | `as-of` old belief after correction |
|---|---:|---:|---|
| **Kala `memory` (`:file`)** | `context(cap=20)`: **9.47 / 11.93 ms** | 1.36 MB (1 file/tx, uncompacted) | **Yes** (`old="value-0"`) |
| **Kala `kala-mcp` (stdio)** | `context(cap=20)`: **13.04 / 22.19 ms** | 1.28 MB (1 file/tx, uncompacted) | **Yes** |
| Official MCP Memory (stdio) | `read_graph`: **6.87 / 8.14 ms** | 81.2 KB (single JSONL) | No |
| SQLite (`WAL + FULL`) | — | 60.0 KB (single DB, overwrites) | No |

---

## Honest Takeaways & Optimization Opportunities

1. **Where Kala wins clearly:** **Indexed recall scaling** (`36–42 µs` direct / `314 µs` MCP stdio at `n=1,000` — **7× faster than Official MCP Memory** and **38× faster than `InMemoryStore.search(filter)`**), plus **whole-graph `as-of` time travel** and **joinable provenance** (neither competitor supports either).
2. **Clear improvement targets for Kala:**
   - `memory/context` (`p50 = 9.5–13.0 ms`, `p99 = 134–522 ms` at `n=1,000`): currently scans more history than needed when `:cap 20` is set — optimizing to bound the scan by cap + caching recent context docs would cut p50 & p99 dramatically.
   - Durable `:file` write latency (`15–20 ms`) and disk size (`1.28 MB` for `n=1,000` uncompacted turns): expected for 1 Java-serialized file + 2 `fsync`s per turn (vs SQLite's `5.1 ms` / `60 KB`).
