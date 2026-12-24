import { readFileSync, readdirSync } from 'node:fs';
import { NOTIFICATION_TYPES } from '@patchwork/shared';
import { describe, expect, it } from 'vitest';
import { phoneNotificationCopy } from './durable-notification-service.js';

const source = (path: string) => readFileSync(new URL(path, import.meta.url), 'utf8');

describe('text on phones', () => {
    it('never repeats text from the database that it does not know', () => {
        for (const type of NOTIFICATION_TYPES) {
            for (const language of ['en', 'es', 'canary-language']) {
                expect(JSON.stringify(phoneNotificationCopy(type, language, 'canary-title'))).not.toContain('canary');
            }
        }
        expect(phoneNotificationCopy('offer_received', 'en', 'canary-title').title).toBe('Patchwork');
    });

    it('says in both languages what browser push says', () => {
        expect(phoneNotificationCopy('message_received', 'en', 'New message'))
            .toEqual({ title: 'New message', body: 'Open Patchwork to read a new message.' });
        expect(phoneNotificationCopy('message_received', 'es', 'New message').title).not.toBe('New message');
    });

    it('uses only text that the migrations and services already queue', () => {
        const migrations = new URL('./db/migrations/', import.meta.url);
        const producers = [
            ...readdirSync(migrations).filter(name => name.endsWith('.sql')).map(name => source(`./db/migrations/${name}`)),
            ...['coordination-scheduling-service.ts', 'durable-chat-service.ts', 'durable-group-service.ts',
                'saved-discovery-service.ts', 'payments/payment-notifications.ts'].map(name => source(`./${name}`)),
        ].join('\n');
        const service = source('./durable-notification-service.ts');
        const map = service.slice(service.indexOf('const phoneCopyByEnglishTitle'), service.indexOf('export const phoneNotificationCopy'));
        const entries = [...map.matchAll(/\['(.+?)', '(.+)'\],/gu)];
        expect(entries.length).toBeGreaterThan(30);
        const elsewhere = producers + service.replace(map, '');
        for (const [, title, body] of entries) {
            expect(elsewhere, title).toContain(title);
            expect(elsewhere, title).toContain(body);
        }
    });
});
