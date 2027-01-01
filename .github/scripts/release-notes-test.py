import importlib.util
import pathlib
import unittest
spec = importlib.util.spec_from_file_location("notes", pathlib.Path(__file__).with_name("release-notes.py"))
notes = importlib.util.module_from_spec(spec)
spec.loader.exec_module(notes)
class ChannelNotesTest(unittest.TestCase):
    def test_channel_isolated(self):
        data = "## Experimental\n- Fixed: New test-channel bug.\n## Stable\n- Added: New stable feature.\n"
        self.assertEqual(notes.select(data,"Experimental"),"- Fixed: New test-channel bug.")
        self.assertEqual(notes.select(data,"Stable"),"- Added: New stable feature.")
    def test_no_history_or_ci_noise(self):
        for body in ("## Previous notes", "- Build: run 45", "- Fixed: " + "x"*161, "## Experimental"):
            with self.assertRaises(ValueError):
                notes.select("## Experimental\n- Fixed: A problem.\n"+body+"\n## Stable\n- Fixed: Another problem.\n","Experimental")
    def test_missing_channel(self):
        with self.assertRaises(ValueError):
            notes.select("## Experimental\n- Fixed: A problem.\n","Experimental")
if __name__ == "__main__":
    unittest.main()
