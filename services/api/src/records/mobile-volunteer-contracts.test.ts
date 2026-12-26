import { readFileSync } from 'node:fs';
import { VolunteerProfileRecordClient } from '@patchwork/at-client';
import { describe, expect, it } from 'vitest';
import { VolunteerProfileCommandService } from './volunteer-profile-command-service.js';

const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    '../../../../packages/mobile-contracts/fixtures/' + name + '.json', import.meta.url,
), 'utf8'));
const loaded = fixture('volunteer-profile');
const save = fixture('volunteer-profile-save');
const actor = 'did:example:mobile-fixture';

/** A repository holding the fixture record, refusing a stale write the way a PDS does. */
const service = () => {
    let stored = { cid: loaded.cid as string, value: loaded.record as unknown };
    let privateProfile = loaded.privateProfile;
    const client = new VolunteerProfileRecordClient({
        did: actor,
        createRecord: async () => { throw new Error('unused'); },
        getRecord: async () => ({ uri: loaded.uri, ...stored }),
        putRecord: async input => {
            if (input.swapRecord !== stored.cid) {
                throw Object.assign(new Error('Record was at ' + stored.cid), { status: 400, error: 'InvalidSwap' });
            }
            stored = { cid: 'bafy-fictional-profile-2', value: input.record };
            return { uri: loaded.uri, cid: stored.cid };
        },
        deleteRecord: async () => undefined,
    });
    return new VolunteerProfileCommandService(async () => client, {
        get: async () => privateProfile,
        put: async (_, value) => { privateProfile = value; },
        delete: async () => undefined,
    });
};

describe('mobile volunteer profile contracts', () => {
    it('reads the profile the native apps decode', async () => {
        expect(await service().get('session', actor, loaded.uri)).toEqual(loaded);
    });

    it('accepts the body the native apps send and refuses it once stale', async () => {
        const commands = service();
        const now = new Date('2026-07-10T13:00:00.000Z');
        // The server rounds the position to the stated 28 km before it writes the public record.
        const serviceArea = { ...save.profile.serviceArea, latitude: 41.8739, longitude: -87.741 };
        expect(await commands.update('session', actor, save, now)).toEqual({
            uri: loaded.uri,
            cid: 'bafy-fictional-profile-2',
            record: { ...loaded.record, ...save.profile, serviceArea, updatedAt: now.toISOString() },
            privateProfile: save.privateProfile,
        });
        const { code, message, retryable } = fixture('volunteer-profile-conflict').error;
        await expect(commands.update('session', actor, save, now))
            .rejects.toMatchObject({ code, message, retryable });
    });
});
