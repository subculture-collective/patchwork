/**
 * Everyday English and Spanish words for the things people look for, mapped to the wording
 * publishers use. Left: what someone types. Right: how words begin in a matching listing; a
 * trailing `_` ends the word there. No accents or hyphens on either side.
 *
 * Only add wording that describes the same service: a search must not suggest that a place
 * offers something its listing does not say.
 */
const everydayWords: ReadonlyArray<readonly [typed: string, listed: string]> = [
    ['food|comida|alimentos|hungry|hunger|hambre', 'food|meal|grocer|pantr'],
    ['groceries|grocery|pantry|pantries|food pantry|food pantries|food bank|food banks|food shelf|despensa|despensas|banco de alimentos|banco de comida', 'food bank|pantr|grocer|food distribution'],
    ['meal|meals|hot meal|hot meals|soup kitchen|comidas|comida caliente|comidas calientes|comedor|comedores', 'meal|soup kitchen|comedor'],
    ['food stamps|snap|ebt|link card|cupones|cupones de alimentos|cupones de comida|estampillas|estampillas de comida', 'snap_|ebt_'],
    ['wic', 'wic_'],
    ['baby formula|formula|formula para bebe', 'formula|wic_'],
    ['diaper|diapers|panal|panales', 'diaper'],
    ['pregnant|pregnancy|prenatal|embarazo|embarazada', 'pregnan|prenatal|wic_'],
    ['shelter|shelters|emergency shelter|homeless|homeless shelter|place to sleep|refugio|refugios|albergue|albergues|sin hogar', 'shelter|homeless'],
    ['rent|rental|renta|alquiler', 'rent_|rental|renter|housing counsel|housing choice voucher'],
    ['eviction|evicted|landlord|tenant|desalojo|inquilino|inquilinos', 'evict|tenant|legal|housing counsel'],
    ['housing|apartment|apartments|vivienda|apartamento|apartamentos', 'housing'],
    ['section 8|housing voucher|housing vouchers|seccion 8', 'housing choice voucher|section 8'],
    ['mortgage|foreclosure|hipoteca', 'mortgage|foreclosure'],
    ['doctor|doctors|health care|healthcare|medical care|primary care|medico|medicos|medica|salud|atencion medica', 'health center|health care|doctor|physician|primary care|medical center|medical clinic|medical care'],
    ['clinic|clinics|clinica|clinicas', 'clinic|health center'],
    ['dentist|dentists|dental|tooth|teeth|toothache|dentista|dentistas|dientes|muela|muelas', 'dental|dentist'],
    ['mental health|therapy|therapist|depression|salud mental|terapia|terapeuta|psicologo|psicologa', 'mental health|behavioral|psychiatr|psycholog|therap|vet center'],
    ['rehab|addiction|detox|drug treatment|substance abuse|rehabilitacion|adiccion|adicciones', 'rehab|addiction|detox|substance|recovery'],
    ['pharmacy|prescription|prescriptions|farmacia|medicinas|medicamentos|receta|recetas', 'pharmac|prescription'],
    ['medicaid|medical card|health insurance|seguro medico|seguro de salud', 'medicaid'],
    ['legal|lawyer|lawyers|attorney|attorneys|abogado|abogada|abogados', 'legal|lawyer|attorney|law_'],
    ['immigration|immigrant|immigrants|asylum|citizenship|inmigracion|inmigrante|inmigrantes|asilo|ciudadania', 'immigra|asylum|citizenship'],
    ['job|jobs|employment|trabajo|trabajos|empleo|empleos', 'job_|jobs_|employment|career|workforce'],
    ['clothes|clothing|coat|coats|winter coat|winter coats|ropa|abrigo|abrigos', 'clothes|clothing|coat_|coats_'],
    ['shower|showers|ducha|duchas|banarse', 'shower'],
    ['laundry|lavanderia', 'laundry|laundromat'],
    ['furniture|muebles', 'furniture'],
    ['cash|cash assistance|welfare|tanf|money|dinero|efectivo', 'tanf_|cash assistance'],
    ['benefits|beneficios', 'benefits'],
    ['utilities|utility|utility bill|utility bills|electric bill|light bill|gas bill|heating|heating bill|liheap|electricidad|luz|calefaccion', 'utility|liheap_|energy assistance|heating'],
    ['ssi', 'ssi_'], ['ssdi', 'ssdi_'], ['ssa', 'ssa_'], ['va', 'va_'],
    ['social security|seguro social|seguridad social', 'social security'],
    ['disability|disabilities|disabled|discapacidad|discapacidades|discapacitado|discapacitada', 'disab'],
    ['veteran|veterans|veterano|veterana|veteranos', 'veteran|vet center'],
    ['senior|seniors|elderly|older adults|adultos mayores|personas mayores|ancianos', 'senior|elder|older adult'],
    ['ride|rides|bus|bus pass|bus card|transportation|transporte|pasaje', 'transport|transit|bus pass|bus card|bus fare'],
    ['domestic violence|violencia domestica', 'domestic violence|domestic abuse'],
    ['reentry|re entry|prison|jail|parole|carcel|prision', 'reentry|re entry|incarcerat|parole'],
];

