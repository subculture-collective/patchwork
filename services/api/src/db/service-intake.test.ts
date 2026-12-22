import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { currentDirectoryAssertion } from '@patchwork/shared';
import { serviceIntakeGraph, serviceIntakeSchema } from './service-intake.js';

const chicago = () => JSON.parse(readFileSync(new URL('./seed-data/service-intake-chicago-2026-12-21.json', import.meta.url), 'utf8'));

describe('service intake from provider pages', () => {
    it('turns the Chicago check into pending evidence with its source and wording', () => {
        const { services } = serviceIntakeSchema.parse(chicago());
        expect(services).toHaveLength(5);
        for (const entry of services) {
            const graph = serviceIntakeGraph(entry, 'Listing');
            expect(graph.assertions).toHaveLength(Object.keys(entry.facts).length + entry.eligibility.length);
            for (const assertion of graph.assertions) {
                expect(assertion.evidence).toMatchObject({ reviewState: 'pending', conflictState: 'none', confirmedAt: entry.checkedAt });
                expect(assertion.evidence.excerpt).toBeTruthy();
                expect(assertion.evidence.sourceId).toBe(`provider-site:${new URL(assertion.evidence.sourceUrl!).hostname}`);
                expect(currentDirectoryAssertion(assertion, new Date(entry.checkedAt))).toBe(false);
            }
        }
    });
    it('gives each fact its own wording and a 30-day expiry', () => {
        const entry = serviceIntakeSchema.parse(chicago()).services[2]!;
        const graph = serviceIntakeGraph(entry, 'Listing');
        const age = graph.assertions.find(item => item.field === 'eligibility')!;
        expect(age).toMatchObject({ value: [{ question: 'ageYears', operator: 'at-least', value: 18 }], evidence: { excerpt: 'Ages 18+' } });
        expect(graph.assertions.find(item => item.field === 'hours')!.evidence.excerpt).toBe(entry.facts.hours!.excerpt);
        expect(Date.parse(age.evidence.expiresAt!) - Date.parse(age.evidence.confirmedAt!)).toBe(30 * 86_400_000);
    });
    it('refuses facts that are missing, uncited or both cited and not stated', () => {
        const change = (edit: (entry: ReturnType<typeof chicago>['services'][number]) => void) => {
            const input = chicago();
            edit(input.services[0]);
            return () => serviceIntakeSchema.parse(input);
        };
        expect(change(entry => { entry.notStated = entry.notStated.filter((fact: string) => fact !== 'languages'); })).toThrow('languages');
        expect(change(entry => { entry.notStated.push('cost'); })).toThrow('cost');
        expect(change(entry => { delete entry.facts.cost.excerpt; })).toThrow();
        expect(change(entry => { entry.facts.cost.sourceUrl = 'http://careforreal.org/'; })).toThrow();
        expect(() => serviceIntakeSchema.parse({ version: 1, services: [chicago().services[0], chicago().services[0]] })).toThrow('once');
    });
});
