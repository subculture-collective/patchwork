import type { ModerationMark } from '@patchwork/shared/client';
import { useLocale } from '../i18n';
import { Banner } from './Banner';

/** What a moderator's mark means for whoever is looking. Only its owner ever receives a suspended item. */
export const ModerationNotice = ({ mark, owner = false }: { mark?: ModerationMark; owner?: boolean }) => {
    const { t } = useLocale();
    if (!mark) return null;
    return <Banner tone='warning' live='none'>
        {t(mark === 'suspended' ? 'moderationNotice.suspendedOwner'
            : owner ? 'moderationNotice.delistedOwner' : 'moderationNotice.delisted')}
    </Banner>;
};
