"""Prometheus metrics in the text exposition format, without a client library.

Two kinds: counters that code bumps as things happen (``METRICS.inc``), and gauges read fresh
at each scrape (see ``app.services.health_metrics``). Labels carry ids and fixed words only:
never a title, a URL or anything a viewer typed.
"""

from __future__ import annotations

import threading
import time
from collections.abc import Iterable
from dataclasses import dataclass

CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8"


@dataclass(frozen=True, slots=True)
class Sample:
    name: str
    value: float
    labels: tuple[tuple[str, str], ...] = ()


@dataclass(frozen=True, slots=True)
class Family:
    name: str
    kind: str  # counter | gauge
    help: str
    samples: tuple[Sample, ...]


def labels(**kw: object) -> tuple[tuple[str, str], ...]:
    return tuple((k, "" if v is None else str(v)) for k, v in sorted(kw.items()))


def _escape(value: str) -> str:
    return value.replace("\\", "\\\\").replace("\n", "\\n").replace('"', '\\"')


def _number(value: float) -> str:
    if value != value:  # NaN
        return "NaN"
    if value in (float("inf"), float("-inf")):
        return "+Inf" if value > 0 else "-Inf"
    return repr(int(value)) if float(value).is_integer() and abs(value) < 2**53 else repr(float(value))


def render(families: Iterable[Family]) -> str:
    lines: list[str] = []
    for f in families:
        lines.append(f"# HELP {f.name} {f.help}")
        lines.append(f"# TYPE {f.name} {f.kind}")
        for s in f.samples:
            tag = ",".join(f'{k}="{_escape(v)}"' for k, v in s.labels)
            lines.append(f"{s.name}{{{tag}}} {_number(s.value)}" if tag else f"{s.name} {_number(s.value)}")
    return "\n".join(lines) + "\n"


class Metrics:
    """Counters bumped from anywhere in the process; thread-safe, since some run in worker threads."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._help: dict[str, str] = {}
        self._counts: dict[str, dict[tuple[tuple[str, str], ...], float]] = {}
        self.started_at = time.time()

    def counter(self, name: str, help: str) -> None:
        """Declare a counter, so it is listed (at 0) before anything has happened."""
        with self._lock:
            self._help.setdefault(name, help)
            self._counts.setdefault(name, {})

    def inc(self, name: str, amount: float = 1.0, **label_values: object) -> None:
        key = labels(**label_values)
        with self._lock:
            series = self._counts.setdefault(name, {})
            series[key] = series.get(key, 0.0) + amount

    def families(self) -> list[Family]:
        with self._lock:
            return [
                Family(
                    name, "counter", self._help.get(name, name), tuple(Sample(name, v, k) for k, v in sorted(s.items()))
                )
                for name, s in sorted(self._counts.items())
            ]

    def reset(self) -> None:
        """For tests."""
        with self._lock:
            for series in self._counts.values():
                series.clear()


METRICS = Metrics()
METRICS.counter(
    "streamhub_stream_open_failures_total",
    "Streams that could not be opened, by source and reason (busy: the source's connection limit; upstream).",
)
