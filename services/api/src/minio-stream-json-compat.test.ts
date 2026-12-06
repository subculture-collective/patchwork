import { createRequire } from 'node:module';
import { Readable } from 'node:stream';
import * as minio from 'minio';
import { describe, expect, it } from 'vitest';

const require = createRequire(import.meta.url);

describe('MinIO stream-json compatibility', () => {
    it('loads MinIO against the patched stream-json and keeps its JSONL item shape', async () => {
        expect(minio.NotificationPoller).toBeTypeOf('function');
        expect(require('stream-json/package.json').version).toBe('3.9.0');
        const parser = require('stream-json/jsonl/Parser.js') as { make(): NodeJS.ReadWriteStream };
        const items: unknown[] = [];
        for await (const item of Readable.from(['{"Records":[{"s3":{"object":{"key":"a"}}}]}\n{"Rec', 'ords":null}\n'])
            .pipe(parser.make())) items.push(item);
        expect(items).toEqual([
            { key: 0, value: { Records: [{ s3: { object: { key: 'a' } } }] } },
            { key: 1, value: { Records: null } },
        ]);
    });
});
