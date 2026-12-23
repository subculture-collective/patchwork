import { publicPageMeta, updatePageMetadata } from '../seo';
import { RequestDetail } from './request-detail';
import { MyRequests } from './my-requests';
import type { DiscoveryMapAggregates } from '@patchwork/shared/client';
import {
    useEffect,
    useMemo,
    useRef,
    useState,
    type MouseEvent,
    type ReactNode,
} from 'react';
import { ariaLive } from '../a11y';
import {
    applyDiscoveryFilterPatch,
    defaultDiscoveryFilterState,
    parseDiscoveryFilterState,
    serializeDiscoveryFilterState,
    type AidStatus,
    type DiscoveryFilterState,
} from '../discovery-filters';
import {
    applyFeedLifecycleAction,
    type FeedLifecycleAction,
    type FeedStatusTransition,
    type LifecycleStatus,
} from '../feed-ux';
import { type ResourceDirectoryCard } from '../resource-directory-ux';
import {
    buildChatInitiationRequest,
    defaultChatLaunchState,
    reduceChatLaunchState,
    type ChatEntrySurface,
    type ChatInitiationIntent,
    type ChatLaunchState,
} from '../chat-ux';
import { ButtonLink } from '../components/Button';
import { EmptyState } from '../components/EmptyState';
import { PageHeader } from '../components/PageHeader';
import { Banner } from '../components/Banner';
import { AppShell } from '../app/AppShell';
import {
    type ApiDataOrigin,
    type AtAidPostResult,
    type MaintenanceState,
    createAidPostViaApi,
    fetchAccountOnboardingViaApi,
    fetchAccountPreferencesViaApi,
    fetchDirectoryCardPageFromApi,
    fetchFeedRecordPageFromApi,
    appendDedupedPage,
    fetchPublicMaintenanceStatusViaApi,
    initiateChatViaApi,
    queryAidPostLifecycleViaApi,
    reconcileAidPostStatusViaApi,
    transitionAidPostViaApi,
} from './api-client';
import { useLocale } from '../i18n';
import { ProductionGroups } from './production-groups';
import { ProductionChat } from './production-chat';
import { type FeedRecordEnvelope } from './discovery-runtime';
import { useAuth } from '../auth/AuthProvider';
import {
    type AppRoute,
    authenticatedRoutes,
    gateCopyKeys,
    isKnownPath,
    readCurrentRoute,
    resolveNavRoutes,
    routeLabelKeys,
} from '../app/routes';
import {
    nowIso,
    webDataMode,
} from '../app/runtime';
import {
    PublicSyncFailure,
    readPaginationPageFromUrl,
} from './shell-shared';
import {
    AccountPrivacyRoute,
} from '../routes/account-privacy';
import {
    ChatRoute,
} from '../routes/chat-fixture';
import {
    FeedRoute,
} from '../routes/feed';
import {
    DashboardRoute,
} from '../routes/home';
import {
    CoordinationInboxRoute,
} from '../routes/inbox';
import {
    LegalPolicyRoute,
} from '../routes/legal';
import {
    MapRoute,
} from '../routes/map';
import {
    ModeratorConsoleRoute,
} from '../routes/moderation';
import {
    NotificationCenterRoute,
} from '../routes/notifications';
import {
    SupportCancelledRoute,
    SupportRoute,
    SupportThanksRoute,
} from '../routes/support';
import {
    OrganizationsRoute,
} from '../routes/organizations';
import {
    PolicyConsentGate,
} from '../routes/policy-consent';
import {
    PostingRoute,
} from '../routes/posting';
import { PlaceRoute } from '../routes/place';
import { ConfirmListingRoute } from '../routes/confirm-listing';
import {
    ResourceRoute,
} from '../routes/resources';
import {
    CoordinationSchedulingRoute,
} from '../routes/scheduling';
import {
    SettingsRoute,
} from '../routes/settings-fixture';
import {
    VerificationRoute,
} from '../routes/verification';
import {
    LegacyFixtureVolunteerRoute,
    VolunteerRoute,
} from '../routes/volunteer';
import { Surface } from '../components/Surface';

interface FrontendShellProps {
    appTitle: string;
}

const defaultShellDiscoveryState = applyDiscoveryFilterPatch(
    defaultDiscoveryFilterState,
    {
        status: undefined,
    },
);

const readDiscoveryStateFromUrl = (
    fallback: DiscoveryFilterState,
): DiscoveryFilterState => {
    if (typeof window === 'undefined') {
        return fallback;
    }

    const params = new URLSearchParams(window.location.search);
    const parsed = parseDiscoveryFilterState(window.location.search, fallback);
    if (!params.has('nearby') && (params.has('uri') || window.location.pathname === '/nearby')) return { ...parsed, nearbyIntent: 'requests' };
    return parsed;
};

