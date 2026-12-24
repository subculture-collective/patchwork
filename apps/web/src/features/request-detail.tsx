import { lookupPostalArea, lookupCountyArea } from '@patchwork/at-lexicons';
import { useEffect, useRef, useState, type FormEvent } from 'react';
import { useAuth } from '../auth/AuthProvider';
import { useLocale } from '../i18n';
import { Badge } from '../components/Badge';
import { Button } from '../components/Button';
import { ModerationNotice } from '../components/ModerationNotice';
import {
    fetchAidPostViaApi,
    createCoordinationOfferViaApi,
} from './api-client';
import type { FeedRecordEnvelope } from './discovery-runtime';
import { RequestLifecycleActions } from './request-actions';
import { Surface } from '../components/Surface';

export function RequestDetail() {
    const { session } = useAuth();
    const { t, fmt } = useLocale();
    const uri = new URLSearchParams(window.location.search).get('uri') ?? '';
    const [record, setRecord] = useState<FeedRecordEnvelope>();
    const [error, setError] = useState('');
    const [loading, setLoading] = useState(true);
    const [copied, setCopied] = useState(false);
    const [profileRequired, setProfileRequired] = useState(false);
    const [note, setNote] = useState('');
    const [busy, setBusy] = useState(false);
    const [sent, setSent] = useState(false);
    const [reload, setReload] = useState(0);
    const command = useRef<{ note: string | null; key: string } | undefined>(
        undefined,
    );
    useEffect(() => {
        setRecord(undefined);
        setSent(false);
        command.current = undefined;
    }, [uri]);
    useEffect(() => {
        const controller = new AbortController();
        setError('');
        setLoading(true);
        void fetchAidPostViaApi(uri, controller.signal).then((result) => {
            if (controller.signal.aborted) return;
            setLoading(false);
            if (result.ok) setRecord(result.data);
            else setError(t('handoff.requestUnavailable'));
        });
        return () => controller.abort();
    }, [uri, reload, t]);
    const offer = async (event: FormEvent) => {
        event.preventDefault();
        if (
            busy ||
            sent ||
            !session ||
            !record ||
            record.recordOrigin === 'synthetic'
        )
            return;
        setBusy(true);
        setError('');
        const trimmed = note.trim() || null;
        if (command.current?.note !== trimmed)
            command.current = { note: trimmed, key: crypto.randomUUID() };
        const result = await createCoordinationOfferViaApi(
            { requestUri: uri, note: trimmed },
            undefined,
            command.current!.key,
        );
        setBusy(false);
        if (result.ok) setSent(true);
        else {
            setError(t(k('handoff.offerFailed', 'offers.askFailed')));
            if (result.code === 'ACTIVE_VOLUNTEER_PROFILE_REQUIRED') {
                setProfileRequired(true);
                command.current = undefined;
            }
        }
    };
    const postalArea = record?.postalCode ? lookupPostalArea(record.postalCode) : undefined;
    const countyArea=record?.countyId ? lookupCountyArea(record.countyId) : undefined;
    const area = countyArea ? {lat:countyArea.latitude,lng:countyArea.longitude,precisionKm:countyArea.precisionKm} : postalArea ? { lat: postalArea.latitude, lng: postalArea.longitude, precisionKm: 1 } : undefined;
    const mapParams = new URLSearchParams({ uri });
    if (record?.postalCode) mapParams.set('zip', record.postalCode);
    if (countyArea) { mapParams.set('lat',String(countyArea.latitude));mapParams.set('lng',String(countyArea.longitude));mapParams.set('area',countyArea.areaLabel); }
    const mapHref = `/nearby?${mapParams}`;
    const resourceParams = new URLSearchParams({ tab: 'nearby' });
    if (countyArea) resourceParams.set('area', t('postal.distanceFromCounty', {county:countyArea.areaLabel}));
    if (record?.postalCode) resourceParams.set('area', `ZIP ${record.postalCode} · distances from the ZIP area`);
    if (area) {
        resourceParams.set('lat', String(area.lat));
        resourceParams.set('lng', String(area.lng));
        resourceParams.set('r', '20000');
    }
    const owner = session?.did === record?.recipientDid;
    // On an offer the visitor asks for the item; the poster accepts one neighbor.
    const isOffer = record?.card.postType === 'offer';
    const k = (requestKey: string, offerKey: string) => (isOffer ? offerKey : requestKey);
    return (
        <section className='mx-auto max-w-5xl space-y-5'>
            <div className='flex flex-wrap items-center justify-between gap-3'>
                <a href='/nearby' className='underline'>
                    {t('handoff.backNearby')}
                </a>
                {record && (
                    <Button
                        variant='neutral'
                        onClick={() => {
                            if (!navigator.clipboard) {
                                setError(t('requestPage.copyFailed'));
                                return;
                            }
                            void navigator.clipboard
                                .writeText(
                                    `${window.location.origin}/requests/view?uri=${encodeURIComponent(uri)}`,
                                )
                                .then(
                                    () => setCopied(true),
                                    () => setError(t('requestPage.copyFailed')),
                                );
                        }}
                    >
                        {t(copied ? 'requestPage.copied' : k('requestPage.share', 'offers.share'))}
                    </Button>
                )}
            </div>
            {error && <p role='alert'>{error}</p>}
            {!record ? (
                <>
                    <h1 className='mh-route-title'>
                        {t('route.requestDetails')}
                    </h1>
                    {loading ? (
                        <p role='status'>{t('handoff.loadingRequest')}</p>
                    ) : uri ? (
                        <Button onClick={() => setReload((value) => value + 1)}>
                            {t('handoff.retry')}
                        </Button>
                    ) : null}
                </>
            ) : (
                <>
                    <header className='space-y-3'>
                        <div className='flex flex-wrap gap-2'>
                            <Badge tone='info'>
                                {t(`labels.${record.card.category}`)}
                            </Badge>
                            <Badge
                                tone={
                                    record.card.status === 'open'
                                        ? 'info'
                                        : 'neutral'
                                }
                            >
                                {t(`labels.${record.card.status}`)}
                            </Badge>
                            {isOffer ? (
                                <Badge tone='success'>{t('labels.offer')}</Badge>
                            ) : (
                            <Badge
                                tone={
                                    record.card.urgency >= 4
                                        ? 'danger'
                                        : 'neutral'
                                }
                            >
                                {t('map.urgencyLabel', {
                                    level: record.card.urgency,
                                })}
                            </Badge>
                            )}
                            {record.recordOrigin === 'synthetic' && (
                                <Badge tone='neutral'>
                                    {t('feed.synthetic')}
                                </Badge>
                            )}
                        </div>
                        <h1 className='mh-route-title'>{record.card.title}</h1>
                        <ModerationNotice mark={record.moderationVisibility} owner={owner} />
                    </header>
                    <div className='grid items-start gap-5 lg:grid-cols-[minmax(0,1.6fr)_minmax(260px,1fr)]'>
                        <div className='space-y-5'>
                            <Surface title={t(k('requestPage.needed', 'offers.offered'))}>
                                <p className='whitespace-pre-wrap text-base leading-relaxed'>
                                    {record.card.description}
                                </p>
                            </Surface>
                            <Surface title={countyArea ? t('postal.publicArea') : 'ZIP area'}>
                                <p>
                                    {countyArea ? countyArea.areaLabel : postalArea ? `ZIP ${postalArea.postalCode} · ${postalArea.stateName}` : 'The author has not supplied a ZIP code.'}
                                </p>
                                <p className='mt-2 text-sm text-mh-textMuted'>
                                    {t(k('requestPage.locationPrivacy', 'offers.locationPrivacy'))}
                                </p>
                                <div className='mt-3 flex flex-wrap gap-3'>
                                    {area && (
                                        <a
                                            href={mapHref}
                                            className='mh-button inline-flex px-3 py-2'
                                        >
                                            {t('requestPage.viewArea')}
                                        </a>
                                    )}
                                    <a
                                        href={`/resources?${resourceParams}`}
                                        className='underline'
                                    >
                                        {t('requestPage.resources')}
                                    </a>
                                </div>
                            </Surface>
                            <Surface title={t(k('requestPage.updates', 'offers.updates'))}>
                                <dl className='grid grid-cols-2 gap-3 text-sm'>
                                    <div>
                                        <dt className='font-bold'>
                                            {t('requestPage.posted')}
                                        </dt>
                                        <dd>
                                            <time
                                                dateTime={record.card.createdAt}
                                            >
                                                {fmt.longDate(
                                                    record.card.createdAt,
                                                )}
                                            </time>
                                        </dd>
                                    </div>
                                    <div>
                                        <dt className='font-bold'>
                                            {t('requestPage.updated')}
                                        </dt>
                                        <dd>
                                            <time
                                                dateTime={record.card.updatedAt}
                                            >
                                                {fmt.longDate(
                                                    record.card.updatedAt,
                                                )}
                                            </time>
                                        </dd>
                                    </div>
                                </dl>
                            </Surface>
                        </div>
                        <Surface
                            title={t(
                                owner
                                    ? k('requestPage.manage', 'offers.manage')
                                    : k('requestPage.next', 'offers.next'),
                            )}
                        >
                            {owner ? (
                                <div className='space-y-4'>
                                    <p>{t(k('requestPage.ownerHelp', 'offers.ownerHelp'))}</p>
                                    <RequestLifecycleActions
                                        record={record}
                                        onRefresh={() =>
                                            setReload((value) => value + 1)
                                        }
                                    />
                                    <a
                                        className='mh-button inline-flex px-3 py-2'
                                        href={`/activity?uri=${encodeURIComponent(uri)}`}
                                    >
                                        {t(k('handoff.reviewOffers', 'offers.reviewAsks'))}
                                    </a>
                                </div>
                            ) : record.recordOrigin === 'synthetic' ? (
                                <div className='space-y-4'>
                                    <p>{t(k('handoff.demoRequest', 'offers.demo'))}</p>
                                    <a
                                        href={isOffer ? '/posting?type=offer' : '/posting'}
                                        className='mh-button inline-flex px-3 py-2'
                                    >
                                        {t(k('requestPage.ask', 'offers.postOwn'))}
                                    </a>
                                </div>
                            ) : !session ? (
                                <div className='space-y-4'>
                                    <p>{t(k('requestPage.helperHelp', 'offers.askHelp'))}</p>
                                    <a
                                        className='mh-button inline-flex px-3 py-2'
                                        href={`/login?returnTo=${encodeURIComponent(window.location.pathname + window.location.search)}`}
                                    >
                                        {t(k('handoff.signInOffer', 'offers.signInAsk'))}
                                    </a>
                                </div>
                            ) : sent ? (
                                <div role='status'>
                                    <p>{t(k('handoff.offerSent', 'offers.askSent'))}</p>
                                    <a
                                        href={`/activity?uri=${encodeURIComponent(uri)}`}
                                        className='underline'
                                    >
                                        {t('handoff.viewActivity')}
                                    </a>
                                </div>
                            ) : record.card.status !== 'open' || record.moderationVisibility ? (
                                <p>{t(k('handoff.notAcceptingOffers', 'offers.notAccepting'))}</p>
                            ) : (
                                <form
                                    className='space-y-3'
                                    onSubmit={(event) => void offer(event)}
                                >
                                    <p>{t(k('requestPage.helperHelp', 'offers.askHelp'))}</p>
                                    <p className='text-sm text-mh-textMuted'>
                                        {t(k('handoff.offerPrivacy', 'offers.askPrivacy'))}
                                    </p>
                                    {profileRequired && (
                                        <p role='status'>
                                            {t('requestPage.profileHelp')}{' '}
                                            <a
                                                className='underline'
                                                href='/volunteer'
                                                target='_blank'
                                                rel='noopener noreferrer'
                                            >
                                                {t('requestPage.profile')}
                                            </a>
                                        </p>
                                    )}
                                    <label className='block'>
                                        {t(k('handoff.offerNote', 'offers.askNote'))}
                                        <textarea
                                            className='mh-input mt-2 min-h-28 w-full p-3'
                                            maxLength={1000}
                                            value={note}
                                            onChange={(event) =>
                                                setNote(event.target.value)
                                            }
                                        />
                                    </label>
                                    <Button type='submit' disabled={busy}>
                                        {t(
                                            busy
                                                ? 'handoff.saving'
                                                : k('handoff.offerHelp', 'offers.askForThis'),
                                        )}
                                    </Button>
                                </form>
                            )}
                            <p className='mt-5 border-t border-mh-borderSoft pt-3 text-sm text-mh-textMuted'>
                                {t(k('requestPage.sequence', 'offers.sequence'))}
                            </p>
                        </Surface>
                    </div>
                </>
            )}
        </section>
    );
}
