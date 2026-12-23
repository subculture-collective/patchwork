import { createHash, randomBytes } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import type { Pool, PoolClient } from 'pg';
import { z } from 'zod';
import { PublicHttpError } from './http/error-response.js';
import { shownListingDetails } from './listing-details.js';
import { listingPatchSchema, publicUrl } from './resource-correction-service.js';

const token = z.string().regex(/^[a-f0-9]{64}$/);
const shown = z.string().max(2000).nullable();
const seenSchema = z.object({ name: shown, openHours: shown, eligibilityNotes: shown, url: shown, phone: shown, streetAddress: shown }).strict();
type ListingDetails = z.infer<typeof seenSchema>;
const createSchema = z.object({ resourceUri: z.string().max(500), recipient: z.string().trim().min(3).max(200), recipientUrl: publicUrl }).strict();
const answerSchema = z.object({
    token,
    seen: seenSchema,
    details: z.object({
        name: z.string().trim().max(120), openHours: z.string().trim().max(200), eligibilityNotes: z.string().trim().max(500),
        url: z.string().trim().max(2000), phone: z.string().trim().max(32),
    }).strict(),
    note: z.string().trim().max(2000).optional(),
}).strict();

const hash = (value: string) => createHash('sha256').update(value).digest('hex');
const fail = (status: number, code: string, message: string): never => { throw new PublicHttpError(status, code, message); };
const unavailable = () => fail(404, 'LINK_UNAVAILABLE', 'This link has expired or was withdrawn.');

/** The parts the provider changed, in the form a reviewer applies them. */
const changesOf = (current: ListingDetails, sent: z.infer<typeof answerSchema>['details']) => {
    const patch: Record<string, unknown> = {};
    for (const key of ['name', 'openHours', 'eligibilityNotes'] as const) if (sent[key] !== (current[key] ?? '')) patch[key] = sent[key];
    if (sent.url !== (current.url ?? '') || sent.phone !== (current.phone ?? '')) {
        patch['contact'] = { url: sent.url, ...(sent.phone ? { phone: sent.phone } : {}) };
    }
    return Object.keys(patch).length ? listingPatchSchema.parse(patch) : undefined;
};

export class ProviderLinkService {
    constructor(private readonly pool: Pool) {}

    private async transaction<T>(operation: (client: PoolClient) => Promise<T>): Promise<T> {
        const client = await this.pool.connect();
        try { await client.query('BEGIN'); const result = await operation(client); await client.query('COMMIT'); return result; }
        catch (error) { await client.query('ROLLBACK'); throw error; }
        finally { client.release(); }
    }

    private async requireReviewer(client: Pick<PoolClient, 'query'>, did: string) {
        const role = await client.query("SELECT 1 FROM platform_roles WHERE did=$1 AND role IN ('moderator','admin','super_admin')", [did]);
        if (!role.rowCount) fail(403, 'REVIEWER_REQUIRED', 'A listing reviewer is required.');
    }

    private async audit(client: PoolClient, resourceUri: string, did: string | null, action: string, details: Record<string, unknown>) {
        await client.query('INSERT INTO public_resource_audit_events(resource_uri,actor_did,action,details) VALUES($1,$2,$3,$4)',
            [resourceUri, did, action, JSON.stringify(details)]);
    }

    /** Makes a link. The token is returned once, and nothing is sent to anyone. */
    async create(did: string, body: unknown) {
        const input = createSchema.parse(body);
        return this.transaction(async client => {
            await this.requireReviewer(client, did);
            const listing = await client.query('SELECT claimed_by_organization_id FROM public_resource_listings WHERE resource_uri=$1 AND listed', [input.resourceUri]);
            if (!listing.rowCount) fail(404, 'RESOURCE_NOT_FOUND', 'This public listing is unavailable.');
            if (listing.rows[0].claimed_by_organization_id) fail(409, 'RESOURCE_ALREADY_CLAIMED', 'An organization manages this listing itself.');
            const secret = randomBytes(32).toString('hex');
            const link = (await client.query(`INSERT INTO resource_provider_links(resource_uri,token_hash,recipient,recipient_url,created_by)
                VALUES($1,$2,$3,$4,$5) RETURNING id,expires_at`, [input.resourceUri, hash(secret), input.recipient, input.recipientUrl, did])).rows[0];
            await this.audit(client, input.resourceUri, did, 'provider-link-created', { linkId: link.id, recipientUrl: input.recipientUrl });
            return { id: link.id as string, token: secret, expiresAt: (link.expires_at as Date).toISOString() };
        });
    }

    async list(did: string, resourceUri: string) {
        await this.requireReviewer(this.pool, did);
        const links = await this.pool.query(`SELECT k.id,k.recipient,k.recipient_url AS "recipientUrl",k.created_at AS "createdAt",k.expires_at AS "expiresAt",
            CASE WHEN k.revoked_at IS NOT NULL THEN 'revoked' WHEN c.id IS NOT NULL THEN 'corrected'
                WHEN k.confirmed_at IS NOT NULL THEN 'confirmed' WHEN k.expires_at<=NOW() THEN 'expired' ELSE 'waiting' END AS status
            FROM resource_provider_links k LEFT JOIN resource_corrections c ON c.receipt_hash=k.token_hash
            WHERE k.resource_uri=$1 ORDER BY k.created_at DESC LIMIT 20`, [resourceUri]);
        return { links: links.rows };
    }

