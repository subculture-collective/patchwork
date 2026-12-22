import { useEffect, useState } from 'react';
import { Button } from '../components/Button';
import { Surface } from '../components/Surface';
import { useLocale } from '../i18n';
import { fetchServicesToReview, type ServiceToReview } from './api-client';
import { ServiceEvidence } from './source-refresh-review';

/** Services with stored evidence that a reviewer still has to decide, or has decided. */
export function ServiceReview() {
    const { t, fmt } = useLocale();
    const [status, setStatus] = useState<'pending' | 'resolved'>('pending');
    const [items, setItems] = useState<ServiceToReview[]>([]);
    const [cursor, setCursor] = useState<string | null>(null);
    const [revision, setRevision] = useState(0);
    const [state, setState] = useState<'loading' | 'ready' | 'failed'>('loading');
    const load = async (after?: string) => {
        setState('loading');
        const result = await fetchServicesToReview(status, after);
        if (!result.ok) { setState('failed'); return; }
        setItems(current => after ? [...current, ...result.data.items] : result.data.items);
        if (!after) setRevision(value => value + 1);
        setCursor(result.data.nextCursor);
        setState('ready');
    };
    useEffect(() => { setItems([]); setCursor(null); void load(); }, [status]);
    return (
        <Surface title={t('serviceReview.title')}>
            <p className='text-sm text-mh-textMuted'>{t('serviceReview.help')}</p>
            <div className='mt-3 flex flex-wrap gap-2'>
                <label>
                    {t('serviceReview.show')}
                    <select className='mh-input ml-2' value={status} onChange={event => setStatus(event.target.value as typeof status)}>
                        <option value='pending'>{t('serviceReview.pending')}</option>
                        <option value='resolved'>{t('serviceReview.resolved')}</option>
                    </select>
                </label>
                <Button variant='neutral' disabled={state === 'loading'} onClick={() => void load()}>{t('serviceReview.refresh')}</Button>
            </div>
            {state === 'failed' && <p className='mt-3' role='alert'>{t('serviceReview.error')}</p>}
            {state === 'ready' && items.length === 0 && <p className='mt-3' role='status'>{t('serviceReview.empty')}</p>}
            <div className='mt-3 space-y-4'>
                {items.map(service => (
                    <article className='border-2 border-mh-border p-3' key={service.id}>
                        <h3 className='font-bold'>{service.organizationName ? `${service.organizationName} · ${service.name}` : service.name}</h3>
                        <p className='text-sm'>{t('serviceReview.expires', { date: fmt.longDate(service.expiresAt) })}</p>
                        {service.listing && (
                            <a className='mh-link text-sm' href={`/resources?resource=${encodeURIComponent(service.listing.resourceUri)}`}>
                                {t('serviceReview.listing', { name: service.listing.name ?? service.listing.resourceUri })}
                            </a>
                        )}
                        <ServiceEvidence key={revision} service={service} />
                    </article>
                ))}
            </div>
            {cursor && <Button className='mt-3' variant='neutral' disabled={state === 'loading'} onClick={() => void load(cursor)}>{t('sourceRefresh.evMore')}</Button>}
        </Surface>
    );
}
