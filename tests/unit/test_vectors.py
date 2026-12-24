"""Keeps the shared protocol test vectors from drifting from the Python implementation."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

from tests.vectors.generate import FIXTURES, VECTORS_PATH, build_vectors, render


def test_committed_vectors_match_fresh_generation() -> None:
    committed = VECTORS_PATH.read_text()
    assert committed == render(), "run: uv run python tests/vectors/generate.py"
    assert json.loads(committed) == json.loads(json.dumps(build_vectors(), sort_keys=True))


def test_fixture_decode_vectors_match_fixture_bytes() -> None:
    data: dict[str, Any] = json.loads(VECTORS_PATH.read_text())
    fixtures = [v for v in data["decode"] if v["source"] == "fixture"]
    assert {v["name"] for v in fixtures} == {p.stem for p in Path(FIXTURES).glob("*.bin")}
    assert len(fixtures) == 7
    for v in fixtures:
        assert v["hex"] == (FIXTURES / f"{v['name']}.bin").read_bytes().hex()
