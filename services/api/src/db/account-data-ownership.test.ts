import { readdirSync, readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';

const root = new URL('../../../../', import.meta.url);
const register = readFileSync(new URL('docs/account-data-ownership.md', root), 'utf8');

function checkOwnership(sql: string, markdown: string) {
    const declared = new Set<string>();
    for (const line of markdown.split('\n').filter(line => line.startsWith('| ')).slice(2)) {
        const fields = line.split('|').slice(1, -1).map(value => value.trim());
        const [tables, , exported, , erasure] = fields;
        if (fields.length !== 6 || fields.some(value => !value)
            || !['selected', 'excluded'].includes(exported)
            || !['delete', 'partial', 'retain'].includes(erasure)) {
            throw new Error(`Incomplete ownership decision: ${line}`);
        }
        for (const table of tables.split(/,\s*/)) {
            if (declared.has(table)) throw new Error(`Duplicate owner: ${table}`);
            declared.add(table);
        }
    }

    // Static PostgreSQL DDL in service migrations. Keep shadow schemas distinct.
    const ddl = sql.replace(/--[^\n]*|\/\*[\s\S]*?\*\//g, ' ');
    const create = /\bcreate\s+(?:unlogged\s+)?table\s+(?:if\s+not\s+exists\s+)?((?:"[^"]+"|[\w$]+)(?:\s*\.\s*(?:"[^"]+"|[\w$]+))?)/gi;
    const missing = new Set<string>();
    for (const [, name] of ddl.matchAll(create)) {
        const table = name.replace(/"[^"]+"|[\w$]+/g, part =>
            part.startsWith('"') ? part.slice(1, -1) : part.toLowerCase())
            .replace(/\s*\.\s*/g, '.').replace(/^public\./, '');
        if (!declared.has(table)) missing.add(table);
    }
    if (missing.size) throw new Error(`Missing ownership: ${[...missing].join(', ')}`);
}

describe('account data ownership', () => {
    const fixture = 'CREATE UNLOGGED TABLE IF NOT EXISTS "public"."delivery_cache" (owner_did text);';
    const exemption = '| delivery_cache | Delivery | excluded | No cleanup | retain | Retry deduplication |';

    it('requires decisions for API and worker migration tables', () => {
        for (const path of ['api/src/db', 'indexer/src', 'moderation-worker/src']) {
            const dir = new URL(`services/${path}/migrations/`, root);
            const files = readdirSync(dir).filter(file => file.endsWith('.sql'));
            expect(files.length).toBeGreaterThan(0);
            checkOwnership(files.map(file => readFileSync(new URL(file, dir), 'utf8')).join('\n'), register);
        }
    });

    it('rejects an undeclared account-linked table', () => {
        expect(() => checkOwnership(fixture, register)).toThrow('Missing ownership: delivery_cache');
    });

    it('accepts a documented retention exemption', () => {
        expect(() => checkOwnership(fixture, register + '\n' + exemption)).not.toThrow();
    });

    it('rejects retention without a reason', () => {
        expect(() => checkOwnership(fixture, register + '\n' + exemption.replace('Retry deduplication', '')))
            .toThrow('Incomplete ownership decision');
    });
});
