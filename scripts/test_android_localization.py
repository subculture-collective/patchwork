from pathlib import Path
import shutil
import tempfile
import unittest
import xml.etree.ElementTree as ET

import check_android_localization as native


class AndroidLocalizationTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.app = Path(self.directory.name) / "main"
        shutil.copytree(native.APP, self.app)
        self.spanish = self.app / "res/values-es/strings.xml"

    def mutate(self, update):
        tree = ET.parse(self.spanish)
        update(tree.getroot())
        tree.write(self.spanish, encoding="unicode")

    def test_maintained_resources_match_review_record(self):
        native.validate(self.app)

    def test_missing_translation_fails(self):
        self.mutate(lambda root: root.remove(root[0]))
        with self.assertRaisesRegex(ValueError, "Missing, stale"):
            native.inspect(self.app)

    def test_stale_key_fails(self):
        self.mutate(lambda root: ET.SubElement(root, "string", name="unused").__setattr__("text", "Viejo"))
        with self.assertRaisesRegex(ValueError, "Missing, stale"):
            native.inspect(self.app)

    def test_feature_files_are_part_of_the_catalog(self):
        (self.app / "res/values/strings_extra.xml").write_text(
            '<resources><string name="extra_title">Extra</string></resources>')
        with self.assertRaisesRegex(ValueError, "Missing, stale"):
            native.inspect(self.app)
        (self.app / "res/values-es/strings_extra.xml").write_text(
            '<resources><string name="extra_title">Adicional</string></resources>')
        self.assertIn("extra_title", native.inspect(self.app)["es"])

    def test_a_feature_changes_only_its_own_record(self):
        review = Path(self.directory.name) / "review"
        shutil.copytree(native.REVIEW, review)
        before = {path.name: path.read_text() for path in review.iterdir()}
        for folder, copy in [("values", "Extra"), ("values-es", "Adicional")]:
            (self.app / f"res/{folder}/strings_extra.xml").write_text(
                f'<resources><string name="extra_title">{copy}</string></resources>')
        with self.assertRaisesRegex(ValueError, "for: strings_extra$"):
            native.validate(self.app, review)
        native.record(self.app, review)
        native.validate(self.app, review)
        after = {path.name: path.read_text() for path in review.iterdir()}
        self.assertEqual(after.keys() - before.keys(), {"strings_extra.json"})
        self.assertEqual({name: after[name] for name in before}, before)
        # The record of a removed feature goes with it.
        for folder in ["values", "values-es"]:
            (self.app / f"res/{folder}/strings_extra.xml").unlink()
        native.record(self.app, review)
        self.assertEqual({path.name for path in review.iterdir()}, before.keys())

    def test_same_key_in_two_files_fails(self):
        (self.app / "res/values/strings_extra.xml").write_text(
            '<resources><string name="shell_browse">Browse</string></resources>')
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            native.inspect(self.app)

    def test_missing_plural_case_fails(self):
        self.mutate(lambda root: root.find("plurals").remove(root.find("plurals/item")))
        with self.assertRaisesRegex(ValueError, "plural cases"):
            native.inspect(self.app)

    def test_format_type_mismatch_fails(self):
        self.mutate(lambda root: root.find("string[@name='shell_version']").__setattr__("text", "%1$s (%2$s)"))
        with self.assertRaisesRegex(ValueError, "argument mismatch"):
            native.inspect(self.app)

    def test_missing_spanish_many_case_fails(self):
        self.mutate(lambda root: root.find("plurals").remove(root.find("plurals/item[@quantity='many']")))
        with self.assertRaisesRegex(ValueError, "Spanish many"):
            native.inspect(self.app)

    def test_source_wording_change_requires_review(self):
        path = self.app / "res/values/strings.xml"
        path.write_text(path.read_text().replace("Browse", "Explore"))
        with self.assertRaisesRegex(ValueError, "needs translation review"):
            native.validate(self.app)

    def test_translation_wording_change_requires_review(self):
        self.spanish.write_text(self.spanish.read_text().replace("Explorar", "Buscar"))
        with self.assertRaisesRegex(ValueError, "needs translation review"):
            native.validate(self.app)

    def test_native_xml_translator_round_trip(self):
        # Export every maintained native file, parse/save as an XML editor would, then import it.
        exported = Path(self.directory.name) / "translator/values-es"
        shutil.copytree(self.spanish.parent, exported)
        for path in exported.glob("strings*.xml"):
            tree = ET.parse(path)
            ET.indent(tree)
            tree.write(path, encoding="unicode", xml_declaration=True)
        shutil.copytree(exported, self.spanish.parent, dirs_exist_ok=True)
        native.validate(self.app)

    def test_hard_coded_copy_is_found(self):
        for code in ('Text("Open")', 'Text(\n    text = "Open")', 'Text("$count left")', 'stateDescription = "Open"',
                     'builder.setMessage("Open")', 'show("Try again later")', 'val words = if (x) "Not now" else ""'):
            self.assertTrue(native.hard_coded(code), code)

    def test_copy_from_resources_and_developer_text_is_not(self):
        for code in ('Text(stringResource(R.string.open))', 'Text(name)', '// Text for "two words"', '/* "Two words" */',
                     'throw IOException("File changed")', 'check(ready) { "Not ready yet" }', 'Regex("Two words")',
                     'testTag("shell.about")', 'License("Noto Sans", "noto-sans")', 'val quote = \'"\' // "two words"'):
            self.assertEqual(native.hard_coded(code), [], code)


if __name__ == "__main__":
    unittest.main()
