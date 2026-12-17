"""External tasks contain data only. A verifier cannot be supplied by the dataset."""

import json
from pathlib import Path
from typing import Any


def _data_only(obj: dict[str, Any]) -> dict[str, Any]:
    if "verify_cmd" in obj:
        raise ValueError("Raw verify_cmd is unsupported in external datasets")
    return obj


def read_external_tasks(path: Path) -> list[dict[str, Any]]:
    text = path.read_text(encoding="utf-8")
    if path.suffix == ".jsonl":
        items = [json.loads(line, object_hook=_data_only) for line in text.splitlines() if line.strip()]
    else:
        items = json.loads(text, object_hook=_data_only)
        if isinstance(items, dict):
            items = items.get("tasks")
    if not isinstance(items, list) or not all(isinstance(item, dict) for item in items):
        raise ValueError("Expected an array of external task objects")
    return items
