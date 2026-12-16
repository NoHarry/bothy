# pyright: reportUnknownMemberType=false
"""Regression checks for architecture dependency linting."""

import io
import sys
from contextlib import redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import TestCase, main
from unittest.mock import patch

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import lint_deps


def write(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


class IsolationLintTests(TestCase):
    def test_actual_server_dependencies_include_all_source_plugins(self):
        graph = lint_deps.scan_gradle_modules(SCRIPT_DIR.parent / "workspace/apps/android")
        self.assertEqual(graph["bothy-server"], {
            "bothy-protocol", "bothy-voice", "bothy-llm", "agent-device-capabilities",
            "agent-app-cards", "agent-app-pages", "agent-app-memory",
            "agent-app-images", "agent-app-plans", "agent-app-a2a",
        })

    def test_gradle_comment_markers_in_literals_do_not_mask_dependencies(self):
        source = '''include("plugins/*/build.gradle.kts", '/*')
            val text = """raw
                /* // """
            /* outer /* nested */ implementation(project(":hidden")) */
            implementation(project(":visible")) // trailing'''
        self.assertEqual(lint_deps._scan_gradle_build_deps(source), {"visible"})

    def test_unlisted_sdk_import_fails_with_or_without_warning_flag(self):
        config = lint_deps.load_config()
        with TemporaryDirectory() as temp_dir, patch.object(lint_deps, "ROOT", Path(temp_dir)), \
                patch.object(lint_deps, "load_config", return_value=config):
            write(Path(temp_dir) / "workspace/apps/android/bothy-app/src/main/Ui.kt",
                  "import cc.noharry.agent.ThreadOptions\n")
            for flags in ([], ["--warn-on-unresolved"]):
                buf = io.StringIO()
                with patch.object(sys, "argv", ["lint_deps.py", *flags]), redirect_stdout(buf):
                    self.assertEqual(lint_deps.main(), 1)
                self.assertIn("[VIOLATION]", buf.getvalue())
                self.assertIn("cc.noharry.agent.ThreadOptions", buf.getvalue())

    def test_isolation_import_prefix_only_allowed_in_bridge_path(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            old_root = lint_deps.ROOT
            lint_deps.ROOT = root
            try:
                write(
                    root / "workspace" / "apps" / "android" / "src" / "Feature.kt",
                    "import com.legacy.runtime.Tool\n",
                )
                write(
                    root
                    / "workspace"
                    / "apps"
                    / "android"
                    / "legacybridge"
                    / "Bridge.kt",
                    "import com.legacy.runtime.Tool\n",
                )
                config = {
                    "platforms": {"android": {"path": "workspace/apps/android"}},
                    "architecture": {
                        "layers": [],
                        "isolation": [
                            {
                                "import_prefix": "com.legacy.runtime",
                                "allowed_paths": ["workspace/apps/android/legacybridge/**"],
                            }
                        ],
                    },
                }

                rules = lint_deps.get_isolation_rules(config)
                violations = lint_deps.check_isolation_violations(rules, [], config)
            finally:
                lint_deps.ROOT = old_root

        self.assertEqual(len(violations), 1)
        self.assertEqual(violations[0]["path"], "workspace/apps/android/src/Feature.kt")

    def test_matches_layer_path_normalizes_trailing_glob_stars(self):
        self.assertTrue(
            lint_deps.matches_layer_path(
                "workspace/apps/android/bothy-app/src/main/java/App.kt",
                "workspace/apps/android/bothy-app/src/main/**",
            )
        )
        self.assertTrue(
            lint_deps.matches_layer_path(
                "workspace/apps/android/bothy-server/src/main/kotlin/Server.kt",
                "workspace/apps/android/bothy-server/src/main/*",
            )
        )
        self.assertFalse(
            lint_deps.matches_layer_path(
                "workspace/apps/android/bothy-app/src/test/java/AppTest.kt",
                "workspace/apps/android/bothy-app/src/main/**",
            )
        )
        layers = lint_deps.get_layers(
            {
                "architecture": {
                    "layers": [
                        {
                            "name": "bothy_app",
                            "path": "workspace/apps/android/bothy-app/src/main/**",
                            "level": 0,
                            "import_prefix": "cc.noharry.bothy.app",
                        }
                    ]
                }
            }
        )
        self.assertEqual(layers[0]["path"], "workspace/apps/android/bothy-app/src/main")

    def test_same_layer_no_warn_and_external_prefix_allowlist(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            old_root = lint_deps.ROOT
            old_argv = sys.argv
            lint_deps.ROOT = root
            try:
                write(
                    root / "harness.yaml",
                    """
platforms:
  android:
    path: "workspace/apps/android"
architecture:
  layers:
    - name: "bothy_app"
      path: "workspace/apps/android/bothy-app/src/main/**"
      level: 0
      import_prefix: "cc.noharry.bothy.app"
    - name: "bothy_server"
      path: "workspace/apps/android/bothy-server/src/main/**"
      level: 1
      import_prefix: "cc.noharry.bothy.server"
  external_import_prefixes:
    - "android."
    - "kotlinx."
""".lstrip(),
                )
                write(
                    root / "workspace/apps/android/bothy-app/src/main/App.kt",
                    "\n".join(
                        [
                            "import cc.noharry.bothy.app.Helper",
                            "import cc.noharry.bothy.server.BothyServer",
                            "import android.os.Bundle",
                            "import kotlinx.coroutines.launch",
                            "import cc.noharry.unmapped.Mystery",
                        ]
                    )
                    + "\n",
                )
                sys.argv = ["lint_deps.py", "--warn-on-unresolved"]
                buf = io.StringIO()
                with redirect_stdout(buf):
                    code = lint_deps.main()
                output = buf.getvalue()
            finally:
                lint_deps.ROOT = old_root
                sys.argv = old_argv

        self.assertEqual(code, 0)
        self.assertNotIn("cc.noharry.bothy.app.Helper", output)
        self.assertNotIn("android.os.Bundle", output)
        self.assertNotIn("kotlinx.coroutines.launch", output)
        self.assertIn("[WARN]", output)
        self.assertIn("cc.noharry.unmapped.Mystery", output)

    def test_cross_layer_upward_import_fails_even_with_glob_layer_path(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            old_root = lint_deps.ROOT
            old_argv = sys.argv
            lint_deps.ROOT = root
            try:
                write(
                    root / "harness.yaml",
                    """
platforms:
  android:
    path: "workspace/apps/android"
architecture:
  layers:
    - name: "bothy_app"
      path: "workspace/apps/android/bothy-app/src/main/**"
      level: 0
      import_prefix: "cc.noharry.bothy.app"
    - name: "bothy_server"
      path: "workspace/apps/android/bothy-server/src/main/**"
      level: 1
      import_prefix: "cc.noharry.bothy.server"
""".lstrip(),
                )
                write(
                    root / "workspace/apps/android/bothy-server/src/main/BadServer.kt",
                    "import cc.noharry.bothy.app.MainActivity\n",
                )
                sys.argv = ["lint_deps.py", "--warn-on-unresolved"]
                buf = io.StringIO()
                with redirect_stdout(buf):
                    code = lint_deps.main()
                output = buf.getvalue()
            finally:
                lint_deps.ROOT = old_root
                sys.argv = old_argv

        self.assertEqual(code, 1)
        self.assertIn("[VIOLATION]", output)
        self.assertIn('Layer "bothy_server"', output)

    def test_isolation_blocks_bothy_app_runtime_and_mobile_server_car_plugins(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            old_root = lint_deps.ROOT
            lint_deps.ROOT = root
            try:
                write(
                    root / "workspace/apps/android/bothy-app/src/main/Leak.kt",
                    "\n".join(
                        [
                            "import cc.noharry.agent.runtime.AgentRuntimeImpl",
                            "import cc.noharry.agent.appserver.server.AppServer",
                            "import cc.noharry.agent.androiduse.AndroidUsePlugin",
                            "import cc.noharry.agent.device.DeviceToolsPlugin",
                        ]
                    )
                    + "\n",
                )
                write(
                    root / "workspace/apps/android/bothy-mobile-server/src/main/BadMobile.kt",
                    "\n".join(
                        [
                            "import cc.noharry.agent.appserver.plans.PlansPlugin",
                            "import cc.noharry.agent.appserver.image.ImagesPlugin",
                            "import cc.noharry.agent.appserver.a2a.A2aPlugin",
                        ]
                    )
                    + "\n",
                )
                write(
                    root / "workspace/apps/android/bothy-server/src/main/OkServer.kt",
                    "import cc.noharry.agent.appserver.plans.PlansPlugin\n",
                )
                config = {
                    "platforms": {"android": {"path": "workspace/apps/android"}},
                    "architecture": {
                        "layers": [],
                        "isolation": [
                            {
                                "import_prefix": "cc.noharry.agent.runtime",
                                "allowed_paths": [
                                    "workspace/apps/android/bothy-server/**",
                                    "workspace/apps/android/bothy-mobile-server/**",
                                    "workspace/apps/android/plugins/**",
                                ],
                            },
                            {
                                "import_prefix": "cc.noharry.agent.appserver.server",
                                "allowed_paths": [
                                    "workspace/apps/android/bothy-server/**",
                                    "workspace/apps/android/bothy-mobile-server/**",
                                    "workspace/apps/android/plugins/**",
                                ],
                            },
                            {
                                "import_prefix": "cc.noharry.agent.androiduse",
                                "allowed_paths": [
                                    "workspace/apps/android/bothy-server/**",
                                    "workspace/apps/android/bothy-mobile-server/**",
                                ],
                            },
                            {
                                "import_prefix": "cc.noharry.agent.device",
                                "allowed_paths": [
                                    "workspace/apps/android/plugins/agent-device-capabilities/**",
                                    "workspace/apps/android/bothy-server/**",
                                    "workspace/apps/android/bothy-mobile-server/**",
                                ],
                            },
                            {
                                "import_prefix": "cc.noharry.agent.appserver.plans",
                                "allowed_paths": [
                                    "workspace/apps/android/plugins/agent-app-plans/**",
                                    "workspace/apps/android/bothy-server/**",
                                ],
                            },
                            {
                                "import_prefix": "cc.noharry.agent.appserver.image",
                                "allowed_paths": [
                                    "workspace/apps/android/plugins/agent-app-images/**",
                                    "workspace/apps/android/bothy-server/**",
                                ],
                            },
                            {
                                "import_prefix": "cc.noharry.agent.appserver.a2a",
                                "allowed_paths": [
                                    "workspace/apps/android/plugins/agent-app-a2a/**",
                                    "workspace/apps/android/bothy-server/**",
                                ],
                            },
                        ],
                    },
                }
                rules = lint_deps.get_isolation_rules(config)
                violations = lint_deps.check_isolation_violations(rules, [], config)
            finally:
                lint_deps.ROOT = old_root

        self.assertEqual(len(violations), 7)
        violating_paths = {v["path"] for v in violations}
        self.assertNotIn("workspace/apps/android/bothy-server/src/main/OkServer.kt", violating_paths)

    def test_nested_gradle_cycle_detection_under_platform_path(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            old_root = lint_deps.ROOT
            lint_deps.ROOT = root
            try:
                android_dir = root / "workspace/apps/android"
                write(
                    android_dir / "settings.gradle.kts",
                    'include(":mod-a")\ninclude(":mod-b")\n',
                )
                write(
                    android_dir / "mod-a/build.gradle.kts",
                    'dependencies { implementation(project(":mod-b")) }\n',
                )
                write(
                    android_dir / "mod-b/build.gradle.kts",
                    'dependencies { implementation(project(":mod-a")) }\n',
                )
                config = {
                    "platforms": {"android": {"path": "workspace/apps/android"}},
                    "architecture": {"generated_code_paths": []},
                }
                args = SimpleNamespace(no_gradle=False)
                violations, exempted = lint_deps.check_circular_gradle_deps(config, args)
            finally:
                lint_deps.ROOT = old_root

        self.assertEqual(exempted, 0)
        self.assertEqual(len(violations), 1)
        self.assertEqual(set(violations[0]), {"mod-a", "mod-b"})

    def test_gradle_literal_list_loops_expand_plugin_deps_without_scopes(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            android_dir = root / "workspace/apps/android"
            write(
                android_dir / "settings.gradle.kts",
                'include(":bothy-server")\ninclude(":agent-app-cards")\ninclude(":agent-app-plans")\n',
            )
            write(
                android_dir / "bothy-server/build.gradle.kts",
                """
dependencies {
    val plugins = listOf("agent-app-cards", "agent-app-plans")
    listOf("debugImplementation", "releaseImplementation").forEach { scope ->
        plugins.forEach { add(scope, project(":$it")) }
    }
    listOf(":bothy-protocol").forEach { implementation(project(it)) }
}
""".lstrip(),
            )
            write(
                android_dir / "agent-app-cards/build.gradle.kts",
                'dependencies { implementation(project(":bothy-server")) }\n',
            )
            write(android_dir / "agent-app-plans/build.gradle.kts", "dependencies {}\n")
            graph = lint_deps.scan_gradle_modules(android_dir)

        self.assertIn("agent-app-cards", graph["bothy-server"])
        self.assertIn("agent-app-plans", graph["bothy-server"])
        self.assertIn("bothy-protocol", graph["bothy-server"])
        self.assertNotIn("debugImplementation", graph["bothy-server"])
        self.assertNotIn("releaseImplementation", graph["bothy-server"])
        cycles = lint_deps._detect_circular_deps(graph)
        self.assertEqual(len(cycles), 1)
        self.assertEqual(set(cycles[0]), {"bothy-server", "agent-app-cards"})

    def test_cycle_detector_unwinds_rec_stack_without_spurious_edges(self):
        graph = {
            "A": {"B"},
            "B": {"A"},
            "C": {"A"},
            "D": {"C"},
        }
        cycles = lint_deps._detect_circular_deps(graph)
        self.assertEqual(cycles, [("A", "B")])

    def test_kotlin_and_java_imports_strip_comments_and_allow_semicolons(self):
        kt_source = "\n".join(
            [
                "import cc.noharry.agent.runtime.One // trailing comment",
                "import cc.noharry.agent.runtime.Two;",
                "import cc.noharry.agent.runtime.Three /* inline */ as Alias;",
                "/* import cc.noharry.agent.runtime.CommentedOut */",
                "// import cc.noharry.agent.runtime.LineCommented",
            ]
        )
        kt_imports = [ref for _, ref in lint_deps.extract_imports(kt_source, ".kt")]
        self.assertEqual(
            kt_imports,
            [
                "cc.noharry.agent.runtime.One",
                "cc.noharry.agent.runtime.Two",
                "cc.noharry.agent.runtime.Three",
            ],
        )

        java_source = "import cc.noharry.agent.runtime.Four; // trailing\n/* import cc.noharry.agent.runtime.Five; */\n"
        java_imports = [ref for _, ref in lint_deps.extract_imports(java_source, ".java")]
        self.assertEqual(java_imports, ["cc.noharry.agent.runtime.Four"])

        java_source = (
            "package ui;\nimport cc.noharry.bothy.server.AgentRuntimeSmokeActivity; "
            "/* import hidden.One; */ import java.util.List; import static java.util.Map.*;\n"
            'class C { String s = "; import hidden.Two;"; }'
        )
        self.assertEqual(lint_deps.extract_imports(java_source, ".java"), [
            (2, "cc.noharry.bothy.server.AgentRuntimeSmokeActivity"),
            (2, "java.util.List"), (2, "java.util.Map.*"),
        ])

    def test_facade_isolation_and_per_layer_external_sdk_prefixes(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            old_root = lint_deps.ROOT
            old_argv = sys.argv
            lint_deps.ROOT = root
            try:
                write(
                    root / "harness.yaml",
                    """
platforms:
  android:
    path: "workspace/apps/android"
architecture:
  layers:
    - name: "bothy_app"
      path: "workspace/apps/android/bothy-app/src/main"
      level: 0
      import_prefix: "cc.noharry.bothy.app"
      external_import_prefixes:
        - "cc.noharry.agent.appserver.protocol."
    - name: "bothy_server"
      path: "workspace/apps/android/bothy-server/src/main"
      level: 1
      import_prefix: "cc.noharry.bothy.server"
  isolation:
    - import_prefix: "cc.noharry.bothy.server"
      allowed_paths:
        - "workspace/apps/android/bothy-server/**"
      allowed_facade_paths:
        - "workspace/apps/android/bothy-app/**"
      allowed_facade_references:
        - "cc.noharry.bothy.server.server.BothyServer"
""".lstrip(),
                )
                write(
                    root / "workspace/apps/android/bothy-app/src/main/Ui.kt",
                    "\n".join(
                        [
                            "import cc.noharry.bothy.server.server.BothyServer",
                            "import cc.noharry.bothy.server.TextBroadcastReceiver",
                            "import cc.noharry.agent.appserver.protocol.ServerClient",
                            "import cc.noharry.agent.spi.HookContext",
                        ]
                    )
                    + "\n",
                )
                sys.argv = ["lint_deps.py", "--warn-on-unresolved"]
                buf = io.StringIO()
                with redirect_stdout(buf):
                    code = lint_deps.main()
                output = buf.getvalue()
            finally:
                lint_deps.ROOT = old_root
                sys.argv = old_argv

        self.assertEqual(code, 1)
        self.assertIn("cc.noharry.bothy.server.TextBroadcastReceiver", output)
        self.assertNotIn("imports quarantined prefix: cc.noharry.bothy.server.server.BothyServer", output)
        self.assertNotIn("cc.noharry.agent.appserver.protocol.ServerClient", output)
        self.assertIn("cc.noharry.agent.spi.HookContext", output)


if __name__ == "__main__":
    main()
