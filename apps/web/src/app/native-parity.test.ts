import { readFileSync, readdirSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { appRoutes } from './routes';

const root = new URL('../../../../', import.meta.url);
const read = (path: string) => readFileSync(new URL(path, root), 'utf8');
const paths = (text: string) => text.match(/(?<=^|\s)\/[\w.:/-]*/g) ?? [];
const fileNames = (path: string) =>
    new Set(
        readdirSync(new URL(path, root), { recursive: true }).map((file) =>
            String(file).split('/').pop(),
        ),
    );

const webPages = [
    ...appRoutes,
    ...[...read('apps/web/src/App.tsx').matchAll(/pathname === '([^']+)'/g)].map((match) => match[1]!),
];
const [writes = '', reads = ''] = read('docs/architecture/command-ownership.md').split('## Read-only');
const apiPaths = [
    ...writes.split('\n').filter((line) => line.startsWith('| /')).flatMap((line) => paths(line.split('|')[1]!)),
    ...reads.split('\n').filter((line) => line.startsWith('- /')).flatMap((line) => paths(line.slice(1))),
];

function check(register: string, pages: readonly string[], api: readonly string[]) {
    const problems: string[] = [];
    const listed = { page: new Set<string>(), path: new Set<string>() };
    const files = { iOS: fileNames('apps/ios'), Android: fileNames('apps/android/app/src') };
    const rows = register.split('\n').filter((line) => line.startsWith('| ')).slice(2);
    for (const row of rows) {
        const [feature, page = '', path = '', ios = '', android = '', notes = ''] =
            row.slice(1, -1).split('|').map((cell) => cell.trim());
        if (feature?.startsWith('**')) continue;
        paths(page).forEach((item) => listed.page.add(item));
        paths(path).forEach((item) => listed.path.add(item));
        for (const [app, status] of [['iOS', ios], ['Android', android]] as const) {
            const done = /^done: (\S+), (\S+)$/.exec(status);
            if (done) {
                for (const file of done.slice(1)) {
                    if (!files[app].has(file)) problems.push(`${feature}: ${app} has no file ${file}`);
                }
            } else if (status === 'web' ? !notes : !/^#\d+$/.test(status)) {
                problems.push(`${feature}: ${app} needs an issue, a finished screen and test, or a reason to stay on the web`);
            }
        }
    }
    for (const [kind, known] of [['page', pages], ['path', api]] as const) {
        for (const item of new Set(known)) if (!listed[kind].has(item)) problems.push(`no row for web ${kind} ${item}`);
        for (const item of listed[kind]) if (!known.includes(item)) problems.push(`unknown web ${kind} ${item}`);
    }
    return problems;
}

const register = read('docs/product/native-parity.md');

describe('native parity register', () => {
    it('has a decision about both apps for every web page and API path', () => {
        expect(webPages.length).toBeGreaterThan(25);
        expect(apiPaths.length).toBeGreaterThan(100);
        expect(check(register, webPages, apiPaths)).toEqual([]);
    });

    it('reports a new page, a new path, a removed one and an empty decision', () => {
        expect(check(register, [...webPages, '/new-page'], [...apiPaths, '/new/path'])).toEqual([
            'no row for web page /new-page',
            'no row for web path /new/path',
        ]);
        expect(check(register, webPages.filter((page) => page !== '/groups'), apiPaths)).toEqual([
            'unknown web page /groups',
        ]);
        expect(check(`${register}| New feature | — | — | web | done: Missing.kt, MissingTest.kt | |\n`, webPages, apiPaths)).toEqual([
            'New feature: iOS needs an issue, a finished screen and test, or a reason to stay on the web',
            'New feature: Android has no file Missing.kt',
            'New feature: Android has no file MissingTest.kt',
        ]);
    });
});
