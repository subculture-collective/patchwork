import { XRPCError } from '@atproto/api';
import { describe, expect, it } from 'vitest';
import { toAtClientError } from './errors.js';

describe('OAuth error mapping', () => {
    it('maps account deactivation to a stable non-retryable denial', () => {
        const source = Object.assign(new Error('Account is deactivated.'), {
            code: 'ACCOUNT_DEACTIVATED',
        });

        expect(toAtClientError(source, 'callback failed')).toMatchObject({
            code: 'ACCOUNT_DEACTIVATED',
            message: 'This Patchwork account is deactivated.',
            retryable: false,
        });
    });

    it('maps stale callback state and denied authorization to stable codes', () => {
        expect(
            toAtClientError(new Error('OAuth state mismatch'), 'callback failed'),
        ).toMatchObject({ code: 'OAUTH_STATE_INVALID', retryable: false });
        expect(
            toAtClientError(
                Object.assign(new Error('access_denied'), { status: 400 }),
                'callback failed',
            ),
        ).toMatchObject({ code: 'OAUTH_DENIED', retryable: false });
    });
});

describe('record error mapping', () => {
    it.each([
        ['InvalidSwap', 'Record was at bafy-newer', 'REVISION_CONFLICT'],
        ['RecordNotFound', 'Could not locate record', 'NOT_FOUND'],
    ])('reads the XRPC name %s', (name, message, code) => {
        expect(
            toAtClientError(new XRPCError(400, name, message), 'write failed'),
        ).toMatchObject({ code, retryable: false });
    });
});
