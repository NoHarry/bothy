"""CNY budget estimator and circuit-breaker guard for benchmark runs (protects prepaid API balances)."""

from __future__ import annotations

import fcntl
import json
import tempfile
from pathlib import Path
from typing import Any

# Official prices per 1M tokens in CNY (aligned with agent-app-models/services.json).
PRICE_PROFILES_CNY: dict[str, dict[str, float]] = {
    "deepseek-flash": {"uncached_input": 2.0, "cache_read": 0.04, "output": 8.0},
    "deepseek-flash-offpeak": {"uncached_input": 1.0, "cache_read": 0.02, "output": 4.0},
    "deepseek-v4-pro": {"uncached_input": 9.0, "cache_read": 0.30, "output": 27.0},
    "ollama": {"uncached_input": 0.0, "cache_read": 0.0, "output": 0.0},
    "qwen4": {"uncached_input": 0.0, "cache_read": 0.0, "output": 0.0},
    "local": {"uncached_input": 0.0, "cache_read": 0.0, "output": 0.0},
    "mock": {"uncached_input": 0.0, "cache_read": 0.0, "output": 0.0},
}

QUOTA_ERROR_MARKERS = (
    "insufficient balance",
    "insufficient_balance",
    "provider_quota_exceeded",
    "quota exceeded",
    "payment required",
    "http 402",
    "status 402",
    "余额不足",
)


class BudgetLimitReachedError(RuntimeError):
    """Raised when cumulative run spend reaches the configured CNY safety budget."""


class QuotaExhaustedError(RuntimeError):
    """Raised immediately when the provider reports exhausted balance/quota (HTTP 402)."""


def estimate_cost_cny(metrics: dict[str, Any] | None, profile: str = "deepseek-flash") -> float:
    """Estimate sample cost in CNY from harness_metrics token breakdown."""
    if not metrics:
        return 0.0
    rates = PRICE_PROFILES_CNY.get(profile, PRICE_PROFILES_CNY["deepseek-flash"])
    tokens = metrics.get("tokens") or {}
    uncached = int(tokens.get("uncached_input") or 0)
    cached = int(tokens.get("cache_read") or 0)
    output = int(tokens.get("output") or 0)
    cost = (
        (uncached / 1_000_000.0) * rates["uncached_input"]
        + (cached / 1_000_000.0) * rates["cache_read"]
        + (output / 1_000_000.0) * rates["output"]
    )
    return round(cost, 6)


def detect_quota_error(text: str | None) -> bool:
    if not text:
        return False
    lowered = text.lower()
    return any(marker in lowered for marker in QUOTA_ERROR_MARKERS)


class RunBudgetGuard:
    """Persists per-sample CNY spend across interrupts/resumes and stops cleanly before exhausting funds."""

    def __init__(self, max_cost_cny: float | None, ledger_path: Path | None, price_profile: str = "deepseek-flash") -> None:
        self.max_cost_cny = max_cost_cny
        self.ledger_path = ledger_path
        self.price_profile = price_profile
        self._memory = {"samples": {}, "total_cny": 0.0}

    def _load(self) -> dict[str, Any]:
        if self.ledger_path and self.ledger_path.is_file():
            return json.loads(self.ledger_path.read_text(encoding="utf-8"))
        return self._memory

    def baseline_cny(self) -> float:
        """Sum the latest attempt per sample, as in a deduplicated Inspect baseline."""
        return round(sum(self._load()["samples"].values()), 6)

    def spent_cny(self) -> float:
        return float(self._load().get("total_cny") or 0.0)

    def check_before_sample(self, sample_id: str) -> None:
        if self.max_cost_cny is None or self.max_cost_cny <= 0:
            return
        spent = self.spent_cny()
        if spent >= self.max_cost_cny:
            raise BudgetLimitReachedError(
                f"Budget guard stopped before sample '{sample_id}': spent ¥{spent:.4f} >= limit ¥{self.max_cost_cny:.2f}. "
                "Top up balance or raise max_cost_cny, then resume with `bothy-bench resume <eval_log>`."
            )

    def record_sample(self, sample_id: str, metrics: dict[str, Any] | None) -> tuple[float, float]:
        sample_cost = estimate_cost_cny(metrics, self.price_profile)
        if self.ledger_path is None:
            return sample_cost, self._add(self._memory, sample_id, sample_cost)
        path = self.ledger_path
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.with_suffix(".lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            data = self._load()
            total = self._add(data, sample_id, sample_cost)
            with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False, encoding="utf-8") as tmp:
                json.dump(data, tmp, ensure_ascii=False, indent=2)
                tmp.write("\n")
            Path(tmp.name).replace(path)
        return sample_cost, total

    def _add(self, data, sample_id, sample_cost):
        samples = data.setdefault("samples", {})
        if "attempts" not in data:
            data["attempts"] = [
                {"sample_id": key, "cost_cny": cost, "price_profile": data.get("price_profile")}
                for key, cost in samples.items()
            ]
        data["attempts"].append({"sample_id": str(sample_id), "cost_cny": sample_cost,
                                 "price_profile": self.price_profile})
        samples[str(sample_id)] = sample_cost
        data["price_profile"] = self.price_profile
        data["baseline_cny"] = round(sum(samples.values()), 6)
        data["total_cny"] = round(sum(a["cost_cny"] for a in data["attempts"]), 6)
        return data["total_cny"]
