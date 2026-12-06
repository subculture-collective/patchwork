#!/usr/bin/env python3
"""Read every Vivery (Access Food) LocationSearch page into the FOOD.json that
build-community-resources.py reads. For a manual, one-off snapshot only:
docs/data/source-onboarding.md records that Vivery's terms restrict automated
access and do not authorize recurring collection, so never schedule this.

LocationSearch numbers its pages from 0. Page 0 holds the rows nearest the
search centre; each response echoes its page in item3, names the next page in
item4 (-1 after the last) and reports the total row count in item5. A reader
that starts at page 1 silently drops the nearest rows.

Usage: read-vivery-pages.py URL_TEMPLATE OUT.json
URL_TEMPLATE is the LocationSearch URL with {page} where the page number goes.
"""
import json
from pathlib import Path
import sys
import time
import urllib.request


def read_all(get_page, pause=lambda: time.sleep(0.2)):
    """Follow the page chain from page 0 and return every row; raise if the read is incomplete."""
    rows, page, total = [], 0, None
    while page != -1:
        body = get_page(page)
        if body['item3'] != page:
            raise ValueError(f'asked for page {page}, got page {body["item3"]}')
        if total is None:
            total = body['item5']
        rows += body['item1']
        next_page = body['item4']
        if next_page not in (page + 1, -1):
            raise ValueError(f'page {page} names page {next_page} as the next one')
        page = next_page
        if page != -1:
            pause()
    ids = [row['locationId'] for row in rows]
    if len(ids) != len(set(ids)):
        raise ValueError('a location appears on more than one page')
    if len(rows) != total:
        raise ValueError(f'read {len(rows)} rows, but the API reports {total}')
    return rows


def fetch_page(template, page, attempts=5):
    request = urllib.request.Request(template.format(page=page), headers={
        'Accept': 'application/json', 'User-Agent': 'patchwork-source-refresh/1.0'})
    for attempt in range(attempts):
        try:
            with urllib.request.urlopen(request, timeout=90) as response:
                return json.load(response)
        except (OSError, ValueError):
            if attempt == attempts - 1:
                raise
            time.sleep(2 ** attempt)


if __name__ == '__main__':
    if len(sys.argv) != 3 or '{page}' not in sys.argv[1]:
        raise SystemExit(__doc__)
    rows = read_all(lambda page: fetch_page(sys.argv[1], page))
    Path(sys.argv[2]).write_text(json.dumps(rows))
    print(len(rows), 'rows')
