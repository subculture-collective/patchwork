import type { ModerationMark } from '@patchwork/shared';
import type { Pool } from 'pg';

/** True for content no moderator delisted or suspended. Reports alone never set a mark. */
export const unmarked = (uri: string) =>
    `NOT EXISTS (SELECT 1 FROM moderation_queue_items mark WHERE mark.subject_uri = ${uri} AND mark.visibility <> 'visible')`;

/** True for content that may be opened at its own address by someone who does not own it. */
export const notSuspended = (uri: string) =>
    `NOT EXISTS (SELECT 1 FROM moderation_queue_items mark WHERE mark.subject_uri = ${uri} AND mark.visibility = 'suspended')`;

/**
 * The mark on content opened at its own address, and whether that hides it from this viewer.
 * The owner is the account in the address, or an owner or admin of the organization whose claim
 * on the public listing was approved, since they edit it. A signed-out viewer never owns anything.
 */
export async function markAtAddress(client: Pick<Pool, 'query'>, uri: string, viewerDid?: string): Promise<{ mark?: ModerationMark; hidden: boolean }> {
    const result = await client.query<{ visibility: ModerationMark; owned: boolean }>(
        `SELECT m.visibility, $2::text IS NOT NULL AND (split_part(m.subject_uri, '/', 3) = $2 OR EXISTS (
                SELECT 1 FROM public_resource_listings l
                JOIN organization_memberships o ON o.organization_id = l.claimed_by_organization_id
                WHERE l.resource_uri = m.subject_uri AND o.member_did = $2
                  AND o.status = 'active' AND o.role IN ('owner', 'admin'))) AS owned
         FROM moderation_queue_items m WHERE m.subject_uri = $1 AND m.visibility <> 'visible'`,
        [uri, viewerDid ?? null]);
    const row = result.rows[0];
    return row ? { mark: row.visibility, hidden: row.visibility === 'suspended' && !row.owned } : { hidden: false };
}
