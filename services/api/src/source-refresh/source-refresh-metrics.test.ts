import { readFileSync } from 'node:fs';
import { describe, expect, it, vi } from 'vitest';
import { renderEvidenceExpiryMetrics, sourceFamilies, sourceFamily } from './source-refresh-metrics.js';

describe('source evidence expiry metrics', () => {
    it('uses the reviewed source-policy families', () => {
        const policies = JSON.parse(readFileSync(new URL('../../../../docs/data/source-policies.json', import.meta.url), 'utf8'));
        expect([...sourceFamilies].sort()).toEqual(Object.keys(policies.families).sort());
        expect(['cpl', 'hrsa-national', 'vivery-network-140', 'hud-public-housing-authorities', 'idhs-family-community', 'wayside-cross']
            .map(sourceFamily)).toEqual(['cpl', 'hrsa', 'food-networks', 'hud-pha', 'idhs', 'provider-pages']);
    });

    it('sums expiring listings per family and reports every family', async () => {
        const query = vi.fn().mockResolvedValue({ rows: [
            { source_id: 'hrsa-national', listings: 2085 }, { source_id: 'hrsa', listings: 4 },
            { source_id: 'vivery-network-140', listings: 600 }, { source_id: 'food', listings: 419 },
        ] });
        const output = await renderEvidenceExpiryMetrics({ query } as never);
        expect(query.mock.calls[0]![0]).toContain('WHERE listed AND source_expires_at > NOW()');
        expect(query.mock.calls[0]![1]).toEqual([14]);
        const line = (family: string) => `patchwork_public_resource_evidence_expiring_listings{project="patchwork",service="api",family="${family}"}`;
        expect(output).toContain(`${line('hrsa')} 2089`);
        expect(output).toContain(`${line('food-networks')} 1019`);
        expect(output).toContain(`${line('cpl')} 0`);
        expect(output.split('\n').filter(row => row.startsWith('patchwork_'))).toHaveLength(sourceFamilies.length);
    });
});
