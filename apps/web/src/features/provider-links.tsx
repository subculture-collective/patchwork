import { useState } from 'react';
import { Button } from '../components/Button';
import { useLocale } from '../i18n';
import { createProviderLinkViaApi, listProviderLinksViaApi, revokeProviderLinkViaApi, type ProviderLink } from './api-client';

/** For reviewers: a link that lets a provider check this listing without an account. Nothing is sent from here. */
export function ProviderLinks({ resourceUri }: { resourceUri: string }) {
    const { t, fmt } = useLocale();
    const [links, setLinks] = useState<ProviderLink[]>([]);
    const [created, setCreated] = useState('');
    const [message, setMessage] = useState('');
    const [busy, setBusy] = useState(false);
    const load = async () => {
        const result = await listProviderLinksViaApi(resourceUri);
        if (result.ok) setLinks(result.data);
        else setMessage(result.error);
    };
    const run = async (operation: () => Promise<{ ok: true } | { ok: false; error: string }>) => {
        if (busy) return;
        setBusy(true);
        setMessage('');
        const result = await operation();
        if (result.ok) await load();
        else setMessage(result.error);
        setBusy(false);
    };
    return <details className='py-3' onToggle={event => { if (event.currentTarget.open) void load(); }}>
        <summary>{t('providerLinks.title')}</summary>
        <p>{t('providerLinks.help')}</p>
        <form className='space-y-2 py-2' onSubmit={event => {
            event.preventDefault();
            const data = new FormData(event.currentTarget);
            setCreated('');
            void run(async () => {
                const result = await createProviderLinkViaApi({ resourceUri, recipient: String(data.get('recipient')), recipientUrl: String(data.get('recipientUrl')) });
                if (result.ok) setCreated(`${window.location.origin}/confirm-listing#token=${result.data}`);
                return result;
            });
        }}>
            <label className='block'>{t('providerLinks.recipient')}
                <input name='recipient' className='mh-input block w-full px-3 py-2' required minLength={3} maxLength={200} autoComplete='off' /></label>
            <label className='block'>{t('providerLinks.recipientUrl')}
                <input name='recipientUrl' type='url' className='mh-input block w-full px-3 py-2' required maxLength={2000} /></label>
            <Button type='submit' disabled={busy}>{t('providerLinks.create')}</Button>
        </form>
        {created && <div className='space-y-2 py-2'>
            <label className='block'>{t('providerLinks.created')}
                <input className='mh-input block w-full px-3 py-2' readOnly value={created} autoComplete='off' onFocus={event => event.target.select()} /></label>
            <Button variant='secondary' onClick={() => void navigator.clipboard.writeText(created).then(() => setMessage(t('place.copied')), () => setMessage(t('providerLinks.copyFailed')))}>{t('providerLinks.copy')}</Button>
        </div>}
        {message && <p role='status'>{message}</p>}
        <ul className='space-y-2'>
            {links.map(link => <li key={link.id} className='border-t py-2'>
                <p>{link.recipient} · {t(`providerLinks.status.${link.status}`)}</p>
                <p className='text-sm'>{t('providerLinks.dates', { created: fmt.shortDate(link.createdAt), expires: fmt.shortDate(link.expiresAt) })}</p>
                {['waiting', 'confirmed'].includes(link.status) && <Button variant='neutral' size='sm' disabled={busy} onClick={() => void run(() => revokeProviderLinkViaApi(link.id))}>{t('providerLinks.revoke')}</Button>}
            </li>)}
        </ul>
    </details>;
}
