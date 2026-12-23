import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { directorySearchTerms, matchesDirectorySearch, searchDisclaimer, searchFold } from './search-words.js';

const pantry = 'st. james food pantry food-bank food 2907 s wabash ave chicago il 60616 publicly listed food pantry.';
const clinic = 'mile square clinic chicago il 60609 hrsa-listed health center. contact the center about current fees.';
const counseling = `rupco other housing 304 flatbush ave kingston ny housing counseling. this listing does not imply ${searchDisclaimer}.`;

describe('directory search words', () => {
    it.each([
        ['groceries', pantry], ['I need food', pantry], ['comida gratis cerca de mí', pantry], ['Despensa', pantry], ['st. james', pantry], ['jam pantry', pantry],
        ['doctor', clinic], ['atención médica', clinic], ['clínica', clinic], ['mile sq', clinic],
        ['help with rent', counseling], ['ayuda con la renta', counseling],
    ])('matches "%s"', (search, text) => expect(matchesDirectorySearch(text, search)).toBe(true));

    it.each([
        ['rent', clinic], ['shelter', counseling], ['ssi', 'cash assistance office'], ['doctor', pantry], ['pantry boston', pantry], ['bus', 'columbus office'],
    ])('does not match "%s"', (search, text) => expect(matchesDirectorySearch(text, search)).toBe(false));

    it('searches for the words as typed when all of them are filler', () => {
        expect(directorySearchTerms('help')).toEqual([{ text: 'help' }]);
        expect(directorySearchTerms('  ')).toEqual([]);
    });

    it('folds text the way the stored search_words column does', () => {
        const migration = readFileSync(new URL('../../../services/indexer/src/migrations/0019_directory_search_words.sql', import.meta.url), 'utf8');
        expect(migration).toContain(`'${searchFold.from}', '${searchFold.to}'`);
        expect(migration).toContain(`'${searchDisclaimer}'`);
        expect([...searchFold.from]).toHaveLength(searchFold.to.length);
    });
});
