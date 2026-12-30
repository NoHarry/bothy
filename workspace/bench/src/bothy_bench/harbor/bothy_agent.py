"""Harbor BaseInstalledAgent adapter for Bothy Desktop (zero-Node Linux x64 JRE + JARs)."""

from __future__ import annotations

import json
import os
import shlex
from pathlib import Path
from typing import Any, override

from pydantic import Field

from harbor.agents.agent_auth_resolution import ModelConnectionSpec, ProviderAccess
from harbor.agents.capabilities import AgentCapabilities
from harbor.agents.installed.base import (
    AgentAuthenticationError,
    ApiInternalServerError,
    ApiOverloadedError,
    ApiRateLimitError,
    BaseInstalledAgent,
    ContextWindowExceededError,
    ErrorPattern,
    NetworkConnectionError,
    with_prompt_template,
)
from harbor.agents.options import InstalledAgentOptions
from harbor.environments.base import BaseEnvironment
from harbor.models.agent.context import AgentContext
from harbor.models.model_api_format import ModelApiFormat

from .trajectory import write_post_run_artifacts

_DEFAULT_BOTHY_VERSION = "0.6.1"
_DEFAULT_JRE_VERSION = "21.0.13"
_REMOTE_INSTALL_DIR = "/opt/bothy"
_REMOTE_WRAPPER = "/usr/local/bin/bothy-harbor"
_RESULT_FILENAME = "bothy-result.json"
_PROVIDER_KEY_ENV = {
    "openai": "OPENAI_API_KEY",
    "anthropic": "ANTHROPIC_API_KEY",
    "google": "GEMINI_API_KEY",
    "gemini": "GEMINI_API_KEY",
    "deepseek": "DEEPSEEK_API_KEY",
    "openrouter": "OPENROUTER_API_KEY",
    "dashscope": "DASHSCOPE_API_KEY",
    "ollama": "OLLAMA_API_KEY",
    "ollama_anthropic": "OLLAMA_API_KEY",
    "ollama_responses": "OLLAMA_API_KEY",
}
_PASSTHROUGH_ENV_KEYS = [
    "CONDA_PREFIX", "CONDA_DEFAULT_ENV", "CONDA_EXE", "VIRTUAL_ENV", "PYTHONPATH",
    "PATH", "HOME", "USER", "LANG", "LC_ALL", "TERM", "TMPDIR",
    "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "PIP_INDEX_URL",
]


def _default_bundle_dir() -> Path | None:
    candidate = Path(__file__).resolve().parents[3] / "external" / "bothy-linux-x64" / "_pack"
    return candidate if candidate.is_dir() else None


class BothyHarborOptions(InstalledAgentOptions):
    """CLI / YAML options for BothyHarborAgent (pass via Harbor `--ak key=value`)."""

    protocol: str | None = Field(default=None, description="Bothy provider protocol (openai, anthropic, deepseek, ...).")
    api: str | None = Field(default=None, description="Explicit wire API (openai-responses, openai-completions, ...).")
    base_url: str | None = Field(default=None, description="Custom provider base URL.")
    api_key_env: str | None = Field(default=None, description="Environment variable name carrying the model API key.")
    reasoning_effort: str | None = Field(default=None, description="Reasoning effort: low|medium|high|xhigh|max.")
    max_model_rounds: int | None = Field(default=None, ge=1, description="Optional max model rounds (unbounded if omitted).")
    max_tool_calls_per_turn: int | None = Field(default=None, ge=1, description="Optional max tool calls (unbounded if omitted).")
    max_wall_clock_ms: int | None = Field(default=None, ge=10_000, description="Optional wall-clock budget in ms (unbounded if omitted).")
    context_window_tokens: int | None = Field(default=None, ge=1024, description="Optional context window override.")
    coding_soft_budget_tokens: int | None = Field(default=None, ge=1024, description="Optional coding soft history budget override for compaction triggering.")
    strict_verification: bool = Field(default=True, description="Enable CodingVerificationHook in headless mode.")
    enable_web_tools: bool = Field(default=False, description="Enable web_search/web_fetch (keep False for leaderboards).")
    canonical_model_name: str | None = Field(
        default=None,
        description="Official upstream model name recorded in ATIF trajectory.json when calling via a gateway alias.",
    )
    bundle_dir: str | None = Field(default=None, description="Local dir containing Bothy + Linux JRE .tgz tarballs.")
    local_lib_dir: str | None = Field(default=None, description="Optional local Bothy lib/ dir (e.g. installDist/lib) overriding npm JARs.")
    bothy_version: str = Field(default=_DEFAULT_BOTHY_VERSION, description="@noharry/bothy npm version.")
    jre_version: str = Field(default=_DEFAULT_JRE_VERSION, description="@noharry/bothy-jre-linux-x64 npm version.")


