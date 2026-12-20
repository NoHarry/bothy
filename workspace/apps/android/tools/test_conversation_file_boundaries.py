import contextlib
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('checker', Path(__file__).with_name('check_conversation_files.py'))
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)

class ConversationFileBoundaryTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        original_root = checker.ROOT
        self.addCleanup(setattr, checker, "ROOT", original_root)
        checker.ROOT = Path(self.tmp.name)

    def source(self, variant='main'):
        return checker.ROOT / f'plugins/agent-app-pages/src/{variant}/java/cc/noharry/agent/appserver/pages/ReturnedStore.kt'

    def test_variants_are_in_the_real_cli_inventory(self):
        for variant in ('debug', 'release'):
            path = self.source(variant)
            path.parent.mkdir(parents=True)
            path.write_text('target.writeText(json)')
        with contextlib.redirect_stdout(io.StringIO()):
            result = checker.main()
        self.assertNotEqual(0, result, 'The CLI must check production variant sources')

    def test_cli_includes_bothy_server_and_ui(self):
        for module in ('bothy-server', 'bothy-app'):
            path = checker.ROOT / f'{module}/src/main/java/ReturnedStore.kt'
            path.parent.mkdir(parents=True)
            path.write_text('context.openFileOutput("transcript", 0)')
        with contextlib.redirect_stdout(io.StringIO()) as output:
            result = checker.main()
        self.assertNotEqual(0, result)
        self.assertIn('bothy-server/', output.getvalue())
        self.assertIn('bothy-app/', output.getvalue())

    def test_a_production_flavor_named_latest_is_not_treated_as_a_test(self):
        path = self.source('latest')
        path.parent.mkdir(parents=True)
        path.write_text('target.writeText(json)')
        with contextlib.redirect_stdout(io.StringIO()):
            result = checker.main()
        self.assertNotEqual(0, result, 'latest is a valid Android production flavor name, not a test source set')

    def test_standard_stream_file_api_is_not_allowed(self):
        self.assertTrue(checker.problems(self.source(), 'target.outputStream().use { it.write(bytes) }'))
        self.assertTrue(checker.problems(self.source(), 'FileWriter(target).use { it.write(json) }'))

    def test_only_reserved_android_test_prefixes_are_exempt(self):
        for name in ('betaTest', 'testing', 'androidTester'):
            self.assertTrue(checker.problems(self.source(name), 'target.writeText(json)'), name)
        for prefix in ('test', 'androidTest', 'screenshotTest', 'testFixtures', 'unitTest'):
            for name in (prefix, prefix + 'Debug'):
                self.assertFalse(checker.is_production(self.source(name)), name)

    def test_wildcard_nio_import_does_not_hide_the_writer(self):
        self.assertTrue(checker.problems(self.source(), 'import java.nio.file.*\nFiles.write(target, bytes)'))

    def test_cli_includes_bothy_mobile_server_and_kmp_mobile_hosts(self):
        nested_android_root = Path(self.tmp.name) / 'apps' / 'android'
        nested_android_root.mkdir(parents=True)
        checker.ROOT = nested_android_root
        mobile_server = nested_android_root / 'bothy-mobile-server/src/main/kotlin/ReturnedStore.kt'
        mobile_server.parent.mkdir(parents=True)
        mobile_server.write_text('target.writeText(json)')
        mobile_main = (
            nested_android_root / 'bothy-mobile-android' / 'src' / 'main' / 'kotlin' / 'ReturnedStore.kt'
        )
        mobile_main.parent.mkdir(parents=True)
        mobile_main.write_text('context.openFileOutput("transcript", 0)')
        mobile_release_java = (
            nested_android_root / 'bothy-mobile-android' / 'src' / 'release' / 'java' / 'Leak.java'
        )
        mobile_release_java.parent.mkdir(parents=True)
        mobile_release_java.write_text('new FileWriter(target);')
        client_common = nested_android_root / 'bothy-client' / 'src' / 'commonMain' / 'kotlin' / 'Leak.kt'
        client_common.parent.mkdir(parents=True)
        client_common.write_text('target.writeText(json)')
        ui_common = nested_android_root / 'bothy-ui' / 'src' / 'commonMain' / 'kotlin' / 'UiLeak.kt'
        ui_common.parent.mkdir(parents=True)
        ui_common.write_text('target.writeText(json)')
        ios_main = nested_android_root / 'bothy-ios-framework' / 'src' / 'iosMain' / 'kotlin' / 'IosLeak.kt'
        ios_main.parent.mkdir(parents=True)
        ios_main.write_text('target.writeText(json)')
        allowed_tests = [
            nested_android_root / 'bothy-mobile-android' / 'src' / 'test' / 'kotlin' / 'AllowedTest.kt',
            nested_android_root / 'bothy-client' / 'src' / 'commonTest' / 'kotlin' / 'AllowedClientTest.kt',
            nested_android_root / 'bothy-ui' / 'src' / 'jvmTest' / 'kotlin' / 'AllowedUiTest.kt',
        ]
        for test_file in allowed_tests:
            test_file.parent.mkdir(parents=True)
            test_file.write_text('target.writeText(json)')
        with contextlib.redirect_stdout(io.StringIO()) as output:
            result = checker.main()
        self.assertNotEqual(0, result)
        self.assertIn('bothy-mobile-server/', output.getvalue())
        self.assertIn('bothy-mobile-android/src/main/kotlin/', output.getvalue())
        self.assertIn('bothy-mobile-android/src/release/java/', output.getvalue())
        self.assertIn('bothy-client/src/commonMain/kotlin/', output.getvalue())
        self.assertIn('bothy-ui/src/commonMain/kotlin/', output.getvalue())
        self.assertIn('bothy-ios-framework/src/iosMain/kotlin/', output.getvalue())
        self.assertNotIn('AllowedTest.kt', output.getvalue())
        self.assertNotIn('AllowedClientTest.kt', output.getvalue())
        self.assertNotIn('AllowedUiTest.kt', output.getvalue())

    def test_an_unscoped_cache_helper_cannot_restore_a_conversation_writer_in_another_file(self):
        self.assertTrue(checker.problems(self.source(), 'cacheDrawnPage(File(root, "new-conversation-state.json"), json)'))

if __name__ == '__main__':
    unittest.main()
