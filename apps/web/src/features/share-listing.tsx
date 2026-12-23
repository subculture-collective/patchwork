import { useState } from 'react';
import { placePath } from '@patchwork/shared/client';
import { Button } from '../components/Button';
import { useLocale } from '../i18n';
import type { ResourceDetail } from '../resource-directory-ux';

/** Shares a link to one listing, and never the visitor's own search or area. */
export function ShareListing({ resource }: { resource: Pick<ResourceDetail, 'uri' | 'name'> }) {
    const { t } = useLocale();
    const [status, setStatus] = useState('');
    const page = placePath(resource.uri);
    const onPage = window.location.pathname === page;
    const share = async () => {
        const url = window.location.origin + (page ?? `/resources?resource=${encodeURIComponent(resource.uri)}`);
        setStatus('');
        try {
            if (navigator.share) await navigator.share({ title: resource.name, url });
            else {
                await navigator.clipboard.writeText(url);
                setStatus(t('place.copied'));
            }
        } catch (error) {
            // Closing the share menu is not a failure.
            if (!(error instanceof DOMException && error.name === 'AbortError')) setStatus(t('place.shareFailed', { url }));
        }
    };
    return <div className='flex flex-wrap items-center gap-2 print:hidden'>
        <Button variant='secondary' size='sm' onClick={() => void share()}>{t('place.share')}</Button>
        {onPage ? <Button variant='secondary' size='sm' onClick={() => window.print()}>{t('place.print')}</Button>
            : page && <a className='mh-button mh-button--secondary mh-button--sm' href={page}>{t('place.openPage')}</a>}
        <span className='text-sm break-all' role='status'>{status}</span>
    </div>;
}
