"""Thin, zero-dependency Python client wrapping `kala-mcp` over stdio JSON-RPC.

Supports:
- Peer file/memory stores (`store_path="./db"` or `store_path=None` for `:memory`)
- Remote transactor client mode (`host="127.0.0.1", port=4334, token=...`)
- Launch via Clojure CLI (`clojure -M:mcp`), standalone jar (`jar=...`),
  Docker (`docker_image=...`), or a custom `cmd=[...]`
"""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass
import json
import math
import os
from pathlib import Path
import re
import subprocess
import tempfile
import threading
from typing import Any, Iterable, Sequence

__version__ = "0.6.0"

_KEYWORD_RE = re.compile(
    r"^[A-Za-z0-9*+!_?'<>=$&%.-]+(?:/[A-Za-z0-9*+!_?'<>=$&%.-]+)?$"
)
_EDN_UNESCAPE_RE = re.compile(r"\\(.)")
_EDN_UNESCAPE_MAP = {
    "n": "\n",
    "r": "\r",
    "t": "\t",
    "b": "\b",
    "f": "\f",
    '"': '"',
    "\\": "\\",
}
_STDERR_BUFFER_LIMIT = 65536


@dataclass(frozen=True)
class Keyword:
    """Represents an EDN keyword such as `:proj/runbook` or `:db/add`."""

    name: str

    def __post_init__(self) -> None:
        if not isinstance(self.name, str):
            raise ValueError(f"Invalid EDN keyword: {self.name!r}")
        cleaned = self.name[1:] if self.name.startswith(":") else self.name
        if not cleaned or not _KEYWORD_RE.match(cleaned):
            raise ValueError(f"Invalid EDN keyword: {self.name!r}")
        object.__setattr__(self, "name", cleaned)

    def __str__(self) -> str:
        return f":{self.name}"


def kw(name: str) -> Keyword:
    """Shorthand helper to build an EDN keyword."""
    return Keyword(name)


def _escape_edn_str(s: str) -> str:
    return (
        '"'
        + s.replace("\\", "\\\\")
        .replace('"', '\\"')
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
        + '"'
    )


def edn_encode(value: Any) -> str:
    """Encode common Python values into safe EDN syntax.

    Note: Strings starting with `:` are encoded as *strings* (not keywords) so
    user data like `":not-a-keyword"` can never inject syntax. Use `kw(":a/b")`
    or `Keyword("a/b")` when you mean an EDN keyword.
    """
    if isinstance(value, Keyword):
        return str(value)
    if value is None:
        return "nil"
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, float):
        if math.isnan(value):
            return "##NaN"
        if math.isinf(value):
            return "##Inf" if value > 0 else "##-Inf"
        return repr(value)
    if isinstance(value, int):
        return repr(value)
    if isinstance(value, str):
        return _escape_edn_str(value)
    if isinstance(value, (list, tuple)):
        return "[" + " ".join(edn_encode(v) for v in value) + "]"
    if isinstance(value, (set, frozenset)):
        return "#{" + " ".join(edn_encode(v) for v in value) + "}"
    if isinstance(value, dict):
        pairs = " ".join(f"{edn_encode(k)} {edn_encode(v)}" for k, v in value.items())
        return "{" + pairs + "}"
    raise TypeError(f"Unsupported value for EDN encoding: {type(value).__name__}")


