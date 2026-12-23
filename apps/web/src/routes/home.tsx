import { useEffect, useState } from 'react';
import { type DiscoveryFilterState } from '../discovery-filters';
import { Button } from '../components/Button';
import { Input } from '../components/Input';
import { TextLink } from '../components/TextLink';
import { UrgentHelp } from '../components/UrgentHelp';
import { HomeNearby } from '../features/home-nearby';
import { useLocale } from '../i18n';
import {
    type AppRoute,
} from '../app/routes';

interface DashboardRouteProps {
    onNavigate: (route: AppRoute) => void;
    discoveryState: DiscoveryFilterState;
    onPatchDiscovery: (patch: Partial<DiscoveryFilterState>) => void;
}

export const DashboardRoute = ({
    onNavigate,
    discoveryState,
    onPatchDiscovery,
}: DashboardRouteProps) => {
    const { t } = useLocale();
    const [search, setSearch] = useState(discoveryState.text ?? '');
    useEffect(() => {
        setSearch(current => current.trim() === (discoveryState.text ?? '')
            ? current : discoveryState.text ?? '');
    }, [discoveryState.text]);
    return (
        <>
            <header className='mh-landing-hero'>
                <div className='mh-landing-hero__copy'>
                    <p className='mh-kicker'>{t('dashboard.eyebrow')}</p>
                    <h1 className='mh-landing-title'>
                        {t('dashboard.heading')}
                    </h1>
                    <p className='mh-landing-deck'>
                        {t('dashboard.description')}
                    </p>
                    <div className='mt-7 flex flex-wrap gap-3'>
                        <Button
                            onClick={() => {
                                onPatchDiscovery({ feedTab: 'nearby' });
                                onNavigate('/map');
                            }}
                        >
                            {t('dashboard.browseNeeds')}
                        </Button>
                        <Button
                            variant='accent'
                            onClick={() => onNavigate('/posting')}
                        >
                            {t('dashboard.askForHelp')}
                        </Button>
                    </div>
                    <p className='mh-landing-note'>
                        <span aria-hidden='true' />{' '}
                        {t('dashboard.locationPromise')}
                    </p>
                </div>

                <HomeNearby
                    discoveryState={discoveryState}
                    onPatchDiscovery={onPatchDiscovery}
                    onOpenMap={(event) => {
                        event.preventDefault();
                        onPatchDiscovery({ feedTab: 'nearby' });
                        onNavigate('/map');
                    }}
                />
            </header>

            <UrgentHelp />

            <section
                className='mh-landing-section'
                aria-labelledby='start-heading'
            >
                <div className='mh-landing-section__header'>
                    <div>
                        <p className='mh-kicker'>
                            {t('dashboard.startEyebrow')}
                        </p>
                        <h2
                            id='start-heading'
                            className='mh-landing-section__title'
                        >
                            {t('dashboard.startTitle')}
                        </h2>
                    </div>
                    <p>{t('dashboard.startDescription')}</p>
                </div>

                <div className='grid gap-4 md:grid-cols-3'>
                    <button
                        type='button'
                        className='mh-path-card mh-path-card--needs'
                        onClick={() => {
                            onPatchDiscovery({ feedTab: 'nearby' });
                            onNavigate('/feed');
                        }}
                    >
                        <span className='mh-path-card__title'>
                            {t('dashboard.needsTitle')}
                        </span>
                        <span className='mh-path-card__description'>
                            {t('dashboard.needsDescription')}
                        </span>
                        <span className='mh-path-card__link'>
                            {t('dashboard.needsAction')}
                        </span>
                    </button>
                    <button
                        type='button'
                        className='mh-path-card mh-path-card--offer'
                        onClick={() => onNavigate('/volunteer')}
                    >
                        <span className='mh-path-card__title'>
                            {t('dashboard.offerTitle')}
                        </span>
                        <span className='mh-path-card__description'>
                            {t('dashboard.offerDescription')}
                        </span>
                        <span className='mh-path-card__link'>
                            {t('dashboard.offerAction')}
                        </span>
                    </button>
                    <button
                        type='button'
                        className='mh-path-card mh-path-card--resources'
                        onClick={() => onNavigate('/organizations')}
                    >
                        <span className='mh-path-card__title'>
                            {t('dashboard.resourcesTitle')}
                        </span>
                        <span className='mh-path-card__description'>
                            {t('dashboard.resourcesDescription')}
                        </span>
                        <span className='mh-path-card__link'>
                            {t('dashboard.resourcesAction')}
                        </span>
                    </button>
                </div>
            </section>

            <section
                className='mh-nearby-band'
                aria-labelledby='nearby-heading'
            >
                <div>
                    <p className='mh-kicker'>{t('dashboard.nearbyEyebrow')}</p>
                    <h2 id='nearby-heading' className='mh-nearby-band__title'>
                        {t('dashboard.nearbyTitle')}
                    </h2>
                    <p className='mt-2 max-w-xl text-sm text-mh-textMuted sm:text-base'>
                        {t('dashboard.nearbyDescription')}
                    </p>
                </div>
                <form className='mh-nearby-band__search' onSubmit={event => {
                    event.preventDefault();
                    onPatchDiscovery({ feedTab: 'nearby' });
                    onNavigate('/map');
                }}>
                    <label htmlFor='search-requests' className='sr-only'>
                        {t('dashboard.searchRequests')}
                    </label>
                    <Input
                        id='search-requests'
                        name='searchRequests'
                        autoComplete='off'
                        placeholder={String(t('discovery.searchPlaceholder'))}
                        value={search}
                        onChange={(event) => {
                            setSearch(event.target.value);
                            const nextValue = event.target.value.trim();
                            onPatchDiscovery({
                                text:
                                    nextValue.length > 0
                                        ? nextValue
                                        : undefined,
                            });
                        }}
                    />
                    <Button type='submit'>
                        {t('dashboard.exploreMap')}
                    </Button>
                </form>
            </section>

            <section
                className='mh-trust-section'
                aria-labelledby='trust-heading'
            >
                <div className='mh-trust-section__intro'>
                    <p className='mh-kicker'>{t('dashboard.trustEyebrow')}</p>
                    <h2
                        id='trust-heading'
                        className='mh-landing-section__title'
                    >
                        {t('dashboard.trustTitle')}
                    </h2>
                    <p>{t('dashboard.trustDescription')}</p>
                </div>
                <ol className='mh-trust-list'>
                    {(['discover', 'connect', 'coordinate'] as const).map(
                        (step, index) => (
                            <li key={step}>
                                <strong>
                                    <span
                                        className='mh-trust-list__number'
                                        aria-hidden='true'
                                    >
                                        {index + 1}
                                    </span>
                                    {t(`dashboard.${step}Title`)}
                                </strong>
                                <span>{t(`dashboard.${step}Description`)}</span>
                            </li>
                        ),
                    )}
                </ol>
            </section>

            <aside className='mh-safety-note' aria-labelledby='safety-heading'>
                <div>
                    <p className='mh-kicker'>{t('dashboard.safetyEyebrow')}</p>
                    <h2
                        id='safety-heading'
                        className='font-heading text-xl font-bold'
                    >
                        {t('dashboard.notEmergency')}
                    </h2>
                </div>
                <p>
                    {t('dashboard.safetyDescription')}{' '}
                    <TextLink href='/legal/community-guidelines'>
                        {t('dashboard.communityGuidelines')}
                    </TextLink>
                    {t('dashboard.safetySuffix')}
                </p>
            </aside>
        </>
    );
};
