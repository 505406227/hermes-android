"""Limits used when returning public feed entries to the model."""
import json
import os
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from phone_documents import feeds


class FeedTests(unittest.TestCase):
    def test_rejects_unsafe_input_before_parsing(self):
        for value in (b"", b"X" * 2097153, b"<?xml?>\x00", b"<!DOCTYPE rss>", b"<!eNtItY x>"):
            with patch.object(feeds, "parser") as parser, self.assertRaises(ValueError):
                feeds.parse(value, 1)
            parser.assert_not_called()
        with patch.object(feeds.http.client, "HTTPConnection") as http:
            self.assertIn("error", json.loads(feeds.handle({"url": "http://localhost"})))
            http.assert_not_called()

    def test_result_is_bounded_data(self):
        article = {"title": "x" * 620, "link": "file:///data", "other": "noise"}
        with patch.object(feeds, "parser", return_value=lambda _: {"entries": [article] * 100}):
            entries = feeds.parse(b"feed", 100)["untrusted_entries"]
            self.assertEqual(len(entries), 15)
            self.assertEqual(entries[0], {"title": "x" * 600})

    @unittest.skipUnless(os.environ.get("HERMES_SOURCE"), "set HERMES_SOURCE to the prepared source directory")
    def test_bundled_parser(self):
        script = Path(os.environ["HERMES_SOURCE"]) / "optional-skills/research/rss-feeds/scripts/feed.py"
        examples = (
            b"<rss><channel><title>News</title><item><title>Post</title></item></channel></rss>",
            b'<feed xmlns="http://www.w3.org/2005/Atom"><title>News</title><entry><title>Post</title></entry></feed>',
            b'{"version":"https://jsonfeed.org/version/1.1","title":"News","items":[{"title":"Post"}]}',
        )
        feeds.parser.cache_clear()
        self.addCleanup(feeds.parser.cache_clear)
        with patch.object(feeds, "PARSER", str(script)):
            for example in examples:
                result = feeds.parse(example, 1)
                self.assertEqual(result["feed"], "News")
                self.assertEqual(result["untrusted_entries"][0]["title"], "Post")


if __name__ == "__main__":
    unittest.main()
