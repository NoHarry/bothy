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

    def test_wildcard_nio_import_does_not_hide_the_writer(self):
        self.assertTrue(checker.problems(self.source(), 'import java.nio.file.*\nFiles.write(target, bytes)'))

    def test_an_unscoped_cache_helper_cannot_restore_a_conversation_writer_in_another_file(self):
        self.assertTrue(checker.problems(self.source(), 'cacheDrawnPage(File(root, "new-conversation-state.json"), json)'))

if __name__ == '__main__':
    unittest.main()
