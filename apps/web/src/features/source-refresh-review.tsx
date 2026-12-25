import { useEffect, useState } from 'react';
import {
    directoryReviewDecisions, directoryReviewTransition, effectiveDirectoryAssertion, type DirectoryReviewDecision,
} from '@patchwork/shared/client';
import { Button } from '../components/Button';
import { useLocale } from '../i18n';
import {
    decideServiceEvidence, fetchServiceEvidence, type ServiceEvidenceItem, type ServiceEvidencePage,
    applySourceRefreshContactViaApi,
    dismissSourceRefreshCandidateViaApi,
    listSourceRefreshCandidatesViaApi,
    type SourceRefreshCandidate,
} from './api-client';
import { Surface } from '../components/Surface';
import { ServiceHoursList } from './resource-service-details';

const valueSummary = (value: Record<string, unknown> | null) => {
    if (!value) return '—';
    return JSON.stringify(value, null, 2);
};

export function SourceRefreshReview() {
    const { t, fmt } = useLocale();
    const [status, setStatus] = useState<'pending' | 'resolved'>('pending');
    const [items, setItems] = useState<SourceRefreshCandidate[]>([]);
    const [page, setPage] = useState(1);
    const [revision, setRevision] = useState(0);
    const [hasNext, setHasNext] = useState(false);
    const [busy, setBusy] = useState(false);
    const [message, setMessage] = useState('');
    const load = async (target = page, targetStatus = status) => {
        setBusy(true);
        setMessage('');
        const result = await listSourceRefreshCandidatesViaApi(targetStatus, target);
        setBusy(false);
        if (!result.ok) { setMessage(result.error); return; }
        setItems(result.data.items);
        setRevision(value => value + 1);
        setHasNext(result.data.hasNextPage);
        setPage(target);
    };
    useEffect(() => { void load(1, status); }, [status]);
    const act = async (candidate: SourceRefreshCandidate, action: 'dismiss' | 'apply', reason?: string) => {
        setBusy(true);
        setMessage('');
        const result = action === 'apply'
            ? await applySourceRefreshContactViaApi(candidate.candidateId)
            : await dismissSourceRefreshCandidateViaApi({
                candidateId: candidate.candidateId,
                expectedUpdatedAt: candidate.updatedAt,
                reason: reason ?? '',
            });
        setBusy(false);
        if (!result.ok) setMessage(result.error);
        else {
            await load();
            setMessage(t(action === 'apply' ? 'sourceRefresh.applied' : 'sourceRefresh.dismissed'));
        }
    };
    return (
        <Surface title={t('sourceRefresh.title')}>
            <p className='text-sm text-mh-textMuted'>{t('sourceRefresh.help')}</p>
            <div className='mt-3 flex flex-wrap gap-2'>
                <label>
                    {t('sourceRefresh.queue')}
                    <select className='mh-input ml-2' value={status} onChange={event => setStatus(event.target.value as typeof status)}>
                        <option value='pending'>{t('sourceRefresh.pending')}</option>
                        <option value='resolved'>{t('sourceRefresh.resolved')}</option>
                    </select>
                </label>
                <Button variant='neutral' disabled={busy} onClick={() => void load()}>{t('sourceRefresh.refresh')}</Button>
            </div>
            {message && <p className='mt-3' role='status'>{message}</p>}
            {!busy && !message && items.length === 0 && <p className='mt-3'>{t('sourceRefresh.empty')}</p>}
            <div className='mt-3 space-y-4'>
                {items.map(candidate => (
                    <article className='border-2 border-mh-border p-3' key={candidate.candidateId}>
                        <h3 className='font-bold'>{candidate.after?.name ? String(candidate.after.name) : candidate.resourceUri}</h3>
                        <p className='text-sm'>{t('sourceRefresh.summary', {
                            disposition: candidate.disposition,
                            source: candidate.sourceId,
                            date: fmt.longDate(candidate.retrievedAt),
                        })}</p>
                        <p className='break-all text-xs text-mh-textMuted'>{candidate.resourceUri}</p>
                        <dl className='mt-2 grid gap-2 text-sm sm:grid-cols-2'>
                            <div><dt className='font-bold'>{t('sourceRefresh.fields')}</dt><dd>{candidate.changedFields.join(', ') || '—'}</dd></div>
                            <div><dt className='font-bold'>{t('sourceRefresh.reasons')}</dt><dd>{candidate.reasons.join(', ') || '—'}</dd></div>
                        </dl>
                        <details className='mt-2'>
                            <summary className='font-bold'>{t('sourceRefresh.evidence')}</summary>
                            {candidate.evidence?.url && <a className='mh-link break-all' href={candidate.evidence.url} target='_blank' rel='noopener noreferrer'>{candidate.evidence.url}</a>}
                            <p className='break-all text-xs'>SHA-256: {candidate.rawSha256}</p>
                        </details>
                        <details className='mt-2'>
                            <summary className='font-bold'>{t('sourceRefresh.comparison')}</summary>
                            <div className='grid gap-2 sm:grid-cols-2'>
                                <pre className='overflow-auto whitespace-pre-wrap text-xs'>{valueSummary(candidate.before)}</pre>
                                <pre className='overflow-auto whitespace-pre-wrap text-xs'>{valueSummary(candidate.after)}</pre>
                            </div>
                        </details>
                        {candidate.services?.length === 0 && (
                            <p className='mt-2 text-sm text-mh-textMuted'>{t('sourceRefresh.ev_unlinked')}</p>
                        )}
                        {candidate.services?.map(service => (
                            <ServiceEvidence key={`${revision}:${service.id}`} service={service} />
                        ))}
                        {candidate.status === 'pending' && (
                            <form className='mt-3 space-y-2' onSubmit={event => {
                                event.preventDefault();
                                const reason = String(new FormData(event.currentTarget).get('reason') ?? '');
                                void act(candidate, 'dismiss', reason);
                            }}>
                                {candidate.disposition === 'contact-automation-candidate' && (
                                    <Button type='button' disabled={busy} onClick={() => void act(candidate, 'apply')}>{t('sourceRefresh.applyContact')}</Button>
                                )}
                                <label className='block'>{t('sourceRefresh.dismissReason')}
                                    <textarea className='mh-input block w-full' name='reason' minLength={10} maxLength={2000} required />
                                </label>
                                <Button type='submit' variant='neutral' disabled={busy}>{t('sourceRefresh.dismiss')}</Button>
                            </form>
                        )}
                    </article>
                ))}
            </div>
            <div className='mt-3 flex gap-2'>
                {page > 1 && <Button variant='neutral' disabled={busy} onClick={() => void load(page - 1)}>{t('sourceRefresh.previous')}</Button>}
                {hasNext && <Button variant='neutral' disabled={busy} onClick={() => void load(page + 1)}>{t('sourceRefresh.next')}</Button>}
            </div>
        </Surface>
    );
}

