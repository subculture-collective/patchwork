import { ResourceCorrectionForm } from './resource-corrections';
import { ResourceServiceDetails } from './resource-service-details';
import { SaveDiscoveryButton } from './saved-discovery';
import { ShareListing } from './share-listing';
import { PublicResourceClaim } from './public-resource-claims';
import { ProviderLinks } from './provider-links';
import { ModerationNotice } from '../components/ModerationNotice';
import { useAuth } from '../auth/AuthProvider';
import { useLocale } from '../i18n';
import { addressLastChecked, currentExactPublicAddress, type ResourceDetail } from '../resource-directory-ux';
import { TravelPlanner } from './travel-planner';

export function resourcePostingHref(resource: Pick<ResourceDetail, 'uri' | 'name'>) {
    const query = new URLSearchParams(window.location.search);
    query.set('resource', resource.uri);
    query.set('resourceName', resource.name);
    return `/posting?${query}`;
}

export function resourceContactLinks(resource: ResourceDetail) {
    if (resource.recordOrigin === 'synthetic') return {};
    let website: string | undefined;
    try {
        const url = new URL(resource.contact.url ?? '');
        if (['http:', 'https:'].includes(url.protocol) && !url.username && !url.password) website = url.href;
    } catch { /* An invalid published contact is unavailable. */ }
    const phone = resource.contact.phone?.trim();
    const telephone = phone && /^\+?[\d\s().-]{3,30}$/.test(phone)
        ? `tel:${phone.replace(/[\s().-]/g, '')}` : undefined;
    const exact = currentExactPublicAddress(resource);
    const directions = exact ? `https://www.openstreetmap.org/directions?to=${encodeURIComponent(`${exact.latitude},${exact.longitude}`)}` : undefined;
    return { website, telephone, directions };
}

/** Only current, explicitly approved public addresses can become directions. */
export function ResourceActions({ resource }: { resource: ResourceDetail }) {
    const { t, fmt } = useLocale();
    const { session } = useAuth();
    const role = session?.role;
    const notice = <ModerationNotice mark={resource.moderationVisibility} owner={Boolean(session) && resource.authorDid === session?.did} />;
    if (resource.recordOrigin === 'synthetic') return <>{notice}<p className='text-sm'>{t('handoff.demoResource')}</p></>;
    const links = resourceContactLinks(resource);
    const address = currentExactPublicAddress(resource);
    const lastChecked = addressLastChecked(resource);
    const linkClass = 'mh-button inline-flex px-3 py-2 text-sm';
    return <div className='space-y-2'>
        {notice}
        {address && <div><p className='font-bold'>{address.streetAddress}</p>
            {lastChecked && <p className='text-sm'>{t('handoff.addressLastChecked', { date: fmt.shortDate(lastChecked) })}</p>}</div>}
        {resource.operationalStatus === 'unknown' && <p className='text-sm'>{t('labels.unknown')}</p>}
        {resource.openHours && <section aria-label={t('nearby.publishedHours')} className='py-2'>
            <h3 className='font-semibold'>{t('nearby.publishedHours')}</h3>
            <p className='text-sm'>{resource.openHours}</p>
        </section>}
        {resource.eligibilityNotes && <section aria-label={t('nearby.beforeVisiting')} className='py-2'>
            <h3 className='font-semibold'>{t('nearby.beforeVisiting')}</h3>
            <p className='text-sm'>{resource.eligibilityNotes}</p>
        </section>}
        {resource.serviceProfile ? <ResourceServiceDetails resourceUri={resource.uri} profile={resource.serviceProfile} />
            : resource.reviewedServiceProfile && <ResourceServiceDetails resourceUri={resource.uri} profile={resource.reviewedServiceProfile} fromWebsite />}
        {resource.publicListing?.providerConfirmedAt && <p className='text-sm font-bold'>{t('place.confirmed', { date: fmt.shortDate(resource.publicListing.providerConfirmedAt) })}</p>}
        <p className='text-sm'>{t('handoff.resourceContactHint')}</p>
        <div className='flex flex-wrap gap-2 print:hidden'>
            {links.website && <a className={linkClass} href={links.website} target='_blank' rel='noopener noreferrer'>{t('handoff.visitWebsite')}</a>}
            {links.telephone && <a className={linkClass} href={links.telephone}>{t('handoff.callResource', { phone: resource.contact.phone! })}</a>}
            {links.directions && <a className={linkClass} href={links.directions} target='_blank' rel='noopener noreferrer'>{t('handoff.directions')}</a>}
            <a className={linkClass} href={resourcePostingHref(resource)}>{t('handoff.askCommunity')}</a>
        </div>
        <div className='hidden print:block'>
            {links.telephone && <p>{resource.contact.phone}</p>}
            {links.website && <p>{links.website}</p>}
        </div>
        <ShareListing key={`share:${resource.uri}`} resource={resource} />
        <div className='space-y-2 print:hidden'>
            <SaveDiscoveryButton input={{kind:'resource',resourceUri:resource.uri}} />
            {address && <TravelPlanner key={`travel:${resource.uri}`} resourceUri={resource.uri} />}
            <PublicResourceClaim resource={resource} />
            <ResourceCorrectionForm key={`correction:${resource.uri}`} resourceUri={resource.uri} />
            {resource.publicListing?.claimStatus === 'unclaimed' && (role === 'moderator' || role === 'admin')
                && <ProviderLinks key={`links:${resource.uri}`} resourceUri={resource.uri} />}
        </div>
        {!links.website && !links.telephone && <p className='text-sm'>{t('handoff.contactUnavailable')}</p>}
        {!links.directions && <p className='text-xs'>{t('handoff.approximateResource')}</p>}
    </div>;
}