const lifecycleStatusFromValue = (
    value: string,
): LifecycleStatus | undefined => {
    const normalized = value === 'in-progress' ? 'in_progress' : value;
    return [
        'open',
        'triaged',
        'assigned',
        'in_progress',
        'resolved',
        'archived',
    ].includes(normalized)
        ? (normalized as LifecycleStatus)
        : undefined;
};

const replaceRecordFromAtResult = (
    records: readonly FeedRecordEnvelope[],
    result: AtAidPostResult,
): FeedRecordEnvelope[] =>
    records.map((record) =>
        record.aidPostUri === result.uri
            ? {
                  ...record,
                  cid: result.cid,
                  card: {
                      ...record.card,
                      status: result.record.status,
                      updatedAt:
                          result.record.updatedAt ?? result.record.createdAt,
                  },
              }
            : record,
    );

export const FrontendShell = ({ appTitle }: FrontendShellProps) => {
    const auth = useAuth();
    const { locale, changeLocale, t } = useLocale();
    const mainContentRef = useRef<HTMLDivElement>(null);
    const initialUrlSync = useRef(true);
    const [currentRoute, setCurrentRoute] = useState<AppRoute>(() =>
        readCurrentRoute(),
    );

    const [discoveryState, setDiscoveryState] = useState<DiscoveryFilterState>(
        () => readDiscoveryStateFromUrl(defaultShellDiscoveryState),
    );

    const [feedRecords, setFeedRecords] = useState<FeedRecordEnvelope[]>([]);
    const [resourceCards, setResourceCards] = useState<ResourceDirectoryCard[]>(
        [],
    );
    const [isAidLoading, setIsAidLoading] = useState(false);
    const [isDirectoryLoading, setIsDirectoryLoading] = useState(false);
    const [aidErrorMessage, setAidErrorMessage] = useState<string>();
    const [publicSyncFailure, setPublicSyncFailure] =
        useState<PublicSyncFailure>();
    const [publicSyncRetrying, setPublicSyncRetrying] = useState(false);
    const [directoryErrorMessage, setDirectoryErrorMessage] =
        useState<string>();
    const [aidDataOrigin, setAidDataOrigin] = useState<ApiDataOrigin>(
        webDataMode === 'fixture' ? 'fixture' : 'idle',
    );
    const [directoryDataOrigin, setDirectoryDataOrigin] =
        useState<ApiDataOrigin>(
            webDataMode === 'fixture' ? 'fixture' : 'idle',
        );
    const [aidReload, setAidReload] = useState(0);
    const [directoryReload, setDirectoryReload] = useState(0);
    const [aidPage, setAidPage] = useState(() => readPaginationPageFromUrl());
    const [aidHasNextPage, setAidHasNextPage] = useState(false);
    const [aidTotal, setAidTotal] = useState(0);
    const [directoryPage, setDirectoryPage] = useState(() => readPaginationPageFromUrl());
    const [directoryHasNextPage, setDirectoryHasNextPage] = useState(false);
    const [directoryTotal, setDirectoryTotal] = useState(0);
    const [selectedMapPostId, setSelectedMapPostId] = useState<string>();
    const [chatIntent, setChatIntent] = useState<ChatInitiationIntent>();
    const [chatState, setChatState] = useState<ChatLaunchState>(
        defaultChatLaunchState,
    );
    const [hasChatPermission, setHasChatPermission] = useState(true);
    const [forceChatFallback, setForceChatFallback] = useState(false);
    const [chatRequestPreview, setChatRequestPreview] = useState<string>();
    const [consentRequired, setConsentRequired] = useState<boolean | undefined>(
        webDataMode === 'fixture' ? false : undefined,
    );
    const [onboardingError, setOnboardingError] = useState<string>();
    const [maintenanceStatus, setMaintenanceStatus] =
        useState<MaintenanceState>();
    const [isOnline, setIsOnline] = useState(
        typeof navigator === 'undefined' ? true : navigator.onLine,
    );
    const [historyVersion, setHistoryVersion] = useState(0);

    const [aidAggregates, setAidAggregates] = useState<DiscoveryMapAggregates>();
    const currentUserDid = auth.session?.did ?? '';
    const readNotFound = () =>
        typeof window !== 'undefined' &&
        !isKnownPath(window.location.pathname);
    const [isNotFound, setIsNotFound] = useState(readNotFound);

    useEffect(() => {
        // The server writes a listing page's title and description, and the page its later title.
        if (currentRoute === '/places' && !isNotFound) return;
        const label = isNotFound
            ? t('runtime.notFoundTitle')
            : t(routeLabelKeys[currentRoute]);
        document.title = !isNotFound && locale === 'en' && publicPageMeta[currentRoute] ? publicPageMeta[currentRoute].title : `${label} · ${appTitle}`;
        updatePageMetadata(currentRoute, isNotFound);
    }, [appTitle, currentRoute, isNotFound, locale, t]);

    useEffect(() => {
        if (!auth.session || webDataMode === 'fixture') return;
        const controller = new AbortController();
        void fetchAccountPreferencesViaApi(controller.signal).then((result) => {
            if (!controller.signal.aborted && result.ok) {
                changeLocale(result.data.language);
            }
        });
        return () => controller.abort();
    }, [auth.session, changeLocale]);

    useEffect(() => {
        if (webDataMode === 'fixture') return;
        const controller = new AbortController();
        void fetchPublicMaintenanceStatusViaApi(controller.signal).then(
            (result) => {
                if (!controller.signal.aborted && result.ok) {
                    setMaintenanceStatus(result.data);
                }
            },
        );
        return () => controller.abort();
    }, []);

    useEffect(() => {
        const online = () => setIsOnline(true);
        const offline = () => setIsOnline(false);
        window.addEventListener('online', online);
        window.addEventListener('offline', offline);
        return () => {
            window.removeEventListener('online', online);
            window.removeEventListener('offline', offline);
        };
    }, []);

    useEffect(() => {
        if (webDataMode === 'fixture' || !auth.session) {
            setConsentRequired(false);
            setOnboardingError(undefined);
            return;
        }
        const controller = new AbortController();
        setConsentRequired(undefined);
        setOnboardingError(undefined);
        void fetchAccountOnboardingViaApi(controller.signal).then((result) => {
            if (controller.signal.aborted) return;
            if (!result.ok) {
                setOnboardingError(result.error);
                return;
            }
            setConsentRequired(result.data.consentRequired);
        });
        return () => controller.abort();
    }, [auth.session]);

    useEffect(() => {
        if (import.meta.env.VITE_DATA_MODE !== 'fixture') {
            return;
        }

        let active = true;
        void import('./fixtures').then(
            ({ fixtureFeedRecords, fixtureResourceCards }) => {
                if (!active) return;
                setFeedRecords([...fixtureFeedRecords]);
                setResourceCards([...fixtureResourceCards]);
            },
        );

        return () => {
            active = false;
        };
    }, []);

    const discoveryQueryString = useMemo(
        () => serializeDiscoveryFilterState(discoveryState),
        [discoveryState],
    );

    const resetDiscoveryKeyRef = useRef(`${currentRoute}:${discoveryQueryString}`);
    useEffect(() => {
        const key = `${currentRoute}:${discoveryQueryString}`;
        if (resetDiscoveryKeyRef.current === key) return;
        resetDiscoveryKeyRef.current = key;
        setAidPage(1);
        setAidHasNextPage(false);
        setAidTotal(0);
        setDirectoryPage(1);
        setDirectoryHasNextPage(false);
        setDirectoryTotal(0);
    }, [currentRoute, discoveryQueryString]);

    useEffect(() => {
        if (typeof window === 'undefined') {
            return undefined;
        }

        const handlePopState = () => {
            setCurrentRoute(readCurrentRoute());
            setIsNotFound(readNotFound());
            setHistoryVersion((version) => version + 1);
            const page = readPaginationPageFromUrl();
            setAidPage(page);
            setDirectoryPage(page);
            setDiscoveryState(
                readDiscoveryStateFromUrl(defaultShellDiscoveryState),
            );
            setSelectedMapPostId(undefined);
        };

        window.addEventListener('popstate', handlePopState);
        return () => {
            window.removeEventListener('popstate', handlePopState);
        };
    }, []);

    useEffect(() => {
        if (typeof window === 'undefined' || isNotFound) {
            return;
        }
        // A listing's address names the listing, or holds a provider's link, and carries no search.
        if (currentRoute === '/places' || currentRoute === '/confirm-listing') {
            initialUrlSync.current = false;
            return;
        }

        const page = currentRoute === '/resources' ? directoryPage
            : currentRoute === '/map' || currentRoute === '/feed' ? aidPage : 1;
        const pageParams = new URLSearchParams(discoveryQueryString);
        {
            const existing = new URLSearchParams(window.location.search);
            for (const key of ['uri', 'resource', 'connection', 'conversation', 'resourceName', 'group']) if (existing.has(key)) pageParams.set(key, existing.get(key)!);
        }
        if (page > 1) pageParams.set('page', String(page));
        else pageParams.delete('page');
        const nextUrl = `${currentRoute}${pageParams.toString() ? `?${pageParams.toString()}` : ''}${window.location.hash}`;
        const currentUrl = `${window.location.pathname}${window.location.search}`;

        if (nextUrl !== currentUrl) {
            if (initialUrlSync.current) window.history.replaceState({}, '', nextUrl);
            else window.history.pushState({}, '', nextUrl);
        }
        initialUrlSync.current = false;
    }, [aidPage, currentRoute, directoryPage, discoveryQueryString, isNotFound]);

    useEffect(() => {
        if ((currentRoute !== '/map' && currentRoute !== '/feed') || (currentRoute === '/map' && discoveryState.nearbyIntent !== 'requests')) {
            return undefined;
        }
        if (webDataMode === 'fixture') return undefined;
        if (
            !discoveryState.center &&
            currentRoute === '/feed' && discoveryState.feedTab === 'nearby'
        ) {
            setFeedRecords([]);
            setAidHasNextPage(false);
            setAidTotal(0);
            setAidDataOrigin('idle');
            setAidErrorMessage(undefined);
            setIsAidLoading(false);
            return undefined;
        }

        const controller = new AbortController();
        setIsAidLoading(true);
        setAidErrorMessage(undefined);

        void fetchFeedRecordPageFromApi(
            discoveryState,
            currentRoute === '/map' ? 'map' : 'feed',
            aidPage,
            controller.signal,
        )
            .then(async (result) => {
                if (controller.signal.aborted) {
                    return;
                }

                if (result.ok) {
                    const records = await Promise.all(
                        result.data.items.map(async (record) => {
                            if (
                                !currentUserDid ||
                                record.recipientDid !== currentUserDid
                            ) {
                                return record;
                            }
                            const lifecycle = await queryAidPostLifecycleViaApi(
                                record.aidPostUri,
                                controller.signal,
                            );
                            const lifecycleStatus = lifecycle.ok
                                ? lifecycleStatusFromValue(
                                      lifecycle.data.currentStatus,
                                  )
                                : lifecycle.code === 'NOT_FOUND'
                                  ? lifecycleStatusFromValue(record.card.status)
                                  : undefined;
                            const validTransitions = lifecycle.ok
                                ? lifecycle.data.validTransitions.flatMap(
                                      (value) => {
                                          const status =
                                              lifecycleStatusFromValue(value);
                                          return status ? [status] : [];
                                      },
                                  )
                                : lifecycle.code === 'NOT_FOUND'
                                  ? ([
                                        'open',
                                        'resolved',
                                    ] satisfies LifecycleStatus[])
                                  : undefined;
                            return lifecycleStatus
                                ? {
                                      ...record,
                                      card: {
                                          ...record.card,
                                          lifecycleStatus,
                                          ...(validTransitions
                                              ? { validTransitions }
                                              : {}),
                                          ...(lifecycle.ok
                                              ? {
                                                    timeline:
                                                        lifecycle.data.timeline.flatMap(
                                                            (entry) => {
                                                                const from =
                                                                    lifecycleStatusFromValue(
                                                                        entry.from,
                                                                    );
                                                                const to =
                                                                    lifecycleStatusFromValue(
                                                                        entry.to,
                                                                    );
                                                                return from &&
                                                                    to
                                                                    ? [
                                                                          {
                                                                              ...entry,
                                                                              from,
                                                                              to,
                                                                          } satisfies FeedStatusTransition,
                                                                      ]
                                                                    : [];
                                                            },
                                                        ),
                                                }
                                              : {}),
                                      },
                                  }
                                : record;
                        }),
                    );
                    if (controller.signal.aborted) return;
                    setFeedRecords((current) =>
                        aidPage === 1
                            ? appendDedupedPage([], records, (record) => record.aidPostUri)
                            : appendDedupedPage(current, records, (record) => record.aidPostUri),
                    );
                    setAidHasNextPage(result.data.hasNextPage);
                    setAidTotal(result.data.total);
                    setAidAggregates(result.data.aggregates);
                    setAidDataOrigin('api');
                    return;
                }

                setAidDataOrigin('unavailable');
                setAidErrorMessage(t('common.loadFailed'));
            })
            .finally(() => {
                if (!controller.signal.aborted) {
                    setIsAidLoading(false);
                }
            });

        return () => {
            controller.abort();
        };
    }, [aidPage, aidReload, currentRoute, currentUserDid, discoveryState, t]);

    useEffect(() => {
        if ((currentRoute !== '/resources' && currentRoute !== '/map') || (currentRoute === '/map' && discoveryState.nearbyIntent !== 'requests')) {
            return undefined;
        }
        if (webDataMode === 'fixture') return undefined;
        const controller = new AbortController();
        setIsDirectoryLoading(true);
        setDirectoryErrorMessage(undefined);

        void fetchDirectoryCardPageFromApi(discoveryState, directoryPage, controller.signal)
            .then((result) => {
                if (controller.signal.aborted) {
                    return;
                }

                if (result.ok) {
                    setResourceCards((current) =>
                        directoryPage === 1
                            ? appendDedupedPage([], result.data.items, (card) => card.uri)
                            : appendDedupedPage(current, result.data.items, (card) => card.uri),
                    );
                    setDirectoryHasNextPage(result.data.hasNextPage);
                    setDirectoryTotal(result.data.total);
                    setDirectoryDataOrigin('api');
                    return;
                }

                setDirectoryDataOrigin('unavailable');
                setDirectoryErrorMessage(t('common.loadFailed'));
            })
            .finally(() => {
                if (!controller.signal.aborted) {
                    setIsDirectoryLoading(false);
                }
            });

        return () => {
            controller.abort();
        };
    }, [currentRoute, directoryPage, directoryReload, discoveryState, t]);

    const navigate = (route: AppRoute) => {
        if (typeof window !== 'undefined') {
            const nextUrl = `${route}${discoveryQueryString}`;
            const currentUrl = `${window.location.pathname}${window.location.search}`;

            if (nextUrl !== currentUrl) {
                window.history.pushState({}, '', nextUrl);
            }
        }

        setIsNotFound(false);
        setCurrentRoute(route);
        ariaLive.routeChange(t(routeLabelKeys[route]));
    };

    const handleRouteClick = (
        event: MouseEvent<HTMLAnchorElement>,
        route: AppRoute,
    ) => {
        event.preventDefault();
        navigate(route);
    };

    const patchDiscoveryState = (patch: Partial<DiscoveryFilterState>) => {
        setDiscoveryState((current) =>
            applyDiscoveryFilterPatch(current, patch),
        );
    };

    const pushDiscoveryState = (patch: Partial<DiscoveryFilterState>) => {
        setDiscoveryState((current) => {
            const next = applyDiscoveryFilterPatch(current, patch);
            if (typeof window !== 'undefined') {
                const nextUrl = `${currentRoute}${serializeDiscoveryFilterState(next)}`;
                const currentUrl = `${window.location.pathname}${window.location.search}`;
                if (nextUrl !== currentUrl) {
                    window.history.pushState({}, '', nextUrl);
                }
            }
            return next;
        });
    };

    const applyLifecycleAction = (action: FeedLifecycleAction) => {
        setFeedRecords((current) => {
            const currentCards = current.map((record) => record.card);
            const nextCards = applyFeedLifecycleAction(currentCards, action);
            const currentById = new Map(
                current.map((record) => [record.card.id, record]),
            );

            return nextCards.map((card) => {
                const existing = currentById.get(card.id);
                if (existing) {
                    return {
                        ...existing,
                        card,
                    };
                }

                return {
                    aidPostUri: `at://${currentUserDid}/app.patchwork.aid.post/${card.id}`,
                    recipientDid: currentUserDid,
                    card,
                } satisfies FeedRecordEnvelope;
            });
        });
    };

    const openChatFromRecord = (
        record: FeedRecordEnvelope,
        surface: ChatEntrySurface,
    ) => {
        setChatIntent({
            aidPostUri: record.aidPostUri,
            aidPostTitle: record.card.title,
            recipientDid: record.recipientDid,
            initiatedFrom: surface,
        });
        setChatState(defaultChatLaunchState);
        setChatRequestPreview(undefined);
        navigate('/chat');
    };

    const launchChat = async () => {
        if (!chatIntent) {
            return;
        }

        const request = buildChatInitiationRequest(chatIntent, currentUserDid);
        setChatRequestPreview(JSON.stringify(request, null, 2));

        setChatState((current) =>
            reduceChatLaunchState(current, {
                type: 'submit',
                intent: chatIntent,
            }),
        );

        const apiResult = await initiateChatViaApi({
            aidPostUri: chatIntent.aidPostUri,
            initiatedByDid: currentUserDid,
            recipientDid: chatIntent.recipientDid,
            initiatedFrom: chatIntent.initiatedFrom,
            allowInitiation: hasChatPermission,
            supportsAtprotoChat: !forceChatFallback,
            now: nowIso(),
        });

        if (!apiResult.ok) {
            setChatState((current) =>
                reduceChatLaunchState(current, {
                    type: 'failure',
                    intent: chatIntent,
                    errorMessage: apiResult.error,
                }),
            );
            return;
        }

        const fallbackNotice = apiResult.data.fallbackNotice;
        const fallbackTransport = fallbackNotice?.transportPath;

        setChatState((current) =>
            reduceChatLaunchState(current, {
                type: 'success',
                intent: chatIntent,
                result: {
                    conversationUri: apiResult.data.conversationUri,
                    created: apiResult.data.created,
                    transportPath: apiResult.data.transportPath,
                    fallbackNotice:
                        fallbackTransport &&
                        fallbackTransport !== 'atproto-direct'
                            ? {
                                  code: 'RECIPIENT_CAPABILITY_MISSING',
                                  message: fallbackNotice.message,
                                  safeForUser: true,
                                  transportPath: fallbackTransport,
                              }
                            : undefined,
                },
            }),
        );
    };

    const resetChat = () => {
        setChatState(defaultChatLaunchState);
        setChatIntent(undefined);
        setChatRequestPreview(undefined);
    };

    const retryPublicSync = () => {
        const failure = publicSyncFailure;
        if (!failure || !failure.expectedCid) return;
        setPublicSyncRetrying(true);
        void reconcileAidPostStatusViaApi({
            uri: failure.postUri,
            expectedCid: failure.expectedCid,
            updatedAt: failure.updatedAt,
        }).then((result) => {
            setPublicSyncRetrying(false);
            if (!result.ok) {
                setPublicSyncFailure({
                    ...failure,
                    message: `${result.code}: ${result.error}`,
                });
                return;
            }
            setFeedRecords((current) =>
                replaceRecordFromAtResult(current, result.data),
            );
            setPublicSyncFailure(undefined);
        });
    };

    const requiresAuthentication = authenticatedRoutes.has(currentRoute);
    const navRoutes = resolveNavRoutes(webDataMode, auth.session ?? undefined);

    const renderContent = (): ReactNode => {
        if (isNotFound) {
            return (
                <>
                    <PageHeader
                        title={t('runtime.notFoundTitle')}
                        description={t('runtime.notFoundHelp')}
                    />
                    <div className='flex flex-wrap gap-2'>
                        <ButtonLink
                            href='/'
                            onClick={(event) => handleRouteClick(event, '/')}
                        >
                            {t('runtime.notFoundHome')}
                        </ButtonLink>
                        <ButtonLink
                            href='/map'
                            variant='secondary'
                            onClick={(event) => handleRouteClick(event, '/map')}
                        >
                            {t('runtime.notFoundMap')}
                        </ButtonLink>
                    </div>
                </>
            );
        }
        if (requiresAuthentication && !auth.session) {
            const gateKey = gateCopyKeys[currentRoute];
            const resourceName = currentRoute === '/posting'
                ? new URLSearchParams(window.location.search).get('resourceName')
                : null;
            return (
                <>
                    <PageHeader
                        title={
                            gateKey
                                ? t(`runtime.gate.${gateKey}.title`)
                                : t(routeLabelKeys[currentRoute])
                        }
                    />
                    <EmptyState
                        region
                        title={t('runtime.signInRequired')}
                        actions={
                            <ButtonLink
                                href={`/login?returnTo=${encodeURIComponent(`${currentRoute}${window.location.search}`)}`}
                            >
                                {t('runtime.signInContinue')}
                            </ButtonLink>
                        }
                    >
                        <p>
                            {gateKey
                                ? t(`runtime.gate.${gateKey}.help`)
                                : t('runtime.signInHelp')}
                        </p>
                        {resourceName && (
                            <p className='mt-2'>{t('posting.resourceContext', { name: resourceName })}</p>
                        )}
                    </EmptyState>
                </>
            );
        }
        if (auth.session && webDataMode !== 'fixture' && onboardingError) {
            return (
                <Surface title={t('runtime.onboardingUnavailable')}>
                    <p role='alert'>
                        {t('runtime.onboardingError', { error: onboardingError })}
                    </p>
                </Surface>
            );
        }
        if (auth.session && webDataMode !== 'fixture' && consentRequired === undefined) {
            return (
                <Surface title={t('runtime.checkingPolicies')}>
                    <p role='status'>{t('runtime.loadingConsent')}</p>
                </Surface>
            );
        }
        if (auth.session && webDataMode !== 'fixture' && consentRequired) {
            return (
                <PolicyConsentGate
                    onAccepted={() => {
                        setConsentRequired(false);
                        setOnboardingError(undefined);
                    }}
                />
            );
        }
        if (maintenanceStatus?.active && currentRoute === '/posting') {
            return (
                <Surface title={t('runtime.paused')}>
                    <p role='alert'>{maintenanceStatus.publicMessage}</p>
                    <p className='mt-2 text-sm text-mh-textMuted'>
                        {t('runtime.pausedHelp')}
                    </p>
                </Surface>
            );
        }
        switch (currentRoute) {
            case '/requests/view': return <RequestDetail />;
            case '/requests/mine': return <MyRequests />;
            case '/map':
                return (
                    <MapRoute
                        aggregates={aidAggregates}
                        discoveryState={discoveryState}
                        onPatchDiscovery={patchDiscoveryState}
                        onPushDiscovery={pushDiscoveryState}
                        feedRecords={feedRecords}
                        resourceCards={resourceCards}
                        resourceErrorMessage={directoryErrorMessage}
                        isLoading={isAidLoading}
                        errorMessage={aidErrorMessage}
                        dataOrigin={aidDataOrigin}
                        onRetry={() => setAidReload((value) => value + 1)}
                        hasNextPage={aidHasNextPage}
                        total={aidTotal}
                        onLoadMore={() => setAidPage((page) => page + 1)}
                        onRetryResources={() => setDirectoryReload((value) => value + 1)}
                        selectedPostId={selectedMapPostId}
                        onSelectPost={setSelectedMapPostId}
                        onOpenChat={openChatFromRecord}
                        onTriageAction={(postId, action) => {
                            const nextStatus: AidStatus =
                                action === 'mark_in_progress'
                                    ? 'in-progress'
                                    : action === 'mark_resolved'
                                      ? 'resolved'
                                      : 'open';

                            if (action !== 'contact_helper') {
                                applyLifecycleAction({
                                    action: 'edit',
                                    id: postId,
                                    patch: {
                                        status: nextStatus,
                                        updatedAt: nowIso(),
                                    },
                                });
                            }
                        }}
                    />
                );
            case '/feed':
                return (
                    <FeedRoute
                        discoveryState={discoveryState}
                        onPatchDiscovery={patchDiscoveryState}
                        feedRecords={feedRecords}
                        isLoading={isAidLoading}
                        errorMessage={aidErrorMessage}
                        dataOrigin={aidDataOrigin}
                        onRetry={() => setAidReload((value) => value + 1)}
                        hasNextPage={aidHasNextPage}
                        total={aidTotal}
                        onLoadMore={() => setAidPage((page) => page + 1)}
                        publicSyncFailure={publicSyncFailure}
                        publicSyncRetrying={publicSyncRetrying}
                        onRetryPublicSync={retryPublicSync}
                        onNavigate={navigate}
                        onOpenChat={openChatFromRecord}
                        onUpdateCard={(id, patch) => {
                            applyLifecycleAction({
                                action: 'edit',
                                id,
                                patch,
                            });
                        }}
                        onReplaceRecord={(replacement) =>
                            setFeedRecords((current) =>
                                current.map((record) =>
                                    record.aidPostUri === replacement.aidPostUri
                                        ? replacement
                                        : record,
                                ),
                            )
                        }
                        onDeleteRecord={(aidPostUri) =>
                            setFeedRecords((current) =>
                                current.filter(
                                    (record) => record.aidPostUri !== aidPostUri,
                                ),
                            )
                        }
                        onTransition={(id, postUri, targetStatus) => {
                            const record = feedRecords.find(
                                (candidate) => candidate.aidPostUri === postUri,
                            );
                            const updatedAt = nowIso();
                            setPublicSyncFailure(undefined);
                            void transitionAidPostViaApi({
                                postUri,
                                targetStatus,
                                now: updatedAt,
                            }).then((result) => {
                                if (result.ok) {
                                    applyLifecycleAction({
                                        action: 'transition',
                                        id,
                                        targetStatus,
                                        actorDid: result.data.transition.actorDid,
                                        actorRole: result.data.transition.actorRole,
                                    });
                                    if (!record?.cid) {
                                        setAidErrorMessage(t('feed.indexedUnavailable'));
                                        return;
                                    }
                                    void reconcileAidPostStatusViaApi({
                                        uri: postUri,
                                        expectedCid: record.cid,
                                        updatedAt,
                                    }).then((syncResult) => {
                                        if (!syncResult.ok) {
                                            setPublicSyncFailure({
                                                postUri,
                                                expectedCid: record.cid!,
                                                updatedAt,
                                                message: `${syncResult.code}: ${syncResult.error}`,
                                            });
                                            return;
                                        }
                                        setFeedRecords((current) =>
                                            replaceRecordFromAtResult(
                                                current,
                                                syncResult.data,
                                            ),
                                        );
                                        setPublicSyncFailure(undefined);
                                    });
                                }
                            });
                        }}
                        currentUserDid={currentUserDid}
                    />
                );
            case '/posting':
                return (
                        <PostingRoute
                            location={discoveryState.center ? {
                                center: discoveryState.center,
                                areaLabel:
                                    discoveryState.areaLabel ??
                                    String(t('discovery.areaUnknown')),
                            } : undefined}
                            onCreateRecord={(record) => {
                                setFeedRecords((current) => [record, ...current]);
                                patchDiscoveryState({
                                    text: record.card.title,
                                    feedTab: 'latest',
                                });
                            }}
                            onNavigate={navigate}
                            onCreateViaApi={createAidPostViaApi}
                        />

                );
            case '/resources':
                return (
                    <ResourceRoute
                        discoveryState={discoveryState}
                        onPatchDiscovery={patchDiscoveryState}
                        isLoading={isDirectoryLoading}
                        errorMessage={directoryErrorMessage}
                        dataOrigin={directoryDataOrigin}
                        onRetry={() => setDirectoryReload((value) => value + 1)}
                        hasNextPage={directoryHasNextPage}
                        total={directoryTotal}
                        onLoadMore={() => setDirectoryPage((page) => page + 1)}
                        resourceCards={resourceCards}
                        currentUserDid={currentUserDid}
                    />
                );
            case '/places':
                return <PlaceRoute appTitle={appTitle} />;
            case '/confirm-listing':
                return <ConfirmListingRoute />;
            case '/volunteer':
                return (
                    webDataMode === 'fixture' ? (
                        <LegacyFixtureVolunteerRoute did={currentUserDid} />
                    ) : (
                        <VolunteerRoute
                            did={currentUserDid}
                            historyVersion={historyVersion}
                        />
                    )
                );
            case '/organizations':
                return (
                    <OrganizationsRoute did={currentUserDid} />
                );
            case '/verification':
                return (
                    <VerificationRoute did={currentUserDid} />
                );
            case '/inbox':
                return (
                    <CoordinationInboxRoute did={currentUserDid} />
                );
            case '/scheduling':
                return (
                    <CoordinationSchedulingRoute did={currentUserDid} />
                );
            case '/notifications':
                return (
                    <NotificationCenterRoute />
                );
            case '/moderation':
                return (
                    <ModeratorConsoleRoute
                        onMaintenanceChanged={setMaintenanceStatus}
                        currentUserDid={currentUserDid}
                    />
                );
            case '/groups':
                return (
                    <ProductionGroups />
                );
            case '/chat':
                return (
                    webDataMode === 'fixture' ? (
                        <ChatRoute
                            currentUserDid={currentUserDid}
                            hasPermission={hasChatPermission}
                            onTogglePermission={setHasChatPermission}
                            forceFallback={forceChatFallback}
                            onToggleFallback={setForceChatFallback}
                            intent={chatIntent}
                            state={chatState}
                            requestPreview={chatRequestPreview}
                            onLaunch={launchChat}
                            onReset={resetChat}
                        />
                    ) : (
                        <ProductionChat currentUserDid={currentUserDid} />
                    )
                );
            case '/settings':
                return (
                    webDataMode === 'fixture' ? (
                        <SettingsRoute currentUserDid={currentUserDid} />
                    ) : (
                        <AccountPrivacyRoute onDeactivated={auth.restore} />
                    )
                );
            case '/support':
                return <SupportRoute />;
            case '/support/thanks':
                return <SupportThanksRoute />;
            case '/support/cancelled':
                return <SupportCancelledRoute />;
            case '/legal/terms':
            case '/legal/privacy':
            case '/legal/community-guidelines':
                return (
                    <LegalPolicyRoute route={currentRoute} />
                );
            default:
                return (
                    <DashboardRoute
                        onNavigate={navigate}
                        discoveryState={discoveryState}
                        onPatchDiscovery={patchDiscoveryState}
                    />
                );
        }
    };
    const content = renderContent();

    return (
        <AppShell
            appTitle={appTitle}
            currentRoute={currentRoute}
            isNotFound={isNotFound}
            navRoutes={navRoutes}
            auth={{
                status: auth.status,
                session: auth.session,
                onLogout: () => void auth.logout(),
            }}
            locale={locale}
            onChangeLocale={changeLocale}
            onRouteClick={handleRouteClick}
            mainContentRef={mainContentRef}
            notices={
                maintenanceStatus?.active || !isOnline ? (
                    <>
                        {maintenanceStatus?.active ? (
                            <Banner tone='danger' title={t('runtime.readOnly')}>
                                {maintenanceStatus.publicMessage}{' '}
                                {t('runtime.readOnlyHelp')}
                            </Banner>
                        ) : null}
                        {!isOnline ? (
                            <Banner tone='warning' live='alert' title={t('runtime.offline')}>
                                {t('runtime.offlineHelp')}
                            </Banner>
                        ) : null}
                    </>
                ) : undefined
            }
        >
            {content}
        </AppShell>
    );
};
