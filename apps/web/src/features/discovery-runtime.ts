import type { ModerationMark } from '@patchwork/shared/client';
import type { FeedAidCard } from '../feed-ux';

export interface FeedRecordEnvelope {
    countyId?: string;
    postalCode?: string;
    aidPostUri: string;
    recipientDid: string;
    cid?: string;
    card: FeedAidCard;
    recordOrigin?: 'synthetic' | 'sourced-public' | 'visitor-created';
    moderationVisibility?: ModerationMark;
}
