"""Size-aware pull ordering and dynamic disk-budget gating for SWE-bench-Live."""

from __future__ import annotations

from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import shutil
import threading
from typing import Any, Callable
import urllib.request

from bothy_bench.swebench_live.artifacts import atomic_write_json

GIB = 1024**3
DEFAULT_IMAGE_SIZE_CACHE_PATH = Path.home() / ".cache" / "bothy-swebench-image-sizes.json"
DEFAULT_UNKNOWN_UNPACKED_BYTES = 4 * GIB
MIN_UNPACKED_BYTES = int(1.2 * GIB)
UNPACKED_MULTIPLIER = 3.0
_MANIFEST_ACCEPT = (
    "application/vnd.docker.distribution.manifest.v2+json, "
    "application/vnd.oci.image.manifest.v1+json, "
    "application/vnd.docker.distribution.manifest.list.v2+json, "
    "application/vnd.oci.image.index.v1+json"
)


def estimate_unpacked_bytes(compressed_bytes: int) -> int:
    """Estimate overlay2 unpacked disk footprint from Registry v2 compressed layer sum."""
    if compressed_bytes <= 0:
        return DEFAULT_UNKNOWN_UNPACKED_BYTES
    return max(MIN_UNPACKED_BYTES, int(compressed_bytes * UNPACKED_MULTIPLIER))


def _repo_name_for_image(image: str) -> str:
    no_digest = image.split("@", 1)[0]
    if ":" in no_digest.rsplit("/", 1)[-1]:
        return no_digest.rsplit(":", 1)[0]
    return no_digest


def _query_single_registry_size(image: str, timeout_sec: float = 10.0) -> int:
    repo = _repo_name_for_image(image)
    tok_url = f"https://auth.docker.io/token?service=registry.docker.io&scope=repository:{repo}:pull"
    try:
        with urllib.request.urlopen(urllib.request.Request(tok_url), timeout=timeout_sec) as resp:
            token = json.loads(resp.read())["token"]
        hdrs = {"Authorization": f"Bearer {token}", "Accept": _MANIFEST_ACCEPT}
        man_url = f"https://registry-1.docker.io/v2/{repo}/manifests/latest"
        with urllib.request.urlopen(urllib.request.Request(man_url, headers=hdrs), timeout=timeout_sec) as resp:
            manifest = json.loads(resp.read())
        if "manifests" in manifest:
            entries = manifest["manifests"]
            amd = next((m for m in entries if (m.get("platform") or {}).get("architecture") == "amd64"), entries[0])
            dig_url = f"https://registry-1.docker.io/v2/{repo}/manifests/{amd['digest']}"
            with urllib.request.urlopen(urllib.request.Request(dig_url, headers=hdrs), timeout=timeout_sec) as r2:
                manifest = json.loads(r2.read())
        layers = manifest.get("layers") or []
        config_size = int((manifest.get("config") or {}).get("size") or 0)
        return sum(int(layer.get("size") or 0) for layer in layers) + config_size
    except Exception:
        return 0


def _load_size_cache(cache_path: Path) -> dict[str, int]:
    if not cache_path.is_file():
        return {}
    try:
        raw = json.loads(cache_path.read_text(encoding="utf-8"))
        if isinstance(raw, dict):
            return {str(k): int(v) for k, v in raw.items() if isinstance(v, (int, float)) and v > 0}
    except (OSError, json.JSONDecodeError, ValueError):
        pass
    return {}


def fetch_image_compressed_sizes(
    instances: list[dict[str, Any]],
    *,
    image_name_fn: Callable[[dict[str, Any]], str],
    cache_path: Path = DEFAULT_IMAGE_SIZE_CACHE_PATH,
    timeout_sec: float = 10.0,
) -> dict[str, int]:
    """Return {instance_id: compressed_bytes}, using local cache and Registry v2 for misses."""
    cached = _load_size_cache(cache_path)
    missing = [(str(inst["instance_id"]), image_name_fn(inst)) for inst in instances if str(inst["instance_id"]) not in cached]
    if missing:
        with ThreadPoolExecutor(max_workers=min(16, len(missing))) as pool:
            fetched = list(pool.map(lambda pair: (pair[0], _query_single_registry_size(pair[1], timeout_sec)), missing))
        updated = False
        for iid, size in fetched:
            if size > 0:
                cached[iid] = size
                updated = True
        if updated:
            cache_path.parent.mkdir(parents=True, exist_ok=True)
            atomic_write_json(cache_path, dict(sorted(cached.items())))
    return {str(inst["instance_id"]): cached.get(str(inst["instance_id"]), 0) for inst in instances}


