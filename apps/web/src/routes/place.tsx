import { useEffect, useState } from 'react';
import { placeResourceUri } from '@patchwork/shared/client';
import { Button } from '../components/Button';
import { TextLink } from '../components/TextLink';
import { fetchResourceViaApi } from '../features/api-client';
import { ResourceActions } from '../features/resource-actions';
import { useLocale } from '../i18n';
import { sourceCheckedDay, type ResourceDetail } from '../resource-directory-ux';

/** One public listing at its own address, for sharing, printing and search engines. */
export function PlaceRoute({ appTitle }: { appTitle: string }) {
    const { t, fmt } = useLocale();
    const uri = placeResourceUri(window.location.pathname)!;
    const [resource, setResource] = useState<ResourceDetail>();
    const [error, setError] = useState<'missing' | 'failed'>();
    const [retry, setRetry] = useState(0);
    useEffect(() => {
        const controller = new AbortController();
        setError(undefined);
        void fetchResourceViaApi(uri, controller.signal).then(result => {
            if (controller.signal.aborted) return;
            if (result.ok) setResource(result.data);
            else setError(result.code === 'NOT_FOUND' ? 'missing' : 'failed');
        });
        return () => controller.abort();
    }, [uri, retry]);
    useEffect(() => {
        if (resource) document.title = `${resource.name} · ${appTitle}`;
    }, [appTitle, resource]);
    const listing = resource?.publicListing;
    return <article className='mx-auto max-w-3xl space-y-4'>
        <p className='print:hidden'><TextLink href='/resources'>{t('place.back')}</TextLink></p>
        <h1 className='mh-route-title'>{resource?.name ?? t('route.place')}</h1>
        {error ? <div role='alert' className='space-y-2'>
            <p>{t(error === 'missing' ? 'place.missing' : 'mapExplorer.detailError')}</p>
            {error === 'failed' && <Button onClick={() => setRetry(value => value + 1)}>{t('common.retry')}</Button>}
        </div> : !resource ? <p role='status'>{t('mapExplorer.loading')}</p> : <>
            <p>{[resource.category === 'other' ? '' : t(`categories.${resource.category}`), resource.serviceArea].filter(Boolean).join(' · ')}</p>
            <h2 className='sr-only'>{t('resources.resourceDetailTitle')}</h2>
            <ResourceActions resource={resource} />
            {listing && <p className='text-sm'>{t('place.source', { name: listing.sourceName, date: fmt.shortDate(sourceCheckedDay(listing.sourceRetrievedAt)) })}</p>}
            <p className='hidden text-sm print:block'>{window.location.origin}{window.location.pathname}</p>
        </>}
    </article>;
}
