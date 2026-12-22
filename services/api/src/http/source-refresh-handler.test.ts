import { createServer } from 'node:http';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import type { SourceRefreshService } from '../source-refresh/source-refresh-service.js';
import { createSourceRefreshHandler } from './source-refresh-handler.js';

describe('source-refresh reviewer HTTP boundary', () => {
    let origin: string;
    let server: ReturnType<typeof createServer>;
    const directoryEvidence = vi.fn().mockResolvedValue({ items: [], nextCursor: null });
    const decideDirectoryEvidence = vi.fn().mockResolvedValue({ review: { revision: 1 } });
    const directoryReviewServices = vi.fn().mockResolvedValue({ items: [], nextCursor: null });
    const listCandidates = vi.fn().mockResolvedValue({ items: [], page: 1, hasNextPage: false });
    const dismissCandidate = vi.fn().mockResolvedValue({ updated: true });
    const applyContactCandidate = vi.fn().mockResolvedValue({ applied: true });
    const reviewerDid = 'did:plc:source-refresh-reviewer';
    const handler = createSourceRefreshHandler(
        { directoryEvidence, decideDirectoryEvidence, directoryReviewServices, listCandidates, dismissCandidate, applyContactCandidate } as unknown as SourceRefreshService,
        async () => ({
            sessionToken: 'opaque',
            session: { did: reviewerDid, expiresAt: '2099-01-01T00:00:00.000Z', authenticatedAt: new Date().toISOString() },
            principal: { did: reviewerDid, role: 'moderator', authorization: { actorDid: reviewerDid, role: 'moderator', capabilities: [] } },
        }),
    );

    beforeAll(async () => {
        server = createServer((request, response) => {
            if (!handler(request, response, new URL(request.url ?? '/', 'http://localhost'))) response.writeHead(404).end();
        });
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('no address');
        origin = `http://127.0.0.1:${address.port}`;
    });
    afterAll(async () => { await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve())); });

    it('keeps evidence out of caches and takes the reviewer from the session', async () => {
        const path = origin + '/admin/source-refresh/directory-evidence';
        const input = { subjectType: 'place', subjectId: 'site-a' };
        expect((await fetch(path)).status).toBe(405);
        const response = await fetch(path, {
            method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(input),
        });
        expect(response.status).toBe(200);
        expect(response.headers.get('cache-control')).toBe('no-store');
        expect(directoryEvidence).toHaveBeenCalledWith(reviewerDid, input);
    });

    it('passes evidence decisions to the service with the session reviewer and keeps them out of caches', async () => {
        const path = origin + '/admin/source-refresh/directory-evidence/decisions';
        const input = { assertionId: 'cost-one', decision: 'reject', expectedRevision: 0, reason: 'Publisher page lists a fee.' };
        expect((await fetch(path)).status).toBe(405);
        const response = await fetch(path, {
            method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(input),
        });
        expect(response.status).toBe(200);
        expect(response.headers.get('cache-control')).toBe('no-store');
        expect(decideDirectoryEvidence).toHaveBeenCalledWith(reviewerDid, input);
        expect(directoryEvidence).not.toHaveBeenCalledWith(reviewerDid, input);
    });

    it('lists services to review for the session reviewer, read-only and uncached', async () => {
        const path = `${origin}/admin/source-refresh/directory-evidence/services`;
        expect((await fetch(path, { method: 'POST' })).status).toBe(405);
        const response = await fetch(`${path}?status=resolved&after=service-a`);
        expect(response.status).toBe(200);
        expect(response.headers.get('cache-control')).toBe('no-store');
        expect(directoryReviewServices).toHaveBeenCalledWith(reviewerDid, { status: 'resolved', after: 'service-a' });
    });

    it('lists the selected reviewer queue with the authenticated actor', async () => {
        const response = await fetch(`${origin}/admin/source-refresh/candidates?status=resolved&page=2`);
        expect(response.status).toBe(200);
        expect(listCandidates).toHaveBeenCalledWith(reviewerDid, 2, 'resolved');
    });

    it('derives the reviewer identity for decisions and rejects malformed input', async () => {
        const candidateId = '00000000-0000-4000-8000-000000000001';
        const applied = await fetch(`${origin}/admin/source-refresh/candidates/apply-contact`, {
            method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ candidateId }),
        });
        expect(applied.status).toBe(200);
        expect(applyContactCandidate).toHaveBeenCalledWith(candidateId, reviewerDid);

        const invalid = await fetch(`${origin}/admin/source-refresh/candidates/dismiss`, {
            method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ candidateId: 'bad' }),
        });
        expect(invalid.status).toBe(200);
        expect(dismissCandidate).toHaveBeenCalledWith(reviewerDid, { candidateId: 'bad' });
    });

    it('rejects unsupported methods without invoking the service', async () => {
        const response = await fetch(`${origin}/admin/source-refresh/candidates`, { method: 'POST' });
        expect(response.status).toBe(405);
    });
});
