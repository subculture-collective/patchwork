import { isBuiltin } from 'node:module';
import type { Plugin } from 'vite';

// Check resolved files before Rollup can discard unused re-exports.
export function clientBoundary(): Plugin {
    return {
        name: 'patchwork-client-boundary',
        enforce: 'pre',
        resolveId(source, importer) {
            if (isBuiltin(source) || /^(pg|postgres)(\/|$)/.test(source)) {
                this.error(`Server dependency ${source} imported by ${importer}`);
            }
        },
        load(id) {
            const file = id.split('?')[0];
            if (/\/(services\/|packages\/shared\/src\/(index|config|env-file|checkpoint)\.ts$)/.test(file)) {
                this.error(`Server dependency ${file} in client graph`);
            }
        },
    };
}
