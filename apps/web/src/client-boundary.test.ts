import { resolve } from 'node:path';
import { build } from 'vite';
import { expect, it } from 'vitest';
import { clientBoundary } from '../client-boundary';

function bundle(source: string) {
    const entry = resolve('client-fixture.ts');
    return build({
        configFile: false,
        logLevel: 'silent',
        resolve: {
            alias: {
                '@patchwork/at-lexicons': resolve('packages/at-lexicons/src/validators.ts'),
            },
        },
        plugins: [
            clientBoundary(),
            {
                name: 'client-fixture',
                resolveId: id => id === entry ? entry : null,
                load: id => id === entry ? source : null,
            },
        ],
        build: { write: false, minify: false, rollupOptions: { input: entry } },
    });
}

it('rejects server configuration reached through a re-export', async () => {
    await expect(bundle("import './scripts/fixtures/server-barrel';"))
        .rejects.toThrow(/Server dependency .*shared\/src\/config.ts/);
});

it('rejects persistence imports', async () => {
    await expect(bundle("import 'pg';")).rejects.toThrow(/Server dependency pg/);
});

it('allows mobile, wire contracts and pure lexicon validators', async () => {
    await expect(bundle(`
        import './apps/mobile/src/index';
        import { resourceMapResponseSchema } from '@patchwork/shared/client';
        import { aidPostSchema } from '@patchwork/at-lexicons';
        console.log(resourceMapResponseSchema, aidPostSchema);
    `)).resolves.toBeDefined();
}, 30000);