def _is_int_eid(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _ident_or_eid(entity: int | str | Keyword) -> int | Keyword:
    if _is_int_eid(entity) or isinstance(entity, Keyword):
        return entity  # type: ignore[return-value]
    if isinstance(entity, str) and entity.startswith(":"):
        return Keyword(entity)
    raise ValueError(
        f"entity must be an int eid, Keyword, or ':ns/name' string, got {entity!r}"
    )


def _unescape_edn_string(raw: str) -> str:
    return _EDN_UNESCAPE_RE.sub(
        lambda m: _EDN_UNESCAPE_MAP.get(m.group(1), m.group(1)), raw
    )


def _skip_edn_ws(text: str, i: int) -> int:
    n = len(text)
    while i < n:
        ch = text[i]
        if ch.isspace() or ch == ",":
            i += 1
        elif ch == ";":
            nl = text.find("\n", i)
            i = n if nl == -1 else nl + 1
        else:
            break
    return i


def _read_edn_form(text: str, i: int) -> tuple[Any, int]:
    """Read one EDN form starting at index `i`, returning `(value, next_index)`."""
    n = len(text)
    i = _skip_edn_ws(text, i)
    if i >= n:
        return None, i
    ch = text[i]
    if ch == '"':
        j = i + 1
        while j < n:
            c = text[j]
            if c == "\\":
                j += 2
            elif c == '"':
                return _unescape_edn_string(text[i + 1 : j]), j + 1
            else:
                j += 1
        return _unescape_edn_string(text[i + 1 :]), n
    if ch == "#" and i + 1 < n and text[i + 1] == "{":
        start = i
        i += 2
        while i < n:
            i = _skip_edn_ws(text, i)
            if i < n and text[i] == "}":
                return text[start : i + 1], i + 1
            _, i = _read_edn_form(text, i)
        return text[start:n], n
    if ch == "#" and i + 1 < n and text[i + 1] != "#":
        start = i
        j = i + 1
        while j < n and not (text[j].isspace() or text[j] in ',[]{}()"'):
            j += 1
        _, end = _read_edn_form(text, j)
        return text[start:end], end
    if ch in "[({":
        close = {"[": "]", "(": ")", "{": "}"}[ch]
        start = i
        i += 1
        while i < n:
            i = _skip_edn_ws(text, i)
            if i < n and text[i] == close:
                return text[start : i + 1], i + 1
            _, i = _read_edn_form(text, i)
        return text[start:n], n
    j = i
    while j < n and not (text[j].isspace() or text[j] in ',[]{}()";'):
        j += 1
    return text[i:j], j


def _parse_top_level_edn_map(text: str) -> dict[str, Any]:
    """Parse top-level key/value pairs from an EDN map without regex leakage."""
    i = _skip_edn_ws(text, 0)
    n = len(text)
    if i >= n or text[i] != "{":
        return {}
    i += 1
    out: dict[str, Any] = {}
    while i < n:
        i = _skip_edn_ws(text, i)
        if i >= n or text[i] == "}":
            break
        k, i = _read_edn_form(text, i)
        i = _skip_edn_ws(text, i)
        if i >= n or text[i] == "}":
            break
        v, i = _read_edn_form(text, i)
        if isinstance(k, str):
            out[k] = v
    return out


def _extract_keyword_field(edn_text: str, field: str) -> str | None:
    val = _parse_top_level_edn_map(edn_text).get(f":{field}")
    if isinstance(val, str) and val.startswith(":"):
        return val
    return None


def _extract_string_or_value(edn_text: str, field: str) -> str | None:
    val = _parse_top_level_edn_map(edn_text).get(f":{field}")
    return str(val) if val is not None else None


def extract_t(edn_text: str) -> int | None:
    """Extract top-level `:t <int>` from a `record` response string."""
    val = _parse_top_level_edn_map(edn_text).get(":t")
    if isinstance(val, str) and re.fullmatch(r"-?\d+", val):
        return int(val)
    return None


class KalaError(RuntimeError):
    """Raised when `kala-mcp` returns a tool error (`isError=true`)."""

    def __init__(self, raw: str, kind: str | None = None, message: str | None = None):
        self.raw = raw
        self.kind = kind or _extract_keyword_field(raw, "kala/error")
        self.message = message or _extract_string_or_value(raw, "message") or raw
        super().__init__(f"{self.kind}: {self.message}" if self.kind else self.message)


class CasFailedError(KalaError):
    """Raised when a `:db.fn/cas` guard detects a concurrent/stale update."""

    def __init__(self, raw: str):
        super().__init__(raw, kind=":transact/cas-failed")
        self.old = _extract_string_or_value(raw, "old")
        self.new = _extract_string_or_value(raw, "new")
        self.actual = _extract_string_or_value(raw, "actual")


def _raise_tool_error(raw: str) -> None:
    kind = _extract_keyword_field(raw, "kala/error")
    if kind == ":transact/cas-failed":
        raise CasFailedError(raw)
    raise KalaError(raw, kind=kind)


class KalaMemory:
    """Context-managed stdio client for `kala-mcp`."""

    def __init__(
        self,
        *,
        store_path: str | os.PathLike[str] | None = None,
        session: str = "python",
        host: str | None = None,
        port: int = 4334,
        token: str | None = None,
        jar: str | os.PathLike[str] | None = None,
        docker_image: str | None = None,
        cmd: Sequence[str] | None = None,
        cwd: str | os.PathLike[str] | None = None,
    ) -> None:
        self.session = session
        self._lock = threading.Lock()
        self._id = 0
        self._tmpdir: tempfile.TemporaryDirectory[str] | None = None
        self._cfg_path: str | None = None
        self._proc: subprocess.Popen[str] | None = None
        self._stderr_lock = threading.Lock()
        self._stderr_chunks: deque[str] = deque()
        self._stderr_size = 0
        self._stderr_thread: threading.Thread | None = None

        conn_map: dict[Keyword, Any]
        if host is not None:
            conn_map = {kw("host"): host, kw("port"): int(port)}
            if token:
                conn_map[kw("token")] = token
        elif store_path is not None:
            abs_store = str(Path(store_path).resolve())
            conn_map = {kw("storage"): kw("file"), kw("path"): abs_store}
        else:
            conn_map = {kw("storage"): kw("memory")}

        try:
            self._tmpdir = tempfile.TemporaryDirectory(prefix="kala-py-")
            self._cfg_path = os.path.join(self._tmpdir.name, "mcp.edn")

            if docker_image:
                container_conn = dict(conn_map)
                args = ["docker", "run", "-i", "--rm", "-v", f"{self._cfg_path}:/data/mcp.edn:ro"]
                if host is None and store_path is not None:
                    host_store = Path(store_path).resolve()
                    host_store.mkdir(parents=True, exist_ok=True)
                    args.extend(["-v", f"{host_store}:/data/store"])
                    container_conn[kw("path")] = "/data/store"
                Path(self._cfg_path).write_text(
                    edn_encode({kw("conn"): container_conn, kw("session"): session}) + "\n",
                    encoding="utf-8",
                )
                launch = [*args, docker_image]
            else:
                Path(self._cfg_path).write_text(
                    edn_encode({kw("conn"): conn_map, kw("session"): session}) + "\n",
                    encoding="utf-8",
                )
                if cmd is not None:
                    launch = list(cmd)
                elif jar is not None:
                    launch = ["java", "-jar", str(Path(jar).resolve()), self._cfg_path]
                else:
                    launch = ["clojure", "-M:mcp", self._cfg_path]

            self._proc = subprocess.Popen(
                launch,
                cwd=str(cwd) if cwd is not None else None,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                bufsize=1,
            )
            self._stderr_thread = threading.Thread(
                target=self._drain_stderr,
                args=(self._proc.stderr,),
                daemon=True,
            )
            self._stderr_thread.start()
            self._rpc(
                "initialize",
                {
                    "protocolVersion": "2025-06-18",
                    "capabilities": {},
                    "clientInfo": {"name": "kala-memory-py", "version": __version__},
                },
            )
            self._notify("notifications/initialized")
        except BaseException:
            self.close()
            raise

    def _drain_stderr(self, stream: Any) -> None:
        if stream is None:
            return
        try:
            while True:
                chunk = stream.readline()
                if not chunk:
                    break
                with self._stderr_lock:
                    self._stderr_chunks.append(chunk)
                    self._stderr_size += len(chunk)
                    while self._stderr_size > _STDERR_BUFFER_LIMIT and len(self._stderr_chunks) > 1:
                        dropped = self._stderr_chunks.popleft()
                        self._stderr_size -= len(dropped)
        except Exception:
            pass

    def _recent_stderr(self) -> str:
        with self._stderr_lock:
            return "".join(self._stderr_chunks).strip()

    def __enter__(self) -> "KalaMemory":
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close()

    def _notify(self, method: str, params: dict[str, Any] | None = None) -> None:
        msg: dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            msg["params"] = params
        with self._lock:
            assert self._proc.stdin is not None
            self._proc.stdin.write(json.dumps(msg) + "\n")
            self._proc.stdin.flush()

    def _rpc(self, method: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
        with self._lock:
            self._id += 1
            req_id = self._id
            msg: dict[str, Any] = {"jsonrpc": "2.0", "id": req_id, "method": method}
            if params is not None:
                msg["params"] = params
            assert self._proc is not None and self._proc.stdin is not None and self._proc.stdout is not None
            self._proc.stdin.write(json.dumps(msg) + "\n")
            self._proc.stdin.flush()
            line = self._proc.stdout.readline()
            if not line:
                if self._stderr_thread is not None:
                    self._stderr_thread.join(timeout=1)
                err = self._recent_stderr()
                raise KalaError(f"kala-mcp exited unexpectedly: {err}", kind=":mcp/eof")
            reply = json.loads(line)
            if "error" in reply:
                e = reply["error"]
                raise KalaError(json.dumps(e), kind=":mcp/rpc-error", message=e.get("message"))
            return reply

    def _call_tool(self, name: str, arguments: dict[str, Any]) -> str:
        clean = {k: v for k, v in arguments.items() if v is not None}
        reply = self._rpc("tools/call", {"name": name, "arguments": clean})
        result = reply.get("result", {})
        text = "".join(item.get("text", "") for item in result.get("content", []))
        if result.get("isError"):
            _raise_tool_error(text)
        return text

    # ---- High-level memory API --------------------------------------------

    def record(self, ops: str | Sequence[Sequence[Any]]) -> str:
        """Write one turn (one transaction) attributed to this session.

        `ops` may be either a raw EDN string (e.g. `'[[:db/add ...]]'`) or a
        Python sequence of op lists/tuples encoded via `edn_encode`.
        """
        tx_data = ops if isinstance(ops, str) else edn_encode(list(ops))
        return self._call_tool("record", {"tx-data": tx_data})

    def define_attr(
        self,
        ident: str | Keyword,
        value_type: str | Keyword = "string",
        cardinality: str | Keyword = "one",
        unique: str | Keyword | None = None,
    ) -> str:
        """Register a schema attribute (idempotent per ADR-0009)."""
        attr_kw = _ident_or_eid(ident)
        vt = value_type if isinstance(value_type, Keyword) else Keyword(
            value_type if value_type.startswith(("db.type/", ":db.type/")) else f"db.type/{value_type}"
        )
        card = cardinality if isinstance(cardinality, Keyword) else Keyword(
            cardinality if cardinality.startswith(("db.cardinality/", ":db.cardinality/")) else f"db.cardinality/{cardinality}"
        )
        temp = f"attr-{attr_kw.name.replace('/', '-')}"
        ops: list[list[Any]] = [
            [kw("db/add"), temp, kw("db/ident"), attr_kw],
            [kw("db/add"), temp, kw("db/valueType"), vt],
            [kw("db/add"), temp, kw("db/cardinality"), card],
        ]
        if unique is not None:
            uq = unique if isinstance(unique, Keyword) else Keyword(
                unique if unique.startswith(("db.unique/", ":db.unique/")) else f"db.unique/{unique}"
            )
            ops.append([kw("db/add"), temp, kw("db/unique"), uq])
        return self.record(ops)

    def define_ident(self, ident: str | Keyword) -> str:
        """Register a named entity ident (e.g. `:proj/runbook`)."""
        ident_kw = _ident_or_eid(ident)
        temp = f"ident-{ident_kw.name.replace('/', '-')}"
        return self.record([[kw("db/add"), temp, kw("db/ident"), ident_kw]])

    def add(self, entity: int | str | Keyword, attr: str | Keyword, value: Any) -> str:
        """Assert `[entity attr value]` in one turn."""
        return self.record([[kw("db/add"), _ident_or_eid(entity), _ident_or_eid(attr), value]])

    def retract(self, entity: int | str | Keyword, attr: str | Keyword, value: Any) -> str:
        """Retract `[entity attr value]` in one turn."""
        return self.record([[kw("db/retract"), _ident_or_eid(entity), _ident_or_eid(attr), value]])

    def cas(
        self,
        entity: int | str | Keyword,
        attr: str | Keyword,
        old: Any,
        new: Any,
    ) -> str:
        """Compare-and-swap `[entity attr old -> new]`.

        Raises `CasFailedError` (with `.actual`) when live value != `old`.
        """
        return self.record([[kw("db.fn/cas"), _ident_or_eid(entity), _ident_or_eid(attr), old, new]])

    def context(
        self,
        *,
        as_of: int | None = None,
        cap: int | None = None,
        corrections: bool | None = None,
        with_t: bool | None = None,
        min_t: int | None = None,
    ) -> str:
        """Return the capped, correction-annotated belief-state EDN document."""
        return self._call_tool(
            "context",
            {
                "as-of": as_of,
                "cap": cap,
                "corrections": corrections,
                "with-t": with_t,
                "min-t": min_t,
            },
        )

    def recall(
        self,
        query: str,
        *,
        args: Sequence[Any] | str | None = None,
        as_of: int | None = None,
        limit: int | None = None,
    ) -> str:
        """Run a Datalog query over memory (joins included)."""
        enc_args: str | None = None
        if args is not None:
            enc_args = args if isinstance(args, str) else edn_encode(list(args))
        return self._call_tool(
            "recall",
            {"query": query, "args": enc_args, "as-of": as_of, "limit": limit},
        )

    def read(
        self,
        entity: int | str | Keyword,
        *,
        pattern: str | None = None,
        as_of: int | None = None,
    ) -> str:
        """Pull one entity (current or `as_of=t`)."""
        ent: int | str = entity if _is_int_eid(entity) else str(_ident_or_eid(entity))
        return self._call_tool(
            "read",
            {"entity": ent, "pattern": pattern, "as-of": as_of},
        )

    def history(
        self,
        *,
        scope: str | Keyword = ":entity",
        entity: int | str | Keyword | None = None,
        session_id: str | None = None,
        attrs: Iterable[str | Keyword] | str | None = None,
        from_t: int | None = None,
        to_t: int | None = None,
        as_of: int | None = None,
        limit: int | None = None,
    ) -> str:
        """Return assertion/retraction provenance trail for an entity or session."""
        scope_str = str(scope) if isinstance(scope, Keyword) else scope
        ent_arg: int | str | None = None
        if entity is not None:
            ent_arg = entity if _is_int_eid(entity) else str(_ident_or_eid(entity))
        attrs_arg: str | None = None
        if attrs is not None:
            attrs_arg = (
                attrs
                if isinstance(attrs, str)
                else edn_encode([_ident_or_eid(a) for a in attrs])
            )
        return self._call_tool(
            "history",
            {
                "scope": scope_str,
                "entity": ent_arg,
                "session-id": session_id,
                "attrs": attrs_arg,
                "from-t": from_t,
                "to-t": to_t,
                "as-of": as_of,
                "limit": limit,
            },
        )

    def turns(
        self,
        *,
        session_id: str | None = None,
        as_of: int | None = None,
        limit: int | None = None,
    ) -> str:
        """Return `[t ordinal txInstant]` triples for a session."""
        return self._call_tool(
            "turns",
            {"session-id": session_id, "as-of": as_of, "limit": limit},
        )

    def close(self) -> None:
        """Shut down the `kala-mcp` subprocess and remove temporary config."""
        proc = getattr(self, "_proc", None)
        if proc is not None:
            try:
                if proc.stdin and not proc.stdin.closed:
                    proc.stdin.close()
                proc.wait(timeout=5)
            except BaseException:
                try:
                    proc.kill()
                except Exception:
                    pass
                try:
                    proc.wait(timeout=5)
                except Exception:
                    pass
            finally:
                for stream in (proc.stdin, proc.stdout, proc.stderr):
                    if stream and not stream.closed:
                        try:
                            stream.close()
                        except Exception:
                            pass
                if self._stderr_thread is not None:
                    self._stderr_thread.join(timeout=1)
                    self._stderr_thread = None
                self._proc = None
        tmpdir = getattr(self, "_tmpdir", None)
        if tmpdir is not None:
            try:
                tmpdir.cleanup()
            except Exception:
                pass
            self._tmpdir = None