def order_instances_for_pull(
    instances: list[dict[str, Any]],
    sizes_by_id: dict[str, int],
) -> list[dict[str, Any]]:
    """Order pending tasks by repo-clustered size tiers (small repos first for layer reuse, giants last)."""
    by_repo: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for inst in instances:
        repo = str(inst.get("repo") or str(inst["instance_id"]).split("__", 1)[0])
        by_repo[repo].append(inst)

    repo_groups: list[tuple[int, int, str, list[dict[str, Any]]]] = []
    for repo, group in by_repo.items():
        group_sorted = sorted(
            group,
            key=lambda x: (
                estimate_unpacked_bytes(sizes_by_id.get(str(x["instance_id"]), 0)),
                sizes_by_id.get(str(x["instance_id"]), 0),
                str(x["instance_id"]),
            ),
        )
        max_unpacked = max(estimate_unpacked_bytes(sizes_by_id.get(str(x["instance_id"]), 0)) for x in group_sorted)
        tier = _size_tier(max_unpacked)
        repo_groups.append((tier, max_unpacked, repo, group_sorted))

    # Small tiers first; within same tier, bigger repo batches first to maximize shared-layer reuse.
    repo_groups.sort(key=lambda item: (item[0], -len(item[3]) if item[0] == 0 else item[1], item[1], item[2]))
    ordered: list[dict[str, Any]] = []
    for _, _, _, group_sorted in repo_groups:
        ordered.extend(group_sorted)
    return ordered


def _size_tier(unpacked_bytes: int) -> int:
    if unpacked_bytes < 5 * GIB:
        return 0
    if unpacked_bytes < 15 * GIB:
        return 1
    if unpacked_bytes < 25 * GIB:
        return 2
    return 3


def format_schedule_summary(instances: list[dict[str, Any]], sizes_by_id: dict[str, int]) -> str:
    """Render a compact one-line summary of scheduled image size tiers and repo clusters."""
    counts = [0, 0, 0, 0]
    repos: set[str] = set()
    for inst in instances:
        repos.add(str(inst.get("repo") or str(inst["instance_id"]).split("__", 1)[0]))
        est = estimate_unpacked_bytes(sizes_by_id.get(str(inst["instance_id"]), 0))
        counts[_size_tier(est)] += 1
    return (
        f"small(<5G)={counts[0]} med(5-15G)={counts[1]} "
        f"large(15-25G)={counts[2]} giant(>25G)={counts[3]} repos={len(repos)}"
    )


class DiskBudgetGate:
    """Tracks in-flight pull byte reservations against live free disk to prevent concurrent ENOSPC."""

    def __init__(
        self,
        *,
        disk_cond: threading.Condition,
        active_images: dict[str, int],
        total_bytes_fn: Callable[[], int] = lambda: shutil.disk_usage("/").total,
        free_bytes_fn: Callable[[], int] = lambda: shutil.disk_usage("/").free,
    ) -> None:
        self._cond = disk_cond
        self._active = active_images
        self._total_fn = total_bytes_fn
        self._free_fn = free_bytes_fn
        self._pulling_bytes: dict[str, int] = {}

    def safety_margin_bytes(self) -> int:
        return 25 * GIB if self._total_fn() >= 250 * GIB else 8 * GIB

    def in_flight_pull_bytes(self) -> int:
        return sum(self._pulling_bytes.values())

    def can_admit_locked(self, est_unpacked_bytes: int, free_now: int) -> bool:
        effective_free = free_now - self.in_flight_pull_bytes()
        if effective_free >= est_unpacked_bytes + self.safety_margin_bytes():
            return True
        # Always admit solo when nothing else is active/pulling so giant images never deadlock.
        return not self._active and not self._pulling_bytes

    def reserve_for_pull(
        self,
        image: str,
        est_unpacked_bytes: int,
        *,
        allow_prune: bool,
        prune_fn: Callable[[set[str]], None],
        wait_timeout_sec: float = 10.0,
    ) -> None:
        margin = self.safety_margin_bytes()
        while True:
            if allow_prune and (self._free_fn() - self.in_flight_pull_bytes()) < (est_unpacked_bytes + margin):
                prune_fn({image})
            with self._cond:
                free_now = self._free_fn()
                if self.can_admit_locked(est_unpacked_bytes, free_now):
                    self._active[image] = self._active.get(image, 0) + 1
                    self._pulling_bytes[image] = est_unpacked_bytes
                    return
                self._cond.wait(timeout=wait_timeout_sec)

    def mark_pull_finished(self, image: str) -> None:
        with self._cond:
            self._pulling_bytes.pop(image, None)
            self._cond.notify_all()
