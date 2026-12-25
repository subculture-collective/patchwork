import json
from pathlib import Path
import shutil
import sys
import tempfile
import unittest

import check_ios_localization as native

sys.path.insert(0, str(native.APP / "scripts"))
from import_translations import restore_plurals  # noqa: E402


class IosLocalizationTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.app = Path(directory.name) / "ios"
        shutil.copytree(native.APP, self.app, ignore=shutil.ignore_patterns(".build", "DerivedData"))
        self.catalog = self.app / "Patchwork/Localizable.xcstrings"

    def mutate(self, update, path=None):
        path = path or self.catalog
        catalog = json.loads(path.read_text())
        update(catalog["strings"])
        path.write_text(native.canonical(catalog))

    def swift(self, body):
        (self.app / "Patchwork/Extra.swift").write_text(body)

    def refuses(self, message, action=native.inspect):
        with self.assertRaisesRegex(ValueError, message):
            action(self.app)

    @staticmethod
    def unit(value):
        return {"stringUnit": {"state": "translated", "value": value}}

    def entry(self, english, spanish):
        return {"comment": "Fixture.", "extractionState": "manual",
                "localizations": {"en": self.unit(english), "es": self.unit(spanish)}}

    def test_maintained_catalog_matches_review_record(self):
        native.validate(self.app)

    def test_missing_translation_fails(self):
        self.mutate(lambda strings: strings["shell.browse"]["localizations"].pop("es"))
        self.refuses("shell.browse: Missing or unregistered language")

    def test_unfinished_translation_fails(self):
        self.mutate(lambda strings: strings["shell.browse"]["localizations"]["es"]["stringUnit"].update(state="needs_review"))
        self.refuses("Untranslated")

    def test_registered_language_needs_every_key(self):
        project = self.app / "Patchwork.xcodeproj/project.pbxproj"
        project.write_text(project.read_text().replace("(en, es, Base)", "(en, es, fr, Base)"))
        self.refuses("Missing or unregistered language")

    def test_stale_key_fails(self):
        self.mutate(lambda strings: strings.update({"shell.unused": self.entry("Old", "Viejo")}))
        self.refuses("Stale keys.*shell.unused")

    def test_key_missing_from_catalog_fails(self):
        for code in ['Text("shell.missing")', 'Text("newfeature.title")',
                     'let title: LocalizedStringKey = ready ? "shell.about" : "shell.missing"']:
            self.swift(code)
            self.refuses("Key is not in the catalog: Patchwork/Extra.swift:1")

    def test_record_type_is_not_a_key(self):
        self.swift('let type = "app.patchwork.aid.post"')
        native.inspect(self.app)

    def test_argument_count_is_part_of_the_key(self):
        self.swift(r'Text("discovery.resultCount \(count(of: "a)b"))")')
        native.inspect(self.app)
        self.swift('Text("discovery.resultCount")')
        self.refuses("Key is not in the catalog")

    def test_missing_plural_cases_fail(self):
        def plural(strings, language):
            return strings["discovery.resultCount %lld"]["localizations"][language]["variations"]["plural"]
        self.mutate(lambda strings: plural(strings, "es").pop("many"))
        self.refuses("Spanish many")
        self.mutate(lambda strings: plural(strings, "en").pop("one"))
        self.refuses("plural cases")

    def test_import_puts_back_the_plural_case_that_xcode_drops(self):
        key = "discovery.resultCount %lld"

        def cases(strings):
            return strings[key]["localizations"]["es"]["variations"]["plural"]

        xliff = self.app / "es.xliff"
        for state, restored in (("translated", [f"{key}|==|plural.many"]), ("needs-translation", [])):
            self.mutate(lambda strings: (cases(strings).pop("many", None), cases(strings).update(one=self.unit("%1$lld ítem"))))
            # As Xcode exports it: the case that English lacks has no source.
            xliff.write_text(f"""<xliff xmlns="urn:oasis:names:tc:xliff:document:1.2" version="1.2">
              <file original="Patchwork/Localizable.xcstrings" source-language="en" target-language="es"><body>
                <trans-unit id="{key}|==|plural.many"><target state="{state}">%1$lld de resultados</target></trans-unit>
                <trans-unit id="{key}|==|plural.one"><source>%1$lld result</source><target>%1$lld otro</target></trans-unit>
              </body></file></xliff>""")
            self.assertEqual(restore_plurals(self.app, xliff), restored)
            found = cases(json.loads(self.catalog.read_text())["strings"])
            self.assertEqual(found.get("many"), self.unit("%1$lld de resultados") if restored else None)
            self.assertEqual(found["one"], self.unit("%1$lld ítem"), "what Xcode imported stays")
        self.refuses("Missing Spanish many plural case")

    def test_format_argument_mismatch_fails(self):
        for spanish in ["Hola", "Hola %1$lld", "Hola %1$@ %2$@"]:
            self.mutate(lambda strings: strings.update({"shell.hello %@": self.entry("Hello %1$@", spanish)}))
            self.refuses("argument mismatch: es")
        self.mutate(lambda strings: strings.update({"shell.hello %@": self.entry("Hello %@", "Hola %@")}))
        self.refuses("explicit positional")
        self.mutate(lambda strings: strings.update({"shell.hello %@": self.entry("Hello {{name}}", "Hola {{name}}")}))
        self.refuses("Unsupported native format")

    def test_untranslatable_copy_must_not_differ(self):
        self.mutate(lambda strings: strings["app.title"]["localizations"].update(es=self.unit("Retazos")))
        self.refuses("not translatable differs")

    def test_missing_translator_comment_fails(self):
        self.mutate(lambda strings: strings["shell.browse"].pop("comment"))
        self.refuses("translator comment")

    def test_hard_coded_copy_fails(self):
        for code in ['Text("Browse")', 'Text(verbatim: "Browse")', 'Button("Save") {}', 'row.accessibilityLabel("Close")',
                     'Label(ready ? "Ready" : "Waiting", systemImage: "map")', 'TextField("shell.browse", text: $a, prompt: Text("ZIP"))',
                     'let message = "Something went wrong"', 'Row(title: "Browse")', 'Text("""\n  Browse\n  """)',
                     r'Text("\(count) results")', r'let a = "\(names.map { Text("Browse") })"']:
            self.swift(code)
            self.refuses("Hard-coded")

    def test_internal_strings_pass(self):
        self.swift(r'''
            // Text("Browse") in a comment /* is ignored
            /* Text("Browse") /* nested */ too */
            Image(systemName: "map.fill").accessibilityIdentifier("shell.missing")
            preconditionFailure("This never happens")
            let path = "/query/feed?page=\(page)", type = "application/json; charset=utf-8", raw = #"a "quoted" b"#
            Text("shell.browse").foregroundStyle(Color("PatchworkAccent"))
            Text(name) + Text("·") + Text("\(version) (\(build))")
        ''')
        native.inspect(self.app)

    def test_lookup_that_ignores_the_chosen_language_fails(self):
        self.swift('let title = String(localized: "shell.browse")')
        self.refuses("instead of the chosen one: Patchwork/Extra.swift:1")

    def test_permission_reason_needs_both_languages(self):
        info = self.app / "Patchwork/Info.plist"
        info.write_text(info.read_text().replace(
            "<key>LSRequiresIPhoneOS</key>",
            "<key>NSContactsUsageDescription</key><string>Fixture</string><key>LSRequiresIPhoneOS</key>").replace(
            "<key>NSLocationTemporaryUsageDescriptionDictionary</key><dict>",
            "<key>NSLocationTemporaryUsageDescriptionDictionary</key><dict><key>Exact</key><string>Fixture</string>"))
        self.refuses("InfoPlist.xcstrings differ.*NSContacts")
        path = self.app / "Patchwork/InfoPlist.xcstrings"
        self.mutate(lambda strings: strings.update(NSContactsUsageDescription=self.entry("Photos", "Fotos")), path)
        self.refuses("InfoPlist.xcstrings differ.*Exact")
        self.mutate(lambda strings: strings.update(Exact=self.entry("Place", "Lugar")), path)
        self.assertIn("NSContactsUsageDescription", native.inspect(self.app)["es"])

    def test_unsorted_catalog_fails(self):
        self.catalog.write_text(json.dumps(json.loads(self.catalog.read_text())))
        self.refuses("not sorted")

    def test_wording_change_requires_review(self):
        original = self.catalog.read_text()
        for old, new in [("Browse", "Explore"), ("Explorar", "Buscar")]:
            self.catalog.write_text(original.replace(f'"{old}"', f'"{new}"'))
            self.refuses("needs translation review", native.validate)


if __name__ == "__main__":
    unittest.main()
