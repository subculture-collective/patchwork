import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { Pool } from 'pg';
import { z } from 'zod';
import { directoryFromLegacyProfile, eligibilityRuleSchema, resourceDirectorySchema, resourceServiceProfileSchema,
    type ResourceDirectory, type ResourceEvidence } from '@patchwork/shared';
import { directoryCollectorSchema, persistResourceDirectory, type DirectoryCollector } from './resource-directory-store.js';

/** A check lasts as long as a provider's own confirmation (provider-resource-profile.ts). */
const CONFIRMATION_DAYS = 30;
const facts = ['delivery', 'hours', 'serviceArea', 'eligibilityNotes', 'cost', 'languages', 'accessibility',
    'documents', 'appointment', 'applicationUrl'] as const;
type Fact = typeof facts[number];

const cited = { sourceUrl: z.string().url().refine(value => value.startsWith('https://')), excerpt: z.string().trim().min(1).max(800) };
const { evidence: _evidence, ...rule } = eligibilityRuleSchema.shape;
// serviceIntakeGraph applies the contract's check that value and operator match the question.
const citedRule = z.object({ ...rule, ...cited }).strict();
const entrySchema = z.object({
    resourceUri: z.string().min(1).max(500),
    organizationName: z.string().trim().min(1).max(160),
    service: resourceServiceProfileSchema.pick({ id: true, name: true }),
    // When someone read the provider's pages. A later automated download never replaces it.
    checkedAt: z.string().datetime(),
    facts: z.partialRecord(z.enum(facts), z.object({ value: z.unknown(), ...cited }).strict()),
    eligibility: z.array(citedRule).max(30).default([]),
    // Every fact is either cited or listed here, so a gap is recorded instead of overlooked.
    notStated: z.array(z.enum(facts)),
}).strict().superRefine((entry, ctx) => {
    for (const fact of facts) {
        if ((fact in entry.facts) === entry.notStated.includes(fact))
            ctx.addIssue({ code: 'custom', message: `${entry.service.id}: cite ${fact} or list it as not stated, not both.` });
    }
});
export const serviceIntakeSchema = z.object({ version: z.literal(1), services: z.array(entrySchema).min(1).max(100) }).strict()
    .refine(value => new Set(value.services.map(entry => `${entry.resourceUri} ${entry.service.id}`)).size === value.services.length,
        'Each listing and service can appear once.');
export type ServiceIntakeEntry = z.infer<typeof serviceIntakeSchema>['services'][number];

/**
 * Turns checked provider statements into pending evidence for the listing. It reuses the legacy
 * identities so the listing link and the reviewer independence check apply unchanged. Assertion IDs
 * carry the check time, so a later check adds evidence and never rewrites an earlier one.
 */
export function serviceIntakeGraph(entry: ServiceIntakeEntry, resourceName: string): ResourceDirectory {
    const evidence = (sourceUrl: string): ResourceEvidence => ({ sourceUrl, sourceName: entry.organizationName, confirmedAt: entry.checkedAt,
        expiresAt: new Date(Date.parse(entry.checkedAt) + CONFIRMATION_DAYS * 86_400_000).toISOString(), reviewStatus: 'pending' });
    const excerpts = new Map<string, string>();
    const sourceIdsByUrl = new Map<string, string>();
    const cite = (key: string, source: { sourceUrl: string; excerpt: string }) => {
        excerpts.set(key, source.excerpt);
        sourceIdsByUrl.set(source.sourceUrl, `provider-site:${new URL(source.sourceUrl).hostname}`);
        return evidence(source.sourceUrl);
    };
    const graph = directoryFromLegacyProfile({
        resourceUri: entry.resourceUri, resourceName, observedAt: entry.checkedAt, sourceIdsByUrl,
        profile: { version: 1, organizationName: entry.organizationName, services: [{
            ...entry.service,
            ...Object.fromEntries((Object.entries(entry.facts) as [Fact, { value: unknown; sourceUrl: string; excerpt: string }][])
                .map(([key, fact]) => [key, { value: fact.value, evidence: cite(key, fact) }])),
            eligibility: entry.eligibility.map(({ sourceUrl, excerpt, ...rule }, index) =>
                ({ ...rule, evidence: cite(`eligibility:${index}`, { sourceUrl, excerpt }) })),
        }] },
    });
    return resourceDirectorySchema.parse({ ...graph, assertions: graph.assertions.map(assertion => ({
        ...assertion, id: `${assertion.id}:checked:${entry.checkedAt}`,
        evidence: { ...assertion.evidence, excerpt: excerpts.get(assertion.id.slice(assertion.subjectId.length + 1)) },
    })) });
}

/** Additive and replay-safe. Each service is atomic; nothing is published or edited. Without a collector this only previews. */
export async function importServiceIntake(pool: Pool, input: unknown, collectedBy?: DirectoryCollector) {
    const intake = serviceIntakeSchema.parse(input);
    const listings = new Map((await pool.query<{ resource_uri: string; name: string | null }>(
        `SELECT resource_uri,source_snapshot->>'name' AS name FROM public_resource_listings WHERE resource_uri=ANY($1::text[])`,
        [intake.services.map(entry => entry.resourceUri)])).rows.map(row => [row.resource_uri, row.name]));
    const graphs = intake.services.map(entry => {
        if (!listings.has(entry.resourceUri)) throw new Error(`No public listing for ${entry.resourceUri}.`);
        return { entry, graph: serviceIntakeGraph(entry, listings.get(entry.resourceUri) || 'Imported public resource') };
    });
    const services = [];
    for (const { entry, graph } of graphs) {
        const result = collectedBy ? await persistResourceDirectory(pool, graph, collectedBy) : undefined;
        services.push({ resourceUri: entry.resourceUri, serviceId: graph.services[0]!.id, evidence: graph.assertions.length,
            notStated: entry.notStated, ...(result ?? { preview: true }) });
    }
    return { mode: collectedBy ? 'persist' : 'preview', services };
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
    let pool: Pool | undefined;
    try {
        const [file, mode = '--mode=preview', collector, ...rest] = process.argv.slice(2);
        const persist = mode === '--mode=persist';
        const who = /^--collected-by=(.+)$/.exec(collector ?? '')?.[1];
        if (!file?.startsWith('--file=') || !(persist ? who : mode === '--mode=preview' && !collector) || rest.length)
            throw new Error('Use --file=<path> [--mode=preview], or --file=<path> --mode=persist --collected-by=<account DID or source name>.');
        const collectedBy = who && directoryCollectorSchema.safeParse(who.startsWith('did:') ? { did: who } : { source: who });
        if (collectedBy && !collectedBy.success) throw new Error('--collected-by takes an account DID or a source name such as claude-agent.');
        if (!process.env.API_DATABASE_URL) throw new Error('API_DATABASE_URL is required.');
        const input: unknown = JSON.parse(await readFile(file.slice('--file='.length), 'utf8'));
        pool = new Pool({ connectionString: process.env.API_DATABASE_URL });
        console.log(JSON.stringify(await importServiceIntake(pool, input, collectedBy ? collectedBy.data : undefined), null, 2));
    } catch (error) {
        console.error(error instanceof Error ? error.message : 'Service intake failed.');
        process.exitCode = 1;
    } finally { await pool?.end(); }
}