class BothyHarborAgent(BaseInstalledAgent):
    """Run Bothy headless (`DesktopSpecRunner`) inside Harbor Linux containers without Node/Java."""

    options_model = BothyHarborOptions
    options: BothyHarborOptions
    capabilities = AgentCapabilities(base_url=True, reasoning_effort=True, atif=True)
    ERROR_PATTERNS = [
        *BaseInstalledAgent.ERROR_PATTERNS,
        ErrorPattern(r"PROVIDER_TRANSPORT_FAILED|provider transport failed", NetworkConnectionError),
        ErrorPattern(r"PROVIDER_RATE_LIMITED|429 Too Many Requests", ApiRateLimitError),
        ErrorPattern(r"PROVIDER_SERVER_ERROR|HTTP 50[0234]", ApiInternalServerError),
        ErrorPattern(r"PROVIDER_OVERLOADED", ApiOverloadedError),
        ErrorPattern(r"CONTEXT_WINDOW_EXCEEDED", ContextWindowExceededError),
        ErrorPattern(r"PROVIDER_UNAUTHORIZED|HTTP 401", AgentAuthenticationError),
    ]
    MODEL_CONNECTION = ModelConnectionSpec(
        base_url_destination_names={"default": None},
        default_api_format_by_provider={
            "gemini": ModelApiFormat.GOOGLE_GENERATE_CONTENT,
            "google": ModelApiFormat.GOOGLE_GENERATE_CONTENT,
        },
        agent_provider_access=ProviderAccess(
            api_key_candidate_names=["DEEPSEEK_API_KEY", "OPENAI_API_KEY", "ANTHROPIC_API_KEY", "BOTHY_API_KEY"],
            base_url_candidate_names=["DEEPSEEK_BASE_URL", "OPENAI_BASE_URL", "BOTHY_BASE_URL"],
        ),
        supported_api_formats=[
            ModelApiFormat.OPENAI_CHAT_COMPLETIONS,
            ModelApiFormat.OPENAI_RESPONSES,
            ModelApiFormat.ANTHROPIC_MESSAGES,
            ModelApiFormat.GOOGLE_GENERATE_CONTENT,
        ],
    )

    def __init__(self, *args: Any, **kwargs: Any) -> None:
        super().__init__(*args, **kwargs)
        self._last_instruction: str | None = None

    @staticmethod
    @override
    def name() -> str:
        return "bothy"

    @override
    def get_version_command(self) -> str | None:
        return f"{_REMOTE_WRAPPER} --version"

    @override
    def parse_version(self, stdout: str) -> str:
        return stdout.strip().splitlines()[-1].strip() if stdout.strip() else self.options.bothy_version

    @override
    async def install(self, environment: BaseEnvironment) -> None:
        if await self.is_requested_version_installed(environment):
            return
        local_tarballs = self._find_local_tarballs()
        if local_tarballs is not None:
            bothy_tgz, jre_tgz = local_tarballs
            await environment.upload_file(bothy_tgz, "/tmp/bothy-app.tgz")
            await environment.upload_file(jre_tgz, "/tmp/bothy-jre.tgz")
            fetch_cmd = "true"
        else:
            await self.ensure_system_dependencies(environment, ("curl", "tar"))
            bothy_url = f"https://registry.npmjs.org/@noharry/bothy/-/bothy-{self.options.bothy_version}.tgz"
            jre_url = (
                "https://registry.npmjs.org/@noharry/bothy-jre-linux-x64/-/"
                f"bothy-jre-linux-x64-{self.options.jre_version}.tgz"
            )
            fetch_cmd = (
                f"curl -fsSL {shlex.quote(bothy_url)} -o /tmp/bothy-app.tgz && "
                f"curl -fsSL {shlex.quote(jre_url)} -o /tmp/bothy-jre.tgz"
            )
        await self.exec_as_root(environment, command=self._build_install_shell(fetch_cmd))
        local_lib = self._resolve_local_lib_dir()
        if local_lib is not None:
            await self.exec_as_root(
                environment,
                command=f"rm -rf {_REMOTE_INSTALL_DIR}/lib && mkdir -p {_REMOTE_INSTALL_DIR}/lib",
            )
            await environment.upload_dir(local_lib, f"{_REMOTE_INSTALL_DIR}/lib")
            await self.exec_as_root(
                environment,
                command=f"chmod -R a+rX {_REMOTE_INSTALL_DIR}/lib && {_REMOTE_WRAPPER} --version",
            )

    @with_prompt_template
    @override
    async def run(self, instruction: str, environment: BaseEnvironment, context: AgentContext) -> None:
        self._last_instruction = instruction
        pwd_res = await self.exec_as_agent(environment, command="pwd")
        workspace_dir = (pwd_res.stdout or "/app").strip().splitlines()[-1]
        api_key_env, api_key_val = self._resolve_api_key()
        spec = self.build_spec(instruction=instruction, workspace_dir=workspace_dir, api_key_env=api_key_env)
        spec_remote = "/tmp/bothy-harbor-spec.json"
        await self._upload_config_text(
            environment,
            content=json.dumps(spec, indent=2, ensure_ascii=False),
            remote_path=spec_remote,
            filename="bothy-harbor-spec.json",
        )
        out_remote = str(self.environment_logs_dir / _RESULT_FILENAME)
        log_remote = str(self.environment_logs_dir / "bothy-run.log")
        run_env = {api_key_env: api_key_val} if api_key_val else {}
        cmd = (
            f"status=0; {_REMOTE_WRAPPER} run --spec {shlex.quote(spec_remote)} "
            f"--output {shlex.quote(out_remote)} >{shlex.quote(log_remote)} 2>&1 || status=$?; "
            f"rm -f {shlex.quote(spec_remote)}; "
            f'if [ "$status" -ne 0 ]; then '
            f"tail -c 4096 {shlex.quote(log_remote)} >&2; "
            f"[ -f {shlex.quote(out_remote)} ] && tail -c 4096 {shlex.quote(out_remote)} >&2; "
            f'exit "$status"; fi'
        )
        await self.exec_as_agent(environment, command=cmd, env=run_env)

    @override
    def populate_context_post_run(self, context: AgentContext) -> None:
        write_post_run_artifacts(
            logs_dir=self.logs_dir,
            context=context,
            instruction=self._last_instruction,
            agent_name=self.name(),
            agent_version=self.version() or self.options.bothy_version,
            model_name=self.options.canonical_model_name or self.model_name,
            reasoning_effort=self.options.reasoning_effort,
            result_filename=_RESULT_FILENAME,
        )

    def build_spec(self, *, instruction: str, workspace_dir: str, api_key_env: str) -> dict[str, Any]:
        """Construct a DesktopSpecRunner JSON payload (secrets stay in env, never written here)."""
        protocol, model_id = self._resolve_protocol_and_model()
        spec: dict[str, Any] = {
            "workspaceDir": workspace_dir,
            "storageDir": str(self.environment_logs_dir / "bothy-storage"),
            "protocol": protocol,
            "model": model_id,
            "apiKeyEnv": api_key_env,
            "approvalMode": "approve_all",
            "sandboxMode": "off",
            "enableShellTools": True,
            "enablePatchTool": True,
            "enableWebTools": self.options.enable_web_tools,
            "strictVerification": self.options.strict_verification,
            "allowedParentEnvKeys": list(_PASSTHROUGH_ENV_KEYS),
            "turns": [instruction],
        }
        if self.options.max_model_rounds is not None:
            spec["maxModelRounds"] = self.options.max_model_rounds
        if self.options.max_tool_calls_per_turn is not None:
            spec["maxToolCallsPerTurn"] = self.options.max_tool_calls_per_turn
        if self.options.max_wall_clock_ms is not None:
            spec["maxWallClockMillis"] = self.options.max_wall_clock_ms
        api = self.options.api or self._format_to_bothy_api()
        if api:
            spec["api"] = api
        base_url = self.options.base_url or self._base_url or self._get_env("BOTHY_BASE_URL")
        if not base_url and protocol == "openai":
            base_url = self._get_env("OPENAI_BASE_URL")
        if base_url:
            spec["baseUrl"] = base_url
        if self.options.reasoning_effort:
            spec["reasoningEffort"] = self.options.reasoning_effort
        if self.options.context_window_tokens is not None:
            spec["contextWindowTokens"] = self.options.context_window_tokens
        if self.options.coding_soft_budget_tokens is not None:
            spec["codingSoftBudgetTokens"] = self.options.coding_soft_budget_tokens
        return spec

    def _resolve_protocol_and_model(self) -> tuple[str, str]:
        raw = (self.model_name or "").strip()
        if "/" in raw:
            provider, model_id = raw.split("/", 1)
            protocol = self.options.protocol or ("google" if provider == "gemini" else provider)
            return protocol, model_id
        return self.options.protocol or "openai", raw or "gpt-5"

    def _format_to_bothy_api(self) -> str | None:
        mapping = {
            ModelApiFormat.OPENAI_RESPONSES: "openai-responses",
            ModelApiFormat.OPENAI_CHAT_COMPLETIONS: "openai-completions",
            ModelApiFormat.ANTHROPIC_MESSAGES: "anthropic-messages",
            ModelApiFormat.GOOGLE_GENERATE_CONTENT: "google-generative-ai",
        }
        return mapping.get(self._model_api_format) if self._model_api_format else None

    def _resolve_api_key(self) -> tuple[str, str | None]:
        protocol, _ = self._resolve_protocol_and_model()
        env_name = self.options.api_key_env or self._model_api_key_name or _PROVIDER_KEY_ENV.get(protocol, "OPENAI_API_KEY")
        val = self._get_env(env_name) or self._get_env("BOTHY_API_KEY") or os.environ.get(env_name)
        return env_name, val

    def _resolve_local_lib_dir(self) -> Path | None:
        if self.options.local_lib_dir:
            p = Path(self.options.local_lib_dir)
            return p if p.is_dir() else None
        candidate = Path(__file__).resolve().parents[4] / "apps" / "desktop" / "bothy-tui" / "build" / "install" / "bothy-tui" / "lib"
        return candidate if candidate.is_dir() else None

    def _find_local_tarballs(self) -> tuple[Path, Path] | None:
        base = Path(self.options.bundle_dir) if self.options.bundle_dir else _default_bundle_dir()
        if base is None or not base.is_dir():
            return None
        bothy_matches = sorted(base.glob("noharry-bothy-[0-9]*.tgz"))
        jre_matches = sorted(base.glob("noharry-bothy-jre-linux-x64-*.tgz"))
        if not bothy_matches or not jre_matches:
            return None
        return bothy_matches[-1], jre_matches[-1]

    @staticmethod
    def _build_install_shell(fetch_cmd: str) -> str:
        wrapper_body = (
            "#!/bin/sh\n"
            "set -e\n"
            f"exec {_REMOTE_INSTALL_DIR}/jre/bin/java -Dfile.encoding=UTF-8 "
            f"-cp '{_REMOTE_INSTALL_DIR}/lib/*' cc.noharry.bothy.tui.BothyTuiMainKt \"$@\"\n"
        )
        return (
            f"set -eu; {fetch_cmd}; "
            f"rm -rf {_REMOTE_INSTALL_DIR} && mkdir -p {_REMOTE_INSTALL_DIR}/app {_REMOTE_INSTALL_DIR}/jre_pkg && "
            f"tar -xzf /tmp/bothy-app.tgz -C {_REMOTE_INSTALL_DIR}/app --strip-components=1 && "
            f"tar -xzf /tmp/bothy-jre.tgz -C {_REMOTE_INSTALL_DIR}/jre_pkg --strip-components=1 && "
            f"mv {_REMOTE_INSTALL_DIR}/app/lib {_REMOTE_INSTALL_DIR}/lib && "
            f"mv {_REMOTE_INSTALL_DIR}/jre_pkg/jre {_REMOTE_INSTALL_DIR}/jre && "
            f"rm -rf {_REMOTE_INSTALL_DIR}/app {_REMOTE_INSTALL_DIR}/jre_pkg /tmp/bothy-app.tgz /tmp/bothy-jre.tgz && "
            f"chmod -R a+rX {_REMOTE_INSTALL_DIR} && "
            f"chmod a+rx {_REMOTE_INSTALL_DIR}/jre/bin/java && "
            f"([ ! -f {_REMOTE_INSTALL_DIR}/jre/lib/jspawnhelper ] || chmod a+rx {_REMOTE_INSTALL_DIR}/jre/lib/jspawnhelper) && "
            f"printf %s {shlex.quote(wrapper_body)} > {_REMOTE_WRAPPER} && "
            f"chmod 0755 {_REMOTE_WRAPPER} && {_REMOTE_WRAPPER} --version"
        )
