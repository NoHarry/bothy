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
        for module, package in (
            ("bothy-server", "server/voice"),
            ("bothy-app", "app/console"),
            ("bothy-voice", "voice"),
            ("bothy-llm", "llm"),
            ("bothy-playground", "playground"),
        ):
            path = ROOT / f"{module}/src/main/java/cc/noharry/bothy/{package}/ReturnedStore.kt"
            for writer in (
                'context.getSharedPreferences("conversation", 0)',
                'context.openFileOutput("transcript", 0)',
                'resolver.openOutputStream(uri)',
                'EncryptedSharedPreferences.create(context)',
                'PreferenceManager.getDefaultSharedPreferences(context)',
                'Room.databaseBuilder(context, Db::class.java, "conv")',
                'val store: DataStore<Preferences>',
                'file.sink()',
                'old.copyTo(new)',
                'old.copyRecursively(new)',
                'old.renameTo(new)',
                'target.writeText(json)',
            ):
                self.assertTrue(problems(path, writer), f"{module}: {writer}")

    def test_reviewed_file_cannot_add_an_unrelated_storage_api(self):
        path = self.source("a2a", "A2aTokens")
        self.assertTrue(problems(path, 'fun save() {\n  context.getSharedPreferences("conversation", 0)\n}'))
        self.assertTrue(problems(path, 'fun save() {\n  context.openFileOutput("conversation", 0)\n}'))
        self.assertTrue(problems(path, 'import android.database.sqlite.SQLiteDatabase'))
        # Same API outside the exempted function must also fail (S-B7 function-level scope).
        self.assertTrue(problems(path, 'fun sneaky() {\n  file.writeText(conversation)\n}'))

    def test_atomic_writers_cannot_create_another_conversation_store(self):
        path = self.source("cards", "ReturnedStore")
        self.assertTrue(problems(path, 'saveFileAtomically(target, json)'))
        self.assertTrue(problems(path, 'AtomicFile(target).startWrite()'))

    def test_legacy_delegation_name_does_not_allow_its_old_writer(self):
        path = self.source("a2a", "A2aJournal")
        self.assertFalse(problems(path, 'fun clearA2aLegacyFiles() {\n  val legacy = "a2a-delegations.json"\n}'))
        self.assertTrue(problems(path, 'fun clearA2aLegacyFiles() {\n  legacy.writeText(json)\n}'))
        self.assertTrue(problems(path, 'fun other() {\n  val legacy = "a2a-delegations.json"\n}'))

    def test_virtual_comments_and_price_or_credential_settings_are_allowed(self):
        self.assertFalse(problems(self.source("a2a", "A2aTokens"), 'object A2aTokens {\n  fun save() {\n    file.writeText(credential)\n  }\n}'))
        self.assertFalse(problems(self.source("cards", "NewStore"), '/* turns.jsonl was removed. */\n// file.writeText(old)'))

    def test_same_function_name_in_another_class_does_not_inherit_exemption(self):
        path = self.source("a2a", "A2aTokens")
        self.assertTrue(problems(path, 'object Unrelated {\n  fun save() {\n    file.writeText(conversation)\n  }\n}'))
        self.assertTrue(problems(path, 'fun save() {\n  file.writeText(conversation)\n}'))

    def test_multiline_prefs_edit_and_newly_covered_write_apis_are_detected(self):
        path = ROOT / "bothy-server/src/main/java/cc/noharry/bothy/server/voice/ReturnedStore.kt"
        samples = (
            'fun leak() {\n  prefs.edit()\n    .putString("k", "v")\n    .apply()\n}',
            'fun leak() {\n  prefs.edit {\n    putString("k", "v")\n  }\n}',
            'fun leak() {\n  context.openOrCreateDatabase("conv.db", 0, null)\n}',
            'fun leak() {\n  resolver.openFileDescriptor(uri, "w")\n}',
            'fun leak() {\n  file.createNewFile()\n}',
            'import kotlin.io.path.writeText\nfun leak() {\n  p.writeText("x")\n}',
            'fun leak() {\n  val r = MediaRecorder()\n  r.setOutputFile(path)\n}',
        )
        for sample in samples:
            self.assertTrue(problems(path, sample), f"must reject:\n{sample}")

    def test_reviewed_cache_does_not_allow_legacy_conversation_names(self):
        path = self.source("pages", "DrawnPages")
        self.assertFalse(problems(path, 'fun cacheDrawnPage() {\n  FileOutputStream(temporary).use { output -> output.write(html) }\n}'))
        self.assertTrue(problems(path, 'fun other() {\n  FileOutputStream(temporary).use { output -> output.write(html) }\n}'))
        self.assertTrue(problems(path, 'fun cacheDrawnPage() {\n  file.writeText(html)\n}'))
        self.assertTrue(problems(path, 'fun cacheDrawnPage() {\n  val old = "turns.jsonl"\n}'))
        moved = path.parent / "other" / path.name
        self.assertTrue(problems(moved, 'fun cacheDrawnPage() {\n  file.writeText(json)\n}'))


if __name__ == "__main__":
    unittest.main()
