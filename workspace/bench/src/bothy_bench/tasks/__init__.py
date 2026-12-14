"""Standard Inspect AI task suites for android-agent-runtime and Bothy."""

from .android_world_external import android_world
from .beam_external import beam_100k
from .bothy_full import bothy_full
from .bothy_world import bothy_world
from .compact_bench import compact_bench
from .mcpmark import mcpmark
from .mcpmark_external import mcpmark_filesystem
from .mobile_world import mobile_world
from .tau2_external import tau2_bench

__all__ = [
    "android_world",
    "beam_100k",
    "bothy_full",
    "bothy_world",
    "compact_bench",
    "mcpmark",
    "mcpmark_filesystem",
    "mobile_world",
    "tau2_bench",
]
