import type { IncomingMessage, ServerResponse } from 'node:http';
import { AtClientError } from '@patchwork/at-client';
import { ZodError } from 'zod';
import type { AuthenticatedRequest } from './authenticated-request.js';
import type { ProviderLinkService } from '../provider-link-service.js';
import { readJsonBody } from './json-body.js';
import { PublicHttpError, writeJsonResponse, writePublicError } from './error-response.js';

/** Links that let a provider confirm or correct a listing. Opening and answering one need no account. */
export function createProviderLinkHandler(
    service: ProviderLinkService,
    authenticate: (request: IncomingMessage) => Promise<AuthenticatedRequest>,
) {
    const did = async (request: IncomingMessage) => (await authenticate(request)).principal.did;
    const body = (request: IncomingMessage) => readJsonBody(request, 16384);
    const operations: Record<string, (request: IncomingMessage, url: URL) => Promise<unknown>> = {
        'GET /resource-corrections/links': async (request, url) => service.list(await did(request), url.searchParams.get('resourceUri') ?? ''),
        'POST /resource-corrections/links': async request => service.create(await did(request), await body(request)),
        'POST /resource-corrections/links/revoke': async request => service.revoke(await did(request), await body(request)),
        'POST /resource-corrections/links/open': async request => service.open(await body(request)),
        'POST /resource-corrections/links/answer': async request => service.answer(await body(request)),
    };
    const paths = new Set(Object.keys(operations).map(key => key.split(' ')[1]!));
    return (request: IncomingMessage, response: ServerResponse, url: URL): boolean => {
        if (!paths.has(url.pathname)) return false;
        response.setHeader('cache-control', 'no-store');
        response.setHeader('referrer-policy', 'no-referrer');
        const operation = operations[`${request.method} ${url.pathname}`];
        if (!operation) {
            writeJsonResponse(response, 405, { error: { code: 'METHOD_NOT_ALLOWED', message: 'Unsupported listing link operation.' } });
            return true;
        }
        void operation(request, url).then(
            result => writeJsonResponse(response, 200, result),
            (error: unknown) => writePublicError(response,
                error instanceof ZodError ? new PublicHttpError(400, 'INVALID_LISTING_DETAILS', 'Check the details and try again.')
                : error instanceof AtClientError ? new PublicHttpError(401, error.code, 'Sign in again to continue.')
                : error),
        );
        return true;
    };
}
