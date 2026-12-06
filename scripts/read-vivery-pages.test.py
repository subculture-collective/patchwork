import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location('read_vivery_pages', Path(__file__).with_name('read-vivery-pages.py'))
vivery = importlib.util.module_from_spec(spec)
spec.loader.exec_module(vivery)


def fake_api(row_count=45, page_size=20, total=None):
    """LocationSearch's shape: zero-based pages, item4 names the next page and is -1 after the last."""
    rows = [{'locationId': 1000 + index} for index in range(row_count)]
    pages = [rows[start:start + page_size] for start in range(0, row_count, page_size)]
    requested = []

    def get_page(page):
        requested.append(page)
        return {'item1': pages[page], 'item2': -1, 'item3': page,
                'item4': page + 1 if page + 1 < len(pages) else -1,
                'item5': row_count if total is None else total, 'item6': False}
    return rows, pages, requested, get_page


class ReadAllTests(unittest.TestCase):
    def test_starts_at_page_zero_and_keeps_the_nearest_rows(self):
        rows, pages, requested, get_page = fake_api()
        self.assertEqual(vivery.read_all(get_page, pause=lambda: None), rows)
        self.assertEqual(requested, [0, 1, 2])
        self.assertEqual(pages[0][0], {'locationId': 1000})

    def test_refuses_a_read_short_of_the_reported_total(self):
        _, _, _, get_page = fake_api(total=46)
        with self.assertRaisesRegex(ValueError, 'read 45 rows, but the API reports 46'):
            vivery.read_all(get_page, pause=lambda: None)

    def test_refuses_a_page_that_is_not_the_one_requested(self):
        _, _, _, get_page = fake_api()
        with self.assertRaisesRegex(ValueError, 'asked for page 0, got page 1'):
            vivery.read_all(lambda page: get_page(page + 1), pause=lambda: None)

    def test_refuses_duplicates_and_a_broken_page_chain(self):
        _, pages, _, get_page = fake_api()
        pages[1][0] = pages[0][0]
        with self.assertRaisesRegex(ValueError, 'more than one page'):
            vivery.read_all(get_page, pause=lambda: None)
        _, _, _, get_page = fake_api()
        with self.assertRaisesRegex(ValueError, 'names page 0 as the next one'):
            vivery.read_all(lambda page: {**get_page(page), 'item4': 0}, pause=lambda: None)


if __name__ == '__main__':
    unittest.main()