const intakeFields = ['delivery', 'hours', 'serviceArea', 'eligibility', 'eligibilityNotes', 'cost', 'languages',
    'accessibility', 'documents', 'appointment', 'applicationUrl'] as const;

/** Facts that can be accepted with one reason. Competing values need a decision each. */
function acceptableTogether(items: ServiceEvidenceItem[], now: Date) {
    const others = new Set(items.filter(item => item.collectedBy?.kind !== 'you').map(item => item.assertion.id));
    const open = items.map(item => ({ item, ...effectiveDirectoryAssertion(item.assertion, item.review) }))
        .filter(({ evidence }) => evidence.reviewState !== 'rejected' && Date.parse(evidence.expiresAt ?? '') > now.getTime());
    return open.filter(fact => others.has(fact.id) && !('refusal' in directoryReviewTransition(fact, 'accept', now))
        && (fact.field === 'eligibility' || open.every(other => other.field !== fact.field
            || JSON.stringify(other.value) === JSON.stringify(fact.value))))
        .map(({ item }) => item);
}

export function ServiceEvidence({ service }: { service: { id: string; name: string } }) {
    const { t } = useLocale();
    const [page, setPage] = useState<ServiceEvidencePage>();
    const [busy, setBusy] = useState(false);
    const [failed, setFailed] = useState(false);
    const [error, setError] = useState('');
    const load = async () => {
        setBusy(true);
        setFailed(false);
        const result = await fetchServiceEvidence(service.id, page?.nextCursor ?? undefined);
        setBusy(false);
        if (!result.ok) { setFailed(true); return; }
        setPage({ ...result.data, items: [...(page?.items ?? []), ...result.data.items] });
    };
    const replace = (next: ServiceEvidenceItem) => setPage(current => current && {
        ...current, items: current.items.map(entry => entry.assertion.id === next.assertion.id ? next : entry),
    });
    const complete = page?.items.length && !page.nextCursor ? page.items : [];
    const acceptable = acceptableTogether(complete, new Date());
    const missing = complete.length ? intakeFields.filter(field => complete.every(item => item.assertion.field !== field)) : [];
    const acceptAll = async (reason: string) => {
        setBusy(true);
        setError('');
        for (const { assertion, review } of acceptable) {
            const result = await decideServiceEvidence({
                assertionId: assertion.id, decision: 'accept', expectedRevision: review?.revision ?? 0, reason,
            });
            if (!result.ok) { setError(t(decisionErrors[result.code] ?? 'sourceRefresh.evDecisionError')); break; }
            replace(result.data);
        }
        setBusy(false);
    };
    return (
        <details className='mt-3 border-t border-mh-border pt-2 text-sm'>
            <summary className='cursor-pointer font-bold'>{t('sourceRefresh.evTitle')} · {service.name}</summary>
            <p className='my-2 text-mh-textMuted'>{t('sourceRefresh.evHelp')}</p>
            {page?.items.map(item => <EvidenceItem key={item.assertion.id} item={item} onDecided={replace} />)}
            {missing.length > 0 && <p>{t('sourceRefresh.evMissing', {
                fields: missing.map(field => t(`sourceRefresh.ev_${field}`)).join(', '),
            })}</p>}
            {acceptable.length > 1 && (
                <form className='mt-3 space-y-2 border-2 border-mh-border p-3' onSubmit={event => {
                    event.preventDefault();
                    void acceptAll(String(new FormData(event.currentTarget).get('reason') ?? '').trim());
                }}>
                    <p>{t('sourceRefresh.evAcceptAllHelp')}</p>
                    <label className='block'>{t('sourceRefresh.evReason')}
                        <textarea className='mh-input block w-full' name='reason' minLength={10} maxLength={2000} required />
                    </label>
                    <Button type='submit' disabled={busy}>{t('sourceRefresh.evAcceptAll', { count: acceptable.length })}</Button>
                </form>
            )}
            {error && <p role='alert'>{error}</p>}
            {page?.items.length === 0 && <p role='status'>{t('sourceRefresh.evEmpty')}</p>}
            {failed && <p role='alert'>{t('sourceRefresh.evError')}</p>}
            {(!page || page.nextCursor) && (
                <Button type='button' variant='neutral' disabled={busy} onClick={() => void load()}>
                    {t(busy ? 'sourceRefresh.evLoading' : page ? 'sourceRefresh.evMore' : 'sourceRefresh.evInspect')}
                </Button>
            )}
        </details>
    );
}

