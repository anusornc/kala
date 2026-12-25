"""Zero-dependency Python client for Kala's MCP memory server."""

from .client import (
    CasFailedError,
    KalaError,
    KalaMemory,
    Keyword,
    edn_encode,
    kw,
)

__all__ = [
    "CasFailedError",
    "KalaError",
    "KalaMemory",
    "Keyword",
    "edn_encode",
    "kw",
]
__version__ = "0.6.0"
