-- Listing text prepared for everyday-word search: spaces around every word, no common
-- accents or punctuation, and without the phrase HUD listings use to say what they do not
-- offer. Matches searchFold and searchDisclaimer in packages/shared/src/search-words.ts.
ALTER TABLE public.indexer_directory_resource_projections
    ADD COLUMN IF NOT EXISTS search_words TEXT GENERATED ALWAYS AS (
        ' ' || translate(
            replace(searchable_text, 'available shelter beds or rental funding', ''),
            'áéíóúüñ.,;:()/–—-', 'aeiouun          '
        ) || ' '
    ) STORED;
