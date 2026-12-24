import json
from pathlib import Path
import tempfile
import unittest

import check_shared_copy as shared


def text(english, spanish):
    return {"en": {"value": english}, "es": {"value": spanish}}


class SharedCopyTest(unittest.TestCase):
    def test_both_platforms_read_alike(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            values = {"en": "It’s “%1$@”:\n%2$lld%%", "es": "Es «%1$@»:\n%2$lld%%"}
            (root / "Localizable.xcstrings").write_text(json.dumps({"strings": {"demo.oneLine %@ %lld": {
                "localizations": {locale: {"stringUnit": {"state": "translated", "value": value}}
                                  for locale, value in values.items()}}}}))
            for folder, value in {"values": "It’s “%1$s”:\\n%2$d%%", "values-es": "Es «%1$s»:\\n%2$d%%"}.items():
                (root / "res" / folder).mkdir(parents=True)
                (root / "res" / folder / "strings.xml").write_text(
                    f'<resources><string name="demo_one_line">{value}</string></resources>')
            texts = shared.ios_copy(root / "Localizable.xcstrings")
            self.assertEqual(texts, {"demo_one_line": text("It’s “{1s}”:\n{2n}%", "Es «{1s}»:\n{2n}%")})
            self.assertEqual(shared.android_copy(root), texts)

    def test_an_unlisted_difference_and_a_stale_listing_are_found(self):
        ios = {"a": text("One", "Uno"), "b": text("Two", "Dos"), "c": text("Same", "Igual"), "only_ios": text("X", "X")}
        android = {"a": text("One", "Una"), "b": text("Two!", "Dos"), "c": text("Same", "Igual")}
        self.assertEqual(shared.compare(ios, android, {}), (["a", "b"], []))
        # A listed key that one app does not have yet is not stale.
        self.assertEqual(shared.compare(ios, android, {"reason": {"a", "b", "c", "only_ios"}}), ([], ["c"]))

    def test_a_different_argument_or_missing_plural_case_is_a_difference(self):
        plural = {"en": {"one": "{1n} day", "other": "{1n} days"}, "es": {"one": "{1n} día", "other": "{1n} días"}}
        self.assertEqual(shared.compare({"a": text("{1s}", "{1s}"), "b": plural},
                                        {"a": text("{1n}", "{1s}"), "b": text("{1n} days", "{1n} días")}, {})[0], ["a", "b"])


if __name__ == "__main__":
    unittest.main()