/** Shows a fact the way a visitor would read it. */
function EvidenceValue({ assertion }: { assertion: ServiceEvidenceItem['assertion'] }) {
    const { t } = useLocale();
    switch (assertion.field) {
        case 'hours':
            return <><p>{assertion.value.timezone}</p><ServiceHoursList hours={assertion.value} /></>;
        case 'eligibility':
            return <ul>{assertion.value.map((rule, index) => <li key={index}>{rule.description}</li>)}</ul>;
        case 'delivery':
        case 'appointment':
            return <p>{t(`serviceDetails.values.${assertion.value}`)}</p>;
        default:
            return Array.isArray(assertion.value)
                ? <ul>{assertion.value.map((entry, index) => <li key={index}>{entry}</li>)}</ul>
                : <p>{assertion.value}</p>;
    }
}

const decisionErrors: Record<string, string> = {
    DIRECTORY_ASSERTION_CHANGED: 'sourceRefresh.evChanged',
    INDEPENDENT_REVIEW_REQUIRED: 'sourceRefresh.evIndependent',
    DIRECTORY_DECISION_NOT_ALLOWED: 'sourceRefresh.evNotAllowed',
};

function EvidenceItem({ item, onDecided }: { item: ServiceEvidenceItem; onDecided: (next: ServiceEvidenceItem) => void }) {
    const { t } = useLocale();
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState('');
    const { assertion, review, current, collectedBy } = item;
    // Show the decided states; the dates and source stay as recorded at intake.
    const effective = effectiveDirectoryAssertion(assertion, review);
    const { evidence, field } = effective;
    const now = new Date();
    const own = collectedBy?.kind === 'you';
    const allowed = own ? [] : directoryReviewDecisions.filter(decision => !('refusal' in directoryReviewTransition(effective, decision, now)));
    const accept = directoryReviewTransition(effective, 'accept', now);
    const acceptNote = 'refusal' in accept && accept.refusal !== 'unchanged'
        ? accept.refusal === 'conflict-open' ? 'sourceRefresh.evAcceptAfterConflict' : 'sourceRefresh.evAcceptBlocked'
        : undefined;
    const submit = async (form: HTMLFormElement) => {
        const data = new FormData(form);
        setBusy(true);
        setError('');
        const result = await decideServiceEvidence({
            assertionId: assertion.id, decision: String(data.get('decision')) as DirectoryReviewDecision,
            expectedRevision: review?.revision ?? 0, reason: String(data.get('reason') ?? '').trim(),
        });
        setBusy(false);
        if (!result.ok) { setError(t(decisionErrors[result.code] ?? 'sourceRefresh.evDecisionError')); return; }
        form.reset();
        onDecided(result.data);
    };
    return (
        <article className='mb-2 break-words border-l-2 border-mh-border pl-3'>
            <h4 className='font-bold'>{t(`sourceRefresh.ev_${field}`)} · {t(evidence.conflictState === 'open'
                ? 'sourceRefresh.evOpen' : current ? 'sourceRefresh.evCurrent'
                    : evidence.reviewState === 'pending' && !('refusal' in accept) ? 'sourceRefresh.evUndecided' : 'sourceRefresh.evInactive')}</h4>
            <EvidenceValue assertion={effective} />
            {evidence.excerpt && <blockquote className='my-1 border-l-2 border-mh-borderSoft pl-2 text-mh-textMuted'>“{evidence.excerpt}”</blockquote>}
            <a className='mh-link' href={evidence.sourceUrl} target='_blank' rel='noopener noreferrer'>{evidence.sourceName}</a>
            <p>{t('sourceRefresh.evReview')} · {t(`sourceRefresh.ev_${evidence.reviewState}`)} / {t('sourceRefresh.evConflict')} · {t(`sourceRefresh.ev_${evidence.conflictState}`)}</p>
            <dl className='grid gap-2 text-xs sm:grid-cols-3'>
                <div><dt>{t('sourceRefresh.evObserved')}</dt><dd>{evidence.observedAt}</dd></div>
                <div><dt>{t('sourceRefresh.evConfirmed')}</dt><dd>{evidence.confirmedAt ?? '—'}</dd></div>
                <div><dt>{t('sourceRefresh.evExpires')}</dt><dd>{evidence.expiresAt ?? '—'}</dd></div>
            </dl>
            <p className='text-xs'>{collectedBy
                ? t(`sourceRefresh.evCollected_${collectedBy.kind}`, collectedBy.kind === 'source' ? { name: collectedBy.name } : undefined)
                : t('sourceRefresh.evCollectedUnknown')}</p>
            {review && (
                <p className='text-xs'>
                    {t('sourceRefresh.evLastDecision', { decision: t(`sourceRefresh.evDecision_${review.decision}`), date: review.decidedAt })}
                    {review.reason && ` · ${review.reason}`}
                </p>
            )}
            {!own && acceptNote && <p className='text-xs text-mh-textMuted'>{t(acceptNote)}</p>}
            {allowed.length > 0 && (
                <details className='mt-1'>
                    <summary className='cursor-pointer'>{t('sourceRefresh.evDecide')}</summary>
                    <form className='mt-2 space-y-2' onSubmit={event => { event.preventDefault(); void submit(event.currentTarget); }}>
                        <p className='text-xs text-mh-textMuted'>{t('sourceRefresh.evDecisionHelp')}</p>
                        <label className='block'>{t('sourceRefresh.evDecision')}
                            <select className='mh-input ml-2' name='decision' required>
                                {allowed.map(decision => <option key={decision} value={decision}>{t(`sourceRefresh.evDecision_${decision}`)}</option>)}
                            </select>
                        </label>
                        <label className='block'>{t('sourceRefresh.evReason')}
                            <textarea className='mh-input block w-full' name='reason' minLength={10} maxLength={2000} required />
                        </label>
                        <Button type='submit' variant='neutral' disabled={busy}>{t('sourceRefresh.evSave')}</Button>
                    </form>
                </details>
            )}
            {error && <p role='alert'>{error}</p>}
        </article>
    );
}
