import { useCallback, useEffect, useState, type FormEvent } from 'react';
import { placePath } from '@patchwork/shared/client';
import { Button } from '../components/Button';
import { TextLink } from '../components/TextLink';
import { answerProviderLinkViaApi, openProviderLinkViaApi, type OpenedProviderLink } from '../features/api-client';
import { CorrectionStatus } from '../features/resource-corrections';
import { useLocale } from '../i18n';

/** The token sits after the # so that it never reaches a server log, a referrer or analytics. */
const readToken = () => {
    const token = new URLSearchParams(window.location.hash.slice(1)).get('token') ?? '';
    return /^[a-f0-9]{64}$/.test(token) ? token : undefined;
};

/** Where a provider without an account checks one listing. */
export function ConfirmListingRoute() {
    const { t, fmt } = useLocale();
    const [token] = useState(readToken);
    const [link, setLink] = useState<OpenedProviderLink>();
    const [error, setError] = useState(token ? '' : 'unavailable');
    const [busy, setBusy] = useState(false);
    const [result, setResult] = useState<'confirmed' | 'sent'>();
    const load = useCallback(async () => {
        if (!token) return;
        const opened = await openProviderLinkViaApi(token);
        if (opened.ok) { setLink(opened.data); setError(''); }
        else setError(opened.code === 'LINK_UNAVAILABLE' ? 'unavailable' : 'failed');
    }, [token]);
    useEffect(() => { void load(); }, [load]);

    const send = async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        if (busy || !link || !token) return;
        const data = new FormData(event.currentTarget);
        const field = (name: string) => String(data.get(name) ?? '').trim();
        setBusy(true);
        setError('');
        const sent = await answerProviderLinkViaApi({
            token, seen: link.details, note: field('note') || undefined,
            details: { name: field('name'), openHours: field('openHours'), eligibilityNotes: field('eligibilityNotes'), url: field('url'), phone: field('phone') },
        });
        setBusy(false);
        if (sent.ok) { setResult(sent.data); void load(); }
        else setError(sent.code === 'LISTING_CHANGED' ? 'changed' : sent.code === 'LINK_UNAVAILABLE' ? 'unavailable' : 'notSent');
    };

    const details = link?.details;
    const page = link && placePath(link.resourceUri);
    const alert = error && error !== 'unavailable' && <div role='alert' className='space-y-2'>
        <p>{t(`confirmListing.${error}`)}</p>
        {error !== 'notSent' && <Button variant='secondary' onClick={() => void load()}>{t('common.retry')}</Button>}
    </div>;
    return <article className='mx-auto max-w-3xl space-y-4'>
        <h1 className='mh-route-title'>{details?.name ? t('confirmListing.title', { name: details.name }) : t('route.confirmListing')}</h1>
        {error === 'unavailable' ? <p role='alert'>{t('confirmListing.unavailable')}</p>
            : !link || !details ? alert || <p role='status'>{t('confirmListing.loading')}</p>
            : <>
                {result && <p role='status' className='font-bold'>{t(`confirmListing.${result}`)}</p>}
                {link.correction ? <>
                    <p>{t('confirmListing.decision')}</p>
                    <CorrectionStatus correction={link.correction} receipt={token} onRefresh={() => void load()} />
                </> : !result && <>
                    <p>{t('confirmListing.intro')}</p>
                    {link.confirmedAt && <p>{t('confirmListing.earlier', { date: fmt.shortDate(link.confirmedAt) })}</p>}
                    <form key={JSON.stringify(details)} className='space-y-4' onSubmit={event => void send(event)}>
                        <label className='block'>{t('corrections.fields.name')}
                            <input name='name' className='mh-input block w-full px-3 py-2' required maxLength={120} defaultValue={details.name ?? ''} /></label>
                        <label className='block'>{t('confirmListing.hours')}
                            <textarea name='openHours' className='mh-input block w-full px-3 py-2' required maxLength={200} rows={2} defaultValue={details.openHours ?? ''} aria-describedby='confirm-hours-help' /></label>
                        <p id='confirm-hours-help' className='text-sm'>{t('confirmListing.hoursHelp')}</p>
                        <label className='block'>{t('confirmListing.requirements')}
                            <textarea name='eligibilityNotes' className='mh-input block w-full px-3 py-2' required={Boolean(details.eligibilityNotes)} maxLength={500} rows={3} defaultValue={details.eligibilityNotes ?? ''} /></label>
                        <label className='block'>{t('confirmListing.phone')}
                            <input name='phone' type='tel' className='mh-input block w-full px-3 py-2' maxLength={32} defaultValue={details.phone ?? ''} /></label>
                        <label className='block'>{t('corrections.fields.url')}
                            <input name='url' type='url' className='mh-input block w-full px-3 py-2' required maxLength={2000} defaultValue={details.url ?? ''} /></label>
                        <p>{details.streetAddress ? t('confirmListing.address', { address: details.streetAddress }) : t('confirmListing.noAddress')} {t('confirmListing.addressHelp')}</p>
                        <label className='block'>{t('confirmListing.note')}
                            <textarea name='note' className='mh-input block w-full px-3 py-2' maxLength={2000} rows={3} aria-describedby='confirm-note-help' /></label>
                        <p id='confirm-note-help' className='text-sm'>{t('confirmListing.noteHelp')}</p>
                        {alert}
                        <Button type='submit' disabled={busy}>{t('confirmListing.send')}</Button>
                    </form>
                </>}
                {page && <p><TextLink href={page}>{t('confirmListing.view')}</TextLink></p>}
            </>}
    </article>;
}