/** Words that say someone is looking, not what for. */
const fillerWords = new Set(('a an and at by for from get find free help assistance i in looking me my near nearby need needs of or service services some someone the to want where with '
    + 'ayuda asistencia busco cerca con de del donde el en gratis gratuito gratuita la las lo los mi necesito o para por quiero servicio servicios un una y').split(' '));

/** Character folding for listing text, applied the same way here and in the API's SQL. */
export const searchFold = { from: 'áéíóúüñ.,;:()/–—-', to: 'aeiouun'.padEnd(17) } as const;
/** HUD counseling listings use this phrase to say what they do not offer. */
export const searchDisclaimer = 'available shelter beds or rental funding';

const fold = (text: string) => [...text].map(character => {
    const index = searchFold.from.indexOf(character);
    return index < 0 ? character : searchFold.to[index];
}).join('');
const key = (words: readonly string[]) => fold(words.join(' ').normalize('NFC')).replace(/[^a-z0-9]+/g, ' ').trim();

const listedWords = new Map(everydayWords.flatMap(([typed, listed]) => typed.split('|').map(phrase =>
    [phrase, [...new Set([...listed.split('|').map(word => word.replace('_', ' ')), `${phrase} `])]] as const)));
const longestPhrase = Math.max(...[...listedWords.keys()].map(phrase => phrase.split(' ').length));

/**
 * What a listing must contain to match a search: every term, in any order. `text` may appear
 * anywhere, such as in part of a name. `wordStarts` needs one of its entries to start a word.
 */
export type SearchTerm = { text: string } | { wordStarts: readonly string[] };

export const directorySearchTerms = (search: string): SearchTerm[] => {
    const words = search.toLowerCase().split(/[\s,;:!?"“”¿¡()]+/).filter(Boolean);
    const terms: SearchTerm[] = [];
    const filler: SearchTerm[] = [];
    for (let index = 0; index < words.length;) {
        let length = Math.min(longestPhrase, words.length - index);
        while (length > 0 && !listedWords.has(key(words.slice(index, index + length)))) length--;
        if (length > 0) terms.push({ wordStarts: listedWords.get(key(words.slice(index, index + length)))! });
        else (fillerWords.has(key([words[index]!])) ? filler : terms).push({ text: words[index]! });
        index += Math.max(length, 1);
    }
    return terms.length > 0 ? terms : filler;
};

export const matchesDirectorySearch = (searchableText: string, search: string): boolean => {
    const folded = ` ${fold(searchableText.replaceAll(searchDisclaimer, ''))} `;
    return directorySearchTerms(search).every(term => 'text' in term
        ? searchableText.includes(term.text)
        : term.wordStarts.some(start => folded.includes(` ${start}`)));
};
