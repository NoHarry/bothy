import unittest
from check_conversation_files import ROOT, problems


class ConversationFileRulesTest(unittest.TestCase):
    def source(self, plugin, name):
        package = {"a2a": "a2a", "cards": "a2ui", "images": "image", "pages": "pages"}[plugin]
        return ROOT / f"plugins/agent-app-{plugin}/src/main/java/cc/noharry/agent/appserver/{package}/{name}.kt"

    def test_new_writer_fails_without_any_old_filename(self):
        path = self.source("cards", "NewStore")
        self.assertTrue(problems(path, 'FileOutputStream(target).use { it.write(bytes) }'))
        self.assertTrue(problems(path, 'target.writeText(json)'))
        self.assertTrue(problems(path, 'import android.database.sqlite.SQLiteDatabase'))

    def test_host_voice_and_front_end_sources_are_checked(self):
        for module, package in (("bothy-server", "server/voice"), ("bothy-app", "app/console")):
            path = ROOT / f"{module}/src/main/java/cc/noharry/bothy/{package}/ReturnedStore.kt"
            for writer in ('context.getSharedPreferences("conversation", 0)', 'context.openFileOutput("transcript", 0)',
                           'old.copyTo(new)', 'old.renameTo(new)', 'target.writeText(json)'):
                self.assertTrue(problems(path, writer), writer)

    def test_reviewed_file_cannot_add_an_unrelated_storage_api(self):
        path = self.source("a2a", "A2aTokens")
        self.assertTrue(problems(path, 'context.getSharedPreferences("conversation", 0)'))
        self.assertTrue(problems(path, 'context.openFileOutput("conversation", 0)'))
        self.assertTrue(problems(path, 'import android.database.sqlite.SQLiteDatabase'))

    def test_atomic_writers_cannot_create_another_conversation_store(self):
        path = self.source("cards", "ReturnedStore")
        self.assertTrue(problems(path, 'saveFileAtomically(target, json)'))
        self.assertTrue(problems(path, 'AtomicFile(target).startWrite()'))

    def test_legacy_delegation_name_does_not_allow_its_old_writer(self):
        path = self.source("a2a", "A2aDelegations")
        self.assertFalse(problems(path, 'val legacy = "a2a-delegations.json"'))
        self.assertTrue(problems(path, 'legacy.writeText(json)'))

    def test_virtual_comments_and_price_or_credential_settings_are_allowed(self):
        self.assertFalse(problems(self.source("a2a", "A2aTokens"), 'file.writeText(credential)'))
        self.assertFalse(problems(self.source("cards", "NewStore"), '/* turns.jsonl was removed. */\n// file.writeText(old)'))

    def test_reviewed_cache_does_not_allow_legacy_conversation_names(self):
        path = self.source("pages", "DrawnPages")
        self.assertFalse(problems(path, 'FileOutputStream(temporary).use { output -> output.write(html) }'))
        self.assertTrue(problems(path, 'file.writeText(html)'))
        self.assertTrue(problems(path, 'val old = "turns.jsonl"'))
        moved = path.parent / "other" / path.name
        self.assertTrue(problems(moved, 'file.writeText(json)'))


if __name__ == "__main__":
    unittest.main()