    async revoke(did: string, body: unknown) {
        const input = z.object({ id: z.string().uuid() }).strict().parse(body);
        return this.transaction(async client => {
            await this.requireReviewer(client, did);
            const link = await client.query('UPDATE resource_provider_links SET revoked_at=NOW() WHERE id=$1 AND revoked_at IS NULL RETURNING resource_uri', [input.id]);
            if (link.rowCount) await this.audit(client, link.rows[0].resource_uri, did, 'provider-link-revoked', { linkId: input.id });
            return { revoked: true };
        });
    }

    /** What the holder of a link sees: the listing as the public sees it, and the answer sent so far. */
    async open(body: unknown) {
        const input = z.object({ token }).strict().parse(body);
        const found = await this.pool.query(`SELECT k.resource_uri,k.confirmed_at,${shownListingDetails} AS details,
                CASE WHEN c.id IS NOT NULL THEN jsonb_build_object('id',c.id,'resource_uri',c.resource_uri,'explanation',c.explanation,
                    'status',c.status,'response',c.response,'revision',c.revision,'provider_answer',c.provider_answer) END AS correction
            FROM resource_provider_links k JOIN public_resource_listings l ON l.resource_uri=k.resource_uri
            JOIN indexer_directory_resource_projections p ON p.uri=l.resource_uri
            LEFT JOIN resource_corrections c ON c.receipt_hash=k.token_hash
            WHERE k.token_hash=$1 AND k.revoked_at IS NULL AND l.listed AND (k.expires_at>NOW() OR c.id IS NOT NULL)`, [hash(input.token)]);
        const row = found.rows[0] ?? unavailable();
        return {
            resourceUri: row.resource_uri as string, details: row.details as ListingDetails,
            confirmedAt: (row.confirmed_at as Date | null)?.toISOString() ?? null,
            correction: row.correction as Record<string, unknown> | null,
        };
    }

    /**
     * Unchanged details are recorded as confirmed. Anything else becomes a correction for a reviewer,
     * with the link's token as its receipt, so the link also shows the decision.
     */
    async answer(body: unknown) {
        const input = answerSchema.parse(body);
        const tokenHash = hash(input.token);
        return this.transaction(async client => {
            const link = (await client.query('SELECT id,resource_uri FROM resource_provider_links WHERE token_hash=$1 AND revoked_at IS NULL AND expires_at>NOW() FOR UPDATE',
                [tokenHash])).rows[0] ?? unavailable();
            const submissionHash = hash(JSON.stringify([input.seen, input.details, input.note ?? '']));
            const earlier = await client.query('SELECT submission_hash FROM resource_corrections WHERE receipt_hash=$1', [tokenHash]);
            if (earlier.rowCount) {
                if (earlier.rows[0].submission_hash !== submissionHash) fail(409, 'ALREADY_ANSWERED', 'Changes were already sent through this link.');
                return { result: 'sent' as const };
            }
            const current = (await client.query(`SELECT ${shownListingDetails} AS details FROM public_resource_listings l
                JOIN indexer_directory_resource_projections p ON p.uri=l.resource_uri
                WHERE l.resource_uri=$1 AND l.listed FOR UPDATE OF l,p`, [link.resource_uri])).rows[0]?.details as ListingDetails | undefined ?? unavailable();
            if (!isDeepStrictEqual(current, input.seen)) fail(409, 'LISTING_CHANGED', 'The listing changed while this page was open. Reload it and check again.');
            const patch = changesOf(current, input.details);
            if (!patch && !input.note) {
                await client.query('UPDATE public_resource_listings SET provider_confirmed_at=NOW(),provider_confirmed_details=$2 WHERE resource_uri=$1', [link.resource_uri, JSON.stringify(current)]);
                await client.query('UPDATE resource_provider_links SET confirmed_at=NOW() WHERE id=$1', [link.id]);
                await this.audit(client, link.resource_uri, null, 'provider-confirmed', { linkId: link.id });
                return { result: 'confirmed' as const };
            }
            const { contact, ...rest } = patch ?? {};
            // A note may say that something else is wrong, so only a plain set of changes confirms the rest.
            const providerAnswer = { ...(patch ? { patch } : {}), ...(input.note ? {} : {
                details: { ...current, ...rest, ...(contact ? { url: contact.url, phone: contact.phone ?? null } : {}) } }) };
            const correction = await client.query(`INSERT INTO resource_corrections(resource_uri,receipt_hash,submission_hash,category,explanation,provider_answer)
                VALUES($1,$2,$3,'other',$4,$5) RETURNING id`, [link.resource_uri, tokenHash, submissionHash, input.note ?? '', JSON.stringify(providerAnswer)]);
            await client.query("INSERT INTO resource_correction_events(correction_id,revision,action,details) VALUES($1,1,'submitted',$2)",
                [correction.rows[0].id, JSON.stringify({ linkId: link.id, explanation: input.note, ...providerAnswer })]);
            return { result: 'sent' as const };
        });
    }

    async retain(now = new Date()) {
        await this.pool.query("DELETE FROM resource_provider_links WHERE expires_at<=$1::timestamptz-INTERVAL '1 year'", [now]);
    }
}
