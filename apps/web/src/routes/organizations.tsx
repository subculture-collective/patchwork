import { PublicResourceClaimManagement } from '../features/public-resource-claims';
import {
    useCallback,
    useEffect,
    useState,
    type FormEvent,
} from 'react';
import { StatusMessage } from '../components/StatusMessage';
import { Button, ButtonLink } from '../components/Button';
import { Input } from '../components/Input';
import {
    type MyOrganization,
    type OrganizationMember,
    type OrganizationStewardship,
    type PublicOrganization,
    acceptOrganizationInvitationViaApi,
    assignOrganizationStewardshipViaApi,
    createOrganizationViaApi,
    fetchMyOrganizationsViaApi,
    fetchOrganizationMembersViaApi,
    fetchOrganizationsViaApi,
    fetchOrganizationStewardshipsViaApi,
    inviteOrganizationMemberViaApi,
    reconfirmOrganizationStewardshipViaApi,
    removeOrganizationMemberViaApi,
    updateOrganizationMemberRoleViaApi,
    fetchOrganizationResourcesViaApi,
    type OrganizationResource,
    type ResolvedIdentity,
    fetchEligibleOrganizationsViaApi,
} from '../features/api-client';
import { OrganizationDonate, OrganizationPaymentsPanel, useSupportOptions } from './support';
import { IdentityField } from '../features/identity/IdentityField';
import { AccountName, accountLabel } from '../features/identity/AccountName';
import { useHandles } from '../features/identity/useHandles';
import { useLocale } from '../i18n';
import {
    formatLocalizedLabel,
} from '../features/shell-shared';
import { Surface } from '../components/Surface';
import { PageHeader } from '../components/PageHeader';

const organizationAdminRoles = new Set(['owner', 'admin']);
const stewardCapableRoles = new Set(['owner', 'admin', 'steward']);

