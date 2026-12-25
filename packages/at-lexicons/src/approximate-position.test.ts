import { describe, expect, it } from 'vitest';
import { approximatePosition } from './approximate-position.js';
import { encodeAidPostForAt, encodeDirectoryResourceForAt, encodeVolunteerProfileForAt } from './validators.js';

const kmApart = (a: { latitude: number; longitude: number }, b: { latitude: number; longitude: number }) => {
    const radians = Math.PI / 180;
    return Math.hypot((a.latitude - b.latitude) * 111,
        (a.longitude - b.longitude) * 111 * Math.cos(a.latitude * radians));
};

describe('approximatePosition', () => {
    it('gives the same answer when it is applied again, and stays within the stated precision', () => {
        for (let latitude = -90; latitude <= 90; latitude += 1.2347) {
            for (let longitude = -180; longitude <= 180; longitude += 7.7713) {
                for (const precisionKm of [1, 1.234, 2.5, 50]) {
                    const once = approximatePosition(latitude, longitude, precisionKm);
                    expect(approximatePosition(once.latitude, once.longitude, once.precisionKm)).toEqual(once);
                    expect(kmApart({ latitude, longitude }, once)).toBeLessThan(precisionKm);
                }
            }
        }
    });

    it('stays on the globe', () => {
        expect(approximatePosition(90, 180, 50)).toEqual({ latitude: 90, longitude: 180, precisionKm: 50 });
        expect(approximatePosition(-90, -180, 50)).toEqual({ latitude: -90, longitude: -180, precisionKm: 50 });
    });

    it('gives neighbours the same position', () => {
        const home = approximatePosition(41.8811, -87.6298, 1);
        expect(approximatePosition(41.8847, -87.6345, 1)).toEqual(home);
        expect(home).toEqual({ latitude: 41.8829, longitude: -87.6324, precisionKm: 1 });
    });
});

describe('records written to a public repository', () => {
    const typed = { latitude: 41.878113, longitude: -87.629799, precisionKm: 1 };
    const rounded = approximatePosition(typed.latitude, typed.longitude, typed.precisionKm);
    const position = {
        latitudeE6: Math.round(rounded.latitude * 1e6),
        longitudeE6: Math.round(rounded.longitude * 1e6),
        precisionMeters: 1000,
    };
    const createdAt = '2026-12-25T12:00:00.000Z';

    it('hold the rounded position of a listing', () => {
        expect(encodeDirectoryResourceForAt({
            $type: 'app.patchwork.directory.resource', version: '1.1.0', name: 'Fictional repair table',
            category: 'other', serviceArea: 'Chicago', contact: { phone: '312-555-0100' },
            verificationStatus: 'unverified', location: { ...typed, areaLabel: 'Chicago' },
            operationalStatus: 'open', createdAt,
        }).location).toEqual({ ...position, areaLabel: 'Chicago' });
    });

    it('hold the rounded position of a request that names no ZIP code or county', () => {
        expect(encodeAidPostForAt({
            $type: 'app.patchwork.aid.post', version: '1.0.0', title: 'Fictional request', description: 'A ride',
            category: 'transport', urgency: 'low', status: 'open', location: { ...typed, countyId: undefined }, createdAt,
        }).location).toEqual(position);
    });

    it('hold the rounded position of a volunteer', () => {
        expect(encodeVolunteerProfileForAt({
            serviceArea: { ...typed, areaLabel: 'Chicago', noPermanentAddress: false },
        } as Parameters<typeof encodeVolunteerProfileForAt>[0]).serviceArea)
            .toEqual({ ...position, areaLabel: 'Chicago', noPermanentAddress: false });
    });
});
