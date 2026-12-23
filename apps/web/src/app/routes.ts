import { placeResourceUri } from '@patchwork/shared/client';
import type { WebDataMode } from '../features/data-mode';

export const appRoutes = [
    '/',
    '/map',
    '/requests/view',
    '/requests/mine',
    '/feed',
    '/resources',
    '/places',
    '/confirm-listing',
    '/volunteer',
    '/organizations',
    '/verification',
    '/posting',
    '/chat',
    '/settings',
    '/moderation',
    '/inbox',
    '/notifications',
    '/scheduling',
    '/groups',
    '/support',
    '/support/thanks',
    '/support/cancelled',
    '/legal/terms',
    '/legal/privacy',
    '/legal/community-guidelines',
] as const;

export type AppRoute = (typeof appRoutes)[number];

export const routeLabelKeys: Readonly<Record<AppRoute, string>> = {
    '/': 'route.home',
    '/map': 'route.map',
    '/requests/view': 'route.requestDetails',
    '/requests/mine': 'route.myRequests',
    '/feed': 'route.feed',
    '/resources': 'route.resources',
    '/places': 'route.place',
    '/confirm-listing': 'route.confirmListing',
    '/volunteer': 'route.volunteer',
    '/organizations': 'route.organizations',
    '/verification': 'route.verification',
    '/posting': 'route.posting',
    '/chat': 'route.chat',
    '/settings': 'route.settings',
    '/moderation': 'route.moderation',
    '/inbox': 'route.inbox',
    '/notifications': 'route.notifications',
    '/scheduling': 'route.scheduling',
    '/groups': 'route.groups',
    '/support': 'route.support',
    '/support/thanks': 'route.supportThanks',
    '/support/cancelled': 'route.supportCancelled',
    '/legal/terms': 'route.terms',
    '/legal/privacy': 'route.privacy',
    '/legal/community-guidelines': 'route.guidelines',
};

export const legalRoutes = [
    '/legal/terms',
    '/legal/privacy',
    '/legal/community-guidelines',
] as const satisfies readonly AppRoute[];

export type LegalRoute = (typeof legalRoutes)[number];

export const isLegalRoute = (route: AppRoute): route is LegalRoute =>
    (legalRoutes as readonly AppRoute[]).includes(route);

/** Routes that render a sign-in prompt when no session is present. */
export const authenticatedRoutes: ReadonlySet<AppRoute> = new Set<AppRoute>([
    '/posting',
    '/requests/mine',
    '/chat',
    '/inbox',
    '/scheduling',
    '/notifications',
    '/moderation',
    '/groups',
    '/settings',
]);

export const primaryRoutes: readonly AppRoute[] = [
    '/',
    '/map',
    '/feed',
    '/resources',
];

const fixtureAccountRoutes: readonly AppRoute[] = [
    '/volunteer',
    '/chat',
    '/settings',
];

const productionAccountRoutes: readonly AppRoute[] = [
    '/inbox',
    '/notifications',
    '/moderation',
    '/settings',
];

/** Reached from links and Stripe redirects, never from the navigation menus. */
const unlistedRoutes: readonly AppRoute[] = [
    '/places',
    '/confirm-listing',
    '/support',
    '/support/thanks',
    '/support/cancelled',
];

const fixtureSecondaryRoutes = appRoutes.filter(
    (route) =>
        !primaryRoutes.includes(route) &&
        !unlistedRoutes.includes(route) &&
        !fixtureAccountRoutes.includes(route) &&
        !isLegalRoute(route),
);

export interface NavSession {
    role?: string;
}

export interface NavRouteGroups {
    primary: readonly AppRoute[];
    account: readonly AppRoute[];
    secondary: readonly AppRoute[];
}

export const resolveNavRoutes = (
    dataMode: WebDataMode,
    session: NavSession | undefined,
): NavRouteGroups => {
    if (dataMode === 'fixture') {
        return {
            primary: primaryRoutes,
            account: fixtureAccountRoutes,
            secondary: fixtureSecondaryRoutes,
        };
    }
    if (!session) {
        return {
            primary: primaryRoutes,
            account: [],
            secondary: ['/volunteer', '/organizations'],
        };
    }
    const canModerate =
        session.role === 'admin' || session.role === 'moderator';
    return {
        primary: primaryRoutes,
        account: productionAccountRoutes.filter(
            (route) => route !== '/moderation' || canModerate,
        ),
        secondary: [
            '/volunteer',
            '/organizations',
            '/posting',
            '/verification',
            '/chat',
            '/scheduling',
            '/groups',
        ],
    };
};

const routeAliases: Readonly<Record<string, AppRoute>> = {
    '/nearby': '/map',
    '/activity': '/inbox',
};

export const normalizeRoute = (pathname: string): AppRoute =>
    placeResourceUri(pathname) ? '/places' :
    routeAliases[pathname] ?? appRoutes.find((route) => route === pathname) ?? '/';

/** False for a path the shell has no page for; the shell then shows "not found". */
export const isKnownPath = (pathname: string): boolean =>
    pathname in routeAliases ||
    placeResourceUri(pathname) !== undefined ||
    (pathname !== '/places' && (appRoutes as readonly string[]).includes(pathname));

/** What signing in unlocks on each gated route (`runtime.gate.<key>`). */
export const gateCopyKeys: Readonly<Partial<Record<AppRoute, string>>> = {
    '/posting': 'posting',
    '/requests/mine': 'myRequests',
    '/chat': 'chat',
    '/inbox': 'inbox',
    '/scheduling': 'scheduling',
    '/notifications': 'notifications',
    '/moderation': 'moderation',
    '/groups': 'groups',
    '/settings': 'settings',
};

export const readCurrentRoute = (): AppRoute => {
    if (typeof window === 'undefined') {
        return '/';
    }
    return normalizeRoute(window.location.pathname);
};