export const OrganizationsRoute = ({ did }: { did: string }) => {
    const { t, fmt } = useLocale();
    const [organizations, setOrganizations] = useState<PublicOrganization[]>(
        [],
    );
    const [mine, setMine] = useState<MyOrganization[]>([]);
    const [members, setMembers] = useState<OrganizationMember[]>([]);
    const [stewardships, setStewardships] = useState<OrganizationStewardship[]>(
        [],
    );
    const [selectedId, setSelectedId] = useState('');
    const [searchText, setSearchText] = useState('');
    const [status, setStatus] = useState(t('organizations.loading'));
    const [actionStatus, setActionStatus] = useState<string>();
    const [name, setName] = useState('');
    const [description, setDescription] = useState('');
    const [invitee, setInvitee] = useState<ResolvedIdentity>();
    const [inviteResetKey, setInviteResetKey] = useState(0);
    const [resources, setResources] = useState<OrganizationResource[]>([]);
    const [inviteRole, setInviteRole] = useState<
        'admin' | 'steward' | 'member'
    >('steward');
    const [invitation, setInvitation] = useState<{ organizationId: string; token: string }>();
    const [acceptToken, setAcceptToken] = useState('');
    const [resourceUri, setResourceUri] = useState('');
    const [stewardDid, setStewardDid] = useState('');
    const { options: supportOptions } = useSupportOptions();
    const [eligibleIds, setEligibleIds] = useState<ReadonlySet<string>>(new Set());

    const loadPublic = useCallback(async () => {
        setStatus(t('organizations.loading'));
        const result = await fetchOrganizationsViaApi(searchText);
        if (!result.ok) {
            setStatus(`${t('common.error')}: ${t('common.requestFailed')}`);
            return;
        }
        setOrganizations(result.data);
        setStatus(
            result.data.length
                ? t('organizations.results', { count: result.data.length })
                : t('organizations.noResults'),
        );
    }, [searchText, t]);

    const loadPrivate = useCallback(async () => {
        if (!did) {
            setMine([]);
            setMembers([]);
            setStewardships([]);
            setResources([]);
            return;
        }
        const result = await fetchMyOrganizationsViaApi();
        if (!result.ok) {
            setActionStatus(
                `${t('common.error')}: ${t('common.requestFailed')}`,
            );
            return;
        }
        setMine(result.data);
        // Stripe onboarding returns to /organizations?payments=<organization id>.
        const returnedFrom =
            typeof window === 'undefined' ? null
            : new URLSearchParams(window.location.search).get('payments');
        const nextSelected = result.data.some((item) => item.id === selectedId)
            ? selectedId
            : result.data.some((item) => item.id === returnedFrom)
              ? returnedFrom!
              : (result.data[0]?.id ?? '');
        setSelectedId(nextSelected);
        if (!nextSelected) {
            setMembers([]);
            setStewardships([]);
            setResources([]);
            return;
        }
        const [memberResult, stewardshipResult, resourceResult] =
            await Promise.all([
                fetchOrganizationMembersViaApi(nextSelected),
                fetchOrganizationStewardshipsViaApi(nextSelected),
                fetchOrganizationResourcesViaApi(nextSelected),
            ]);
        if (memberResult.ok) setMembers(memberResult.data);
        if (stewardshipResult.ok) setStewardships(stewardshipResult.data);
        // Members below steward cannot list resources; the picker stays empty.
        setResources(resourceResult.ok ? resourceResult.data : []);
    }, [did, selectedId, t]);

    useEffect(() => {
        void loadPublic();
    }, [loadPublic]);

    useEffect(() => {
        if (!supportOptions?.paymentsEnabled || organizations.length === 0) {
            setEligibleIds(new Set());
            return;
        }
        const controller = new AbortController();
        void fetchEligibleOrganizationsViaApi(
            organizations.map((organization) => organization.id),
            controller.signal,
        ).then((result) => {
            if (!controller.signal.aborted) setEligibleIds(new Set(result.ok ? result.data : []));
        });
        return () => controller.abort();
    }, [organizations, supportOptions]);

    useEffect(() => {
        void loadPrivate();
    }, [loadPrivate]);

    useEffect(() => setInvitation(undefined), [selectedId]);

    const selected = mine.find((item) => item.id === selectedId);
    const handles = useHandles(members.map((member) => member.memberDid));
    const resourceNames = new Map(
        resources.map((resource) => [resource.uri, resource.name]),
    );
    const canAdmin = selected
        ? organizationAdminRoles.has(selected.membership.role)
        : false;

    const createOrganization = async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        setActionStatus(t('organizations.creating'));
        const result = await createOrganizationViaApi({ name, description });
        if (!result.ok) {
            setActionStatus(
                `${t('common.error')}: ${t('common.requestFailed')}`,
            );
            return;
        }
        setName('');
        setDescription('');
        setSelectedId(result.data.organization.id);
        setActionStatus(t('organizations.created'));
        await Promise.all([loadPublic(), loadPrivate()]);
    };

    const invite = async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        if (!selected || !invitee) return;
        setActionStatus(t('organizations.creatingInvitation'));
        const result = await inviteOrganizationMemberViaApi({
            organizationId: selected.id,
            inviteeDid: invitee.did,
            role: inviteRole,
        });
        if (!result.ok) {
            setActionStatus(
                `${t('common.error')}: ${t('common.requestFailed')}`,
            );
            return;
        }
        setInvitation({ organizationId: selected.id, token: result.data.token });
        setInvitee(undefined);
        setInviteResetKey((key) => key + 1);
        setActionStatus(t('organizations.invitationCreated'));
        await loadPrivate();
    };

    const acceptInvitation = async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        setActionStatus(t('organizations.accepting'));
        const result = await acceptOrganizationInvitationViaApi(acceptToken);
        if (!result.ok) {
            setActionStatus(
                `${t('common.error')}: ${t('common.requestFailed')}`,
            );
            return;
        }
        setAcceptToken('');
        setSelectedId(result.data.organizationId);
        setActionStatus(t('organizations.accepted'));
        await loadPrivate();
    };

    const assignStewardship = async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        if (!selected) return;
        setActionStatus(t('organizations.assigning'));
        const result = await assignOrganizationStewardshipViaApi({
            organizationId: selected.id,
            resourceUri,
            stewardDid,
        });
        if (!result.ok) {
            setActionStatus(
                `${t('common.error')}: ${t('common.requestFailed')}`,
            );
            return;
        }
        setResourceUri('');
        setStewardDid('');
        setActionStatus(t('organizations.assigned'));
        await loadPrivate();
    };

    const reconfirm = async (item: OrganizationStewardship) => {
        setActionStatus(t('organizations.reconfirming'));
        const result = await reconfirmOrganizationStewardshipViaApi({
            organizationId: item.organizationId,
            stewardshipId: item.id,
        });
        if (!result.ok) {
            setActionStatus(
                `${t('common.error')}: ${t('common.requestFailed')}`,
            );
            return;
        }
        setActionStatus(t('organizations.reconfirmed'));
        await loadPrivate();
    };

    const updateMemberRole = async (
        member: OrganizationMember,
        role: 'admin' | 'steward' | 'member',
    ) => {
        setActionStatus(t('organizations.updatingRole'));
        const result = await updateOrganizationMemberRoleViaApi({
            organizationId: member.organizationId,
            memberDid: member.memberDid,
            role,
        });
        if (!result.ok) {
            setActionStatus(
                `${t('common.error')}: ${t('common.requestFailed')}`,
            );
            return;
        }
        setActionStatus(t('organizations.roleUpdated'));
        await loadPrivate();
    };

    const removeMember = async (member: OrganizationMember) => {
        setActionStatus(t('organizations.removingMember'));
        const result = await removeOrganizationMemberViaApi({
            organizationId: member.organizationId,
            memberDid: member.memberDid,
        });
        if (!result.ok) {
            setActionStatus(
                `${t('common.error')}: ${t('common.requestFailed')}`,
            );
            return;
        }
        setActionStatus(t('organizations.memberRemoved'));
        await loadPrivate();
    };

    return (
        <section className='space-y-6'>
            <PageHeader
                title={t('organizations.heading')}
                description={t('organizations.description')}
            />

            <Surface title={String(t('organizations.find'))}>
                <form
                    className='flex flex-wrap items-end gap-2'
                    onSubmit={(event) => {
                        event.preventDefault();
                        void loadPublic();
                    }}
                >
                    <label className='grow text-sm font-bold'>
                        {t('organizations.search')}
                        <Input
                            value={searchText}
                            onChange={(event) =>
                                setSearchText(event.target.value)
                            }
                        />
                    </label>
                    <Button type='submit'>
                        {t('organizations.submitSearch')}
                    </Button>
                </form>
                <StatusMessage message={status} className='mt-3' />
                <div className='mt-4 grid gap-3 sm:grid-cols-2'>
                    {organizations.map((organization) => (
                        <Surface as='article' tone='quiet' key={organization.id} title={organization.name}>
                            <p className='text-sm'>
                                {organization.description}
                            </p>
                            <p className='mt-2 text-xs font-bold text-mh-textMuted'>
                                {t('organizations.origin', {
                                    origin: formatLocalizedLabel(
                                        t,
                                        organization.origin,
                                    ),
                                })}
                            </p>
                            {organization.provenance ? (
                                <p className='mt-1 text-xs text-mh-textMuted'>
                                    {t('organizations.source')}{' '}
                                    <a
                                        className='mh-link'
                                        href={organization.provenance.sourceUrl}
                                        rel='noreferrer'
                                        target='_blank'
                                    >
                                        {t('organizations.authoritative')}
                                    </a>{' '}
                                    ·{' '}
                                    {fmt.shortDate(
                                        organization.provenance.lastVerifiedAt,
                                    )}
                                </p>
                            ) : null}
                            <p className='mt-2 text-xs text-mh-textMuted'>
                                {organization.nonEndorsementLabel}
                            </p>
                            {supportOptions?.paymentsEnabled && eligibleIds.has(organization.id) ? (
                                <OrganizationDonate
                                    organizationId={organization.id}
                                    organizationName={organization.name}
                                    options={supportOptions}
                                />
                            ) : null}
                        </Surface>
                    ))}
                </div>
            </Surface>

            {did ? (
                <>
                    <Surface title={String(t('organizations.join'))}>
                        <form
                            className='flex flex-wrap items-end gap-2'
                            onSubmit={acceptInvitation}
                        >
                            <label className='grow text-sm font-bold'>
                                {t('organizations.token')}
                                <Input
                                    value={acceptToken}
                                    onChange={(event) =>
                                        setAcceptToken(event.target.value)
                                    }
                                />
                            </label>
                            <Button type='submit'>
                                {t('organizations.accept')}
                            </Button>
                        </form>
                    </Surface>

                    <Surface title={String(t('organizations.create'))}>
                        <form
                            className='space-y-3'
                            onSubmit={createOrganization}
                        >
                            <label className='block text-sm font-bold'>
                                {t('organizations.name')}
                                <Input
                                    value={name}
                                    onChange={(event) =>
                                        setName(event.target.value)
                                    }
                                />
                            </label>
                            <label className='block text-sm font-bold'>
                                {t('organizations.descriptionLabel')}
                                <textarea
                                    className='mh-input mt-1 min-h-24 w-full px-3 py-2'
                                    value={description}
                                    onChange={(event) =>
                                        setDescription(event.target.value)
                                    }
                                />
                            </label>
                            <Button type='submit'>
                                {t('organizations.createAction')}
                            </Button>
                        </form>
                    </Surface>

                    {mine.length ? (
                        <Surface title={String(t('organizations.manage'))}>
                            <label className='block text-sm font-bold'>
                                {t('organizations.organization')}
                                <select
                                    className='mh-input mt-1 w-full px-3 py-2'
                                    value={selectedId}
                                    onChange={(event) =>
                                        setSelectedId(event.target.value)
                                    }
                                >
                                    {mine.map((item) => (
                                        <option key={item.id} value={item.id}>
                                            {item.name} · {item.membership.role}
                                        </option>
                                    ))}
                                </select>
                            </label>
                            {selected ? (
                                <>
                                    <p className='mt-3 text-sm'>
                                        {t('organizations.role', {
                                            role: formatLocalizedLabel(
                                                t,
                                                selected.membership.role,
                                            ),
                                        })}
                                    </p>
                                    {canAdmin && supportOptions?.paymentsEnabled ? (
                                        <div className='mt-3'>
                                            <OrganizationPaymentsPanel organizationId={selected.id} />
                                        </div>
                                    ) : null}
                                    <ul className='mt-3 space-y-2 text-sm'>
                                        {members.map((member) => {
                                            const canManageMember =
                                                canAdmin &&
                                                member.role !== 'owner' &&
                                                (selected.membership.role ===
                                                    'owner' ||
                                                    member.role !== 'admin');
                                            return (
                                                <li
                                                    key={member.memberDid}
                                                    className='flex flex-wrap items-center gap-2'
                                                >
                                                    <span>
                                                        <AccountName
                                                            did={member.memberDid}
                                                            handles={handles}
                                                        />{' '}
                                                        ·{' '}
                                                        {formatLocalizedLabel(
                                                            t,
                                                            member.role,
                                                        )}
                                                    </span>
                                                    {canManageMember ? (
                                                        <>
                                                            <label className='text-xs font-bold'>
                                                                {t(
                                                                    'organizations.roleFor',
                                                                    {
                                                                        did: accountLabel(
                                                                            member.memberDid,
                                                                            handles,
                                                                        ),
                                                                    },
                                                                )}
                                                                <select
                                                                    className='mh-input ml-2 px-2 py-1'
                                                                    value={
                                                                        member.role
                                                                    }
                                                                    onChange={(
                                                                        event,
                                                                    ) =>
                                                                        void updateMemberRole(
                                                                            member,
                                                                            event
                                                                                .target
                                                                                .value as
                                                                                | 'admin'
                                                                                | 'steward'
                                                                                | 'member',
                                                                        )
                                                                    }
                                                                >
                                                                    {selected.membership.role === 'owner' ? (
                                                                        <option value='admin'>
                                                                            {t('organizations.admin')}
                                                                        </option>
                                                                    ) : null}
                                                                    <option value='steward'>
                                                                        {t(
                                                                            'organizations.steward',
                                                                        )}
                                                                    </option>
                                                                    <option value='member'>
                                                                        {t(
                                                                            'organizations.member',
                                                                        )}
                                                                    </option>
                                                                </select>
                                                            </label>
                                                            <Button
                                                                type='button'
                                                                variant='neutral'
                                                                onClick={() =>
                                                                    void removeMember(
                                                                        member,
                                                                    )
                                                                }
                                                            >
                                                                {t(
                                                                    'organizations.remove',
                                                                )}{' '}
                                                                {accountLabel(member.memberDid, handles)}
                                                            </Button>
                                                        </>
                                                    ) : null}
                                                </li>
                                            );
                                        })}
                                    </ul>

                                    {canAdmin ? (
                                        <div className='mt-5 grid gap-5 lg:grid-cols-2'>
                                            <form
                                                className='space-y-3'
                                                onSubmit={invite}
                                            >
                                                <h3 className='font-bold'>
                                                    {t('organizations.invite')}
                                                </h3>
                                                <IdentityField
                                                    label={t('organizations.invitee')}
                                                    onResolved={setInvitee}
                                                    resetKey={inviteResetKey}
                                                />
                                                <label className='block text-sm font-bold'>
                                                    {t(
                                                        'organizations.organizationRole',
                                                    )}
                                                    <select
                                                        className='mh-input mt-1 w-full px-3 py-2'
                                                        value={inviteRole}
                                                        onChange={(event) =>
                                                            setInviteRole(
                                                                event.target
                                                                    .value as typeof inviteRole,
                                                            )
                                                        }
                                                    >
                                                        <option value='admin'>
                                                            {t(
                                                                'organizations.admin',
                                                            )}
                                                        </option>
                                                        <option value='steward'>
                                                            {t(
                                                                'organizations.steward',
                                                            )}
                                                        </option>
                                                        <option value='member'>
                                                            {t(
                                                                'organizations.member',
                                                            )}
                                                        </option>
                                                    </select>
                                                </label>
                                                <Button
                                                    type='submit'
                                                    disabled={!invitee}
                                                >
                                                    {t(
                                                        'organizations.createInvitation',
                                                    )}
                                                </Button>
                                                {invitation?.organizationId === selected.id ? (
                                                    <label className='block text-sm font-bold'>
                                                        {t(
                                                            'organizations.oneTimeToken',
                                                        )}
                                                        <Input
                                                            readOnly
                                                            value={
                                                                invitation.token
                                                            }
                                                        />
                                                    </label>
                                                ) : null}
                                            </form>

                                            <form
                                                className='space-y-3'
                                                onSubmit={assignStewardship}
                                            >
                                                <h3 className='font-bold'>
                                                    {t('organizations.assign')}
                                                </h3>
                                                <label
                                                    htmlFor='stewardship-resource'
                                                    className='mh-field-label'
                                                >
                                                    {t(
                                                        'organizations.resourceUri',
                                                    )}
                                                </label>
                                                    <select
                                                        id='stewardship-resource'
                                                        className='mh-input w-full px-3 py-2'
                                                        required
                                                        value={resourceUri}
                                                        onChange={(event) =>
                                                            setResourceUri(
                                                                event.target
                                                                    .value,
                                                            )
                                                        }
                                                    >
                                                        <option value=''>
                                                            {t(
                                                                'organizations.chooseResource',
                                                            )}
                                                        </option>
                                                        {resources.map(
                                                            (resource) => (
                                                                <option
                                                                    key={
                                                                        resource.uri
                                                                    }
                                                                    value={
                                                                        resource.uri
                                                                    }
                                                                >
                                                                    {resource.stewardship
                                                                        ? `${resource.name} (${t('organizations.alreadyStewarded')})`
                                                                        : resource.name}
                                                                </option>
                                                            ),
                                                        )}
                                                    </select>
                                                {resources.length === 0 ? (
                                                    <p className='mh-field-hint'>
                                                        {t(
                                                            'organizations.noResources',
                                                        )}
                                                    </p>
                                                ) : null}
                                                <label
                                                    htmlFor='stewardship-steward'
                                                    className='mh-field-label'
                                                >
                                                    {t(
                                                        'organizations.stewardDid',
                                                    )}
                                                </label>
                                                    <select
                                                        id='stewardship-steward'
                                                        className='mh-input w-full px-3 py-2'
                                                        required
                                                        value={stewardDid}
                                                        onChange={(event) =>
                                                            setStewardDid(
                                                                event.target
                                                                    .value,
                                                            )
                                                        }
                                                    >
                                                        <option value=''>
                                                            {t(
                                                                'organizations.chooseSteward',
                                                            )}
                                                        </option>
                                                        {members
                                                            .filter((member) =>
                                                                stewardCapableRoles.has(
                                                                    member.role,
                                                                ),
                                                            )
                                                            .map((member) => (
                                                                <option
                                                                    key={
                                                                        member.memberDid
                                                                    }
                                                                    value={
                                                                        member.memberDid
                                                                    }
                                                                >
                                                                    {member.memberDid ===
                                                                    did
                                                                        ? t(
                                                                              'organizations.you',
                                                                              {
                                                                                  role: formatLocalizedLabel(
                                                                                      t,
                                                                                      member.role,
                                                                                  ),
                                                                              },
                                                                          )
                                                                        : `${accountLabel(member.memberDid, handles)} · ${formatLocalizedLabel(t, member.role)}`}
                                                                </option>
                                                            ))}
                                                    </select>
                                                <Button
                                                    type='submit'
                                                    disabled={
                                                        !resourceUri ||
                                                        !stewardDid
                                                    }
                                                >
                                                    {t(
                                                        'organizations.assignAction',
                                                    )}
                                                </Button>
                                            </form>
                                        </div>
                                    ) : null}

                                    <div className='mt-5 space-y-2'>
                                        <h3 className='font-bold'>
                                            {t('organizations.stewarded')}
                                        </h3>
                                        {stewardships.length ? (
                                            stewardships.map((item) => {
                                                const mayReconfirm =
                                                    canAdmin ||
                                                    (selected.membership
                                                        .role === 'steward' &&
                                                        item.stewardDid ===
                                                            did);
                                                return (
                                                    <Surface as='article' tone='quiet'
                                                        key={item.id}
                                                        title={
                                                            resourceNames.get(
                                                                item.resourceUri,
                                                            ) ??
                                                            item.resourceUri
                                                        }
                                                    >
                                                        <p className='text-xs'>
                                                            {formatLocalizedLabel(
                                                                t,
                                                                item.status,
                                                            )}{' '}
                                                            ·{' '}
                                                            {t(
                                                                'organizations.due',
                                                                {
                                                                    date: fmt.shortDate(
                                                                        item.reconfirmDueAt,
                                                                    ),
                                                                },
                                                            )}
                                                        </p>
                                                        {mayReconfirm ? (
                                                            <p className='mt-2'>
                                                                <Button
                                                                    type='button'
                                                                    variant='neutral'
                                                                    onClick={() =>
                                                                        void reconfirm(
                                                                            item,
                                                                        )
                                                                    }
                                                                >
                                                                    {t(
                                                                        'organizations.reconfirm',
                                                                    )}
                                                                </Button>
                                                            </p>
                                                        ) : null}
                                                    </Surface>
                                                );
                                            })
                                        ) : (
                                            <p className='text-sm text-mh-textMuted'>
                                                {t('organizations.none')}
                                            </p>
                                        )}
                                    </div>
                                </>
                            ) : null}
                        </Surface>
                    ) : null}
                    {actionStatus ? (
                        <StatusMessage message={actionStatus} />
                    ) : null}
                </>
            ) : (
                <Surface title={String(t('organizations.signIn'))}>
                    <p>{t('organizations.signInHelp')}</p>
                    <ButtonLink
                        className='mt-3'
                        href='/login?returnTo=%2Forganizations'
                    >
                        {t('runtime.signInContinue')}
                    </ButtonLink>
                </Surface>
            )}
            <PublicResourceClaimManagement />
        </section>
    );
};
