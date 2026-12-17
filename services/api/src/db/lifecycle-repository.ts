import { PublicHttpError } from '../http/error-response.js';
import type { Pool, PoolClient } from 'pg';
import type {
    LifecycleRole,
    RequestStatus,
    RequestTimeline,
    AssignmentRecord,
    HandoffMetadata,
} from '@patchwork/shared';

export interface LifecycleTransitionCommand {
    commandId: string;
    postUri: string;
    actorDid: string;
    actorRole?: string;
    fromStatus: string;
    toStatus: string;
    occurredAt: string;
    reason?: string;
    auditRetentionUntil?: string;
}

export interface LifecycleTransitionOutcome {
    applied: boolean;
    transitionId: string;
}

export interface RegisterWorkflowInput {
    commandId: string;
    postUri: string;
    requesterDid: string;
    createdAt: string;
    retentionUntil?: string;
}

export interface RequestWorkflow {
    pickupConfigured?: boolean;
    postUri: string;
    requesterDid: string;
    currentStatus: string;
    createdAt: string;
    updatedAt: string;
    timeline: RequestTimeline;
    assignment?: AssignmentRecord;
    handoff?: HandoffMetadata;
    publicStatus?: PublicAidPostStatus;
    publicCid?: string;
    publicSyncedAt?: string;
    publicSyncState?: 'pending' | 'synced' | 'failed';
    publicSyncErrorCode?: string;
    publicSyncAttemptedAt?: string;
}

export type PublicAidPostStatus = 'open' | 'in-progress' | 'resolved' | 'closed';

export interface LifecycleAssignmentCommand {
    commandId: string;
    postUri: string;
    assignerDid: string;
    assigneeDid: string;
    occurredAt: string;
    timeoutMs: number;
    auditRetentionUntil?: string;
}

export interface LifecycleAssignmentOutcome {
    applied: boolean;
    assignmentEventId: string;
    assignment: AssignmentRecord;
}

export interface LifecycleAssignmentResponseCommand {
    commandId: string;
    postUri: string;
    assigneeDid: string;
    response: 'accepted' | 'declined';
    occurredAt: string;
    reason?: string;
    auditRetentionUntil?: string;
}

export interface LifecycleAssignmentResponseOutcome {
    applied: boolean;
    assignmentEventId: string;
    assignment: AssignmentRecord;
    currentStatus: RequestStatus;
}

export interface LifecycleHandoffCommand {
    commandId: string;
    postUri: string;
    completedBy: string;
    occurredAt: string;
    notes?: string;
    recipientConfirmed?: boolean;
    deliveryMethod?: 'in_person' | 'shipped' | 'digital' | 'other';
    auditRetentionUntil?: string;
}

export interface LifecycleHandoffOutcome {
    applied: boolean;
    handoffEventId: string;
    handoff: HandoffMetadata;
    currentStatus: 'resolved';
}

export interface LifecycleAssignmentExpiryCommand {
    commandId: string;
    postUri: string;
    occurredAt: string;
    auditRetentionUntil?: string;
}

export interface LifecycleAssignmentExpiryOutcome {
    applied: boolean;
    assignmentEventId?: string;
    assignment: AssignmentRecord;
    currentStatus: RequestStatus;
}

export interface LifecycleDeletionCommand {
    commandId: string;
    postUri: string;
    actorDid: string;
    occurredAt: string;
    auditRetentionUntil: string;
}

export interface LifecycleDeletionOutcome {
    applied: boolean;
    removed: boolean;
}

export interface PublicStatusSyncCommand {
    attemptId: string;
    commandId: string;
    postUri: string;
    actorDid: string;
    publicStatus: PublicAidPostStatus;
    publicCid: string;
    occurredAt: string;
    auditRetentionUntil: string;
}

export interface PublicStatusSyncOutcome {
    stale?: boolean;
    applied: boolean;
}

export interface PublicStatusSyncAttemptCommand {
    postUri: string;
    occurredAt: string;
}

export interface PublicSyncAttempt {
    currentStatus: string;
    attemptId: string;
}

export interface PublicStatusSyncFailureCommand
    extends PublicStatusSyncAttemptCommand {
    attemptId: string;
    actorDid: string;
    publicStatus: PublicAidPostStatus;
    errorCode: string;
}

export interface LifecycleRepository {
    register(input: RegisterWorkflowInput, client?: PoolClient): Promise<boolean>;
    get(postUri: string, client?: PoolClient): Promise<RequestWorkflow | undefined>;
    transition(
        command: LifecycleTransitionCommand,
        transaction?: PoolClient,
    ): Promise<LifecycleTransitionOutcome>;
    assign(
        command: LifecycleAssignmentCommand,
        transaction?: PoolClient,
    ): Promise<LifecycleAssignmentOutcome>;
    respondToAssignment(
        command: LifecycleAssignmentResponseCommand,
        transaction?: PoolClient,
    ): Promise<LifecycleAssignmentResponseOutcome>;
    completeHandoff(
        command: LifecycleHandoffCommand,
        transaction?: PoolClient,
    ): Promise<LifecycleHandoffOutcome>;
    expireAssignment(
        command: LifecycleAssignmentExpiryCommand,
    ): Promise<LifecycleAssignmentExpiryOutcome>;
    reconcileDeletion(
        command: LifecycleDeletionCommand,
    ): Promise<LifecycleDeletionOutcome>;
    recordPublicStatusSync(
        command: PublicStatusSyncCommand,
    ): Promise<PublicStatusSyncOutcome>;
    markPublicStatusSyncPending(
        command: PublicStatusSyncAttemptCommand,
    ): Promise<PublicSyncAttempt | undefined>;
    markPublicStatusSyncFailed(
        command: PublicStatusSyncFailureCommand,
    ): Promise<void>;
    deleteSubject(postUri: string): Promise<boolean>;
}

interface TransitionRow {
    transition_id: string | number;
}

const withTransaction = async <T>(
    pool: Pool,
    work: (client: PoolClient) => Promise<T>,
): Promise<T> => {
    const client = await pool.connect();
    try {
        await client.query('BEGIN');
        const result = await work(client);
        await client.query('COMMIT');
        return result;
    } catch (error) {
        await client.query('ROLLBACK');
        throw error;
    } finally {
        client.release();
    }
};

export class PostgresLifecycleRepository implements LifecycleRepository {
    constructor(private readonly pool: Pool) {}

    async register(input: RegisterWorkflowInput, client?: PoolClient): Promise<boolean> {
        const result = await (client ?? this.pool).query(
            `INSERT INTO request_workflows (
                post_uri, requester_did, current_status, create_command_id,
                retention_until, created_at, updated_at, post_type
             ) VALUES ($1, $2, 'open', $3, $4, $5, $5,
                -- Offers registered outside the authoring receipt keep their type.
                COALESCE((SELECT post_type FROM indexer_aid_post_projections WHERE uri = $1), 'request'))
             ON CONFLICT (create_command_id) DO NOTHING`,
            [
                input.postUri,
                input.requesterDid,
                input.commandId,
                input.retentionUntil ?? null,
                input.createdAt,
            ],
        );
        return result.rowCount === 1;
    }

    async get(postUri: string, client?: PoolClient): Promise<RequestWorkflow | undefined> {
        const result = await (client ?? this.pool).query<{
            post_uri: string;
            requester_did: string;
            current_status: string;
            pickup_configured: boolean;
            created_at: Date | string;
            updated_at: Date | string;
            assignment: AssignmentRecord | null;
            handoff: HandoffMetadata | null;
            public_status: PublicAidPostStatus | null;
            public_cid: string | null;
            public_synced_at: Date | string | null;
            public_sync_state: 'pending' | 'synced' | 'failed' | null;
            public_sync_error_code: string | null;
            public_sync_attempted_at: Date | string | null;
        }>(
            `SELECT post_uri, requester_did, current_status, pickup_configured, created_at, updated_at,
                    assignment, handoff, public_status, public_cid, public_synced_at,
                    public_sync_state, public_sync_error_code,
                    public_sync_attempted_at
             FROM request_workflows WHERE post_uri = $1`,
            [postUri],
        );
        const row = result.rows[0];
        if (!row) return undefined;

        const transitions = await (client ?? this.pool).query<{
            from_status: RequestStatus;
            to_status: RequestStatus;
            actor_did: string;
            actor_role: LifecycleRole;
            reason: string | null;
            occurred_at: Date | string;
        }>(
            `SELECT from_status, to_status, actor_did, actor_role, reason, occurred_at
             FROM request_transition_events
             WHERE post_uri = $1
             ORDER BY occurred_at ASC, transition_id ASC`,
            [postUri],
        );

        return {
            postUri: row.post_uri,
            requesterDid: row.requester_did,
            currentStatus: row.current_status,
            ...(row.pickup_configured ? { pickupConfigured: true } : {}),
            createdAt: new Date(row.created_at).toISOString(),
            updatedAt: new Date(row.updated_at).toISOString(),
            timeline: transitions.rows.map(transition => ({
                from: transition.from_status,
                to: transition.to_status,
                actorDid: transition.actor_did,
                actorRole: transition.actor_role,
                timestamp: new Date(transition.occurred_at).toISOString(),
                ...(transition.reason === null ? {} : { reason: transition.reason }),
            })),
            ...(row.assignment === null ? {} : { assignment: row.assignment }),
            ...(row.handoff === null ? {} : { handoff: row.handoff }),
            ...(row.public_status === null
                ? {}
                : { publicStatus: row.public_status }),
            ...(row.public_cid === null ? {} : { publicCid: row.public_cid }),
            ...(row.public_synced_at === null
                ? {}
                : { publicSyncedAt: new Date(row.public_synced_at).toISOString() }),
            ...(row.public_sync_state === null
                ? {}
                : { publicSyncState: row.public_sync_state }),
            ...(row.public_sync_error_code === null
                ? {}
                : { publicSyncErrorCode: row.public_sync_error_code }),
            ...(row.public_sync_attempted_at === null
                ? {}
                : {
                      publicSyncAttemptedAt: new Date(
                          row.public_sync_attempted_at,
                      ).toISOString(),
                  }),
        };
    }

    async deleteSubject(postUri: string): Promise<boolean> {
        const result = await this.pool.query(
            'DELETE FROM request_workflows WHERE post_uri = $1',
            [postUri],
        );
        return result.rowCount === 1;
    }

    async transition(
        command: LifecycleTransitionCommand,
        transaction?: PoolClient,
    ): Promise<LifecycleTransitionOutcome> {
        const apply = async (client: PoolClient) => {
            const duplicate = await client.query<TransitionRow>(
                `SELECT transition_id
                 FROM request_transition_events
                 WHERE command_id = $1`,
                [command.commandId],
            );
            const existing = duplicate.rows[0];
            if (existing) {
                return {
                    applied: false,
                    transitionId: String(existing.transition_id),
                };
            }

            const workflow = await client.query<{
                requester_did: string;
                pickup_configured: boolean;
                current_status: string;
            }>(
                `SELECT requester_did, pickup_configured, current_status
                 FROM request_workflows
                 WHERE post_uri = $1
                 FOR UPDATE`,
                [command.postUri],
            );
            const current = workflow.rows[0];
            if (!current) {
                throw new Error('REQUEST_WORKFLOW_NOT_FOUND');
            }
            const concurrentDuplicate = await client.query<TransitionRow>(
                `SELECT transition_id
                 FROM request_transition_events
                 WHERE command_id = $1`,
                [command.commandId],
            );
            const concurrentlyInserted = concurrentDuplicate.rows[0];
            if (concurrentlyInserted) {
                return {
                    applied: false,
                    transitionId: String(concurrentlyInserted.transition_id),
                };
            }
            if (current.current_status !== command.fromStatus) {
                throw new Error('LIFECYCLE_REVISION_CONFLICT');
            }

            const closingPickup = current.pickup_configured && command.toStatus === 'resolved';
            if (closingPickup) {
                if (current.requester_did !== command.actorDid && !['admin', 'moderator', 'coordinator'].includes(command.actorRole ?? '')) {
                    throw new PublicHttpError(403, 'PICKUP_FORBIDDEN', 'Only the requester or staff may close this pickup.');
                }
                const active = await client.query(
                    "SELECT 1 FROM coordination_connections WHERE request_uri=$1 AND status='active' LIMIT 1",
                    [command.postUri],
                );
                if (active.rowCount) throw new PublicHttpError(409, 'PICKUP_HAS_ACTIVE_HELPERS', 'Complete or cancel every active arrangement before closing the pickup.');
                await client.query(
                    `WITH cancelled AS (
                        UPDATE coordination_offers SET status='cancelled', decided_at=$2, updated_at=$2
                        WHERE request_uri=$1 AND status='pending' RETURNING offer_id, offerer_did
                    ), events AS (
                        INSERT INTO coordination_offer_events
                            (offer_id,actor_did,action,previous_status,next_status,public_summary,private_details,occurred_at)
                        SELECT offer_id,$3,'cancelled','pending','cancelled','Pickup closed.',
                            jsonb_build_object('requestUri',$1::text),$2 FROM cancelled
                    )
                    INSERT INTO activity_inbox_items
                        (item_id,recipient_did,item_type,title,summary,action_url,source_key,metadata,occurred_at,retention_until)
                    SELECT gen_random_uuid(),offerer_did,'offer','Offer closed','This pickup is closed.',
                        '/inbox','offer:' || offer_id || ':cancelled',jsonb_build_object('offerId',offer_id),
                        $2,$2::timestamptz + interval '365 days' FROM cancelled
                    ON CONFLICT (recipient_did, source_key) DO NOTHING`,
                    [command.postUri, command.occurredAt, command.actorDid],
                );
            }

            const inserted = await client.query<TransitionRow>(
                `INSERT INTO request_transition_events (
                    command_id, post_uri, actor_did, actor_role,
                    from_status, to_status, reason, occurred_at
                 ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
                 RETURNING transition_id`,
                [
                    command.commandId,
                    command.postUri,
                    command.actorDid,
                    command.actorRole ?? 'requester',
                    command.fromStatus,
                    command.toStatus,
                    command.reason ?? null,
                    command.occurredAt,
                ],
            );

            await client.query(
                `UPDATE request_workflows
                 SET current_status = $2, updated_at = $3
                 WHERE post_uri = $1`,
                [command.postUri, command.toStatus, command.occurredAt],
            );

            // Status changes invalidate the previous public sync attempt.
            if (closingPickup) await this.markPublicStatusSyncPending(command, client);

            await client.query(
                `INSERT INTO operational_audit_events (
                    command_id, actor_did, action, subject_uri, payload,
                    retention_until, occurred_at
                 ) VALUES ($1, $2, 'request.transitioned', $3, $4::jsonb, $5, $6)
                 ON CONFLICT (command_id) DO NOTHING`,
                [
                    `audit:${command.commandId}`,
                    command.actorDid,
                    command.postUri,
                    JSON.stringify({
                        fromStatus: command.fromStatus,
                        toStatus: command.toStatus,
                        actorRole: command.actorRole,
                    }),
                    command.auditRetentionUntil ?? command.occurredAt,
                    command.occurredAt,
                ],
            );

            const transition = inserted.rows[0];
            if (!transition) {
                throw new Error('TRANSITION_INSERT_FAILED');
            }
            return {
                applied: true,
                transitionId: String(transition.transition_id),
            };
        };
        return transaction ? apply(transaction) : withTransaction(this.pool, apply);
    }

    async assign(
        command: LifecycleAssignmentCommand,
        transaction?: PoolClient,
    ): Promise<LifecycleAssignmentOutcome> {
        const apply = async (client: PoolClient): Promise<LifecycleAssignmentOutcome> => {
            const duplicate = await client.query<{
                assignment_event_id: string | number;
                assignment: AssignmentRecord;
            }>(
                `SELECT assignment_event_id, assignment
                 FROM request_assignment_events WHERE command_id = $1`,
                [command.commandId],
            );
            const existing = duplicate.rows[0];
            if (existing) {
                return {
                    applied: false,
                    assignmentEventId: String(existing.assignment_event_id),
                    assignment: existing.assignment,
                };
            }

            const workflow = await client.query<{ current_status: RequestStatus; pickup_configured: boolean }>(
                `SELECT current_status, pickup_configured FROM request_workflows
                 WHERE post_uri = $1 FOR UPDATE`,
                [command.postUri],
            );
            const current = workflow.rows[0];
            if (!current) throw new Error('REQUEST_WORKFLOW_NOT_FOUND');
            if (current.pickup_configured) throw new Error('ASSIGNMENT_TRANSITION_NOT_ALLOWED');
            const concurrentDuplicate = await client.query<{
                assignment_event_id: string | number;
                assignment: AssignmentRecord;
            }>(
                `SELECT assignment_event_id, assignment
                 FROM request_assignment_events WHERE command_id = $1`,
                [command.commandId],
            );
            const concurrentlyInserted = concurrentDuplicate.rows[0];
            if (concurrentlyInserted) {
                return {
                    applied: false,
                    assignmentEventId: String(
                        concurrentlyInserted.assignment_event_id,
                    ),
                    assignment: concurrentlyInserted.assignment,
                };
            }
            if (!['triaged', 'assigned', 'in_progress'].includes(current.current_status)) {
                throw new Error('ASSIGNMENT_TRANSITION_NOT_ALLOWED');
            }

            const assignment: AssignmentRecord = {
                assigneeDid: command.assigneeDid,
                assignerDid: command.assignerDid,
                assignedAt: command.occurredAt,
                status: 'pending',
                timeoutMs: command.timeoutMs,
            };
            const inserted = await client.query<{
                assignment_event_id: string | number;
            }>(
                `INSERT INTO request_assignment_events (
                    command_id, post_uri, assigner_did, assignee_did,
                    assignment, occurred_at
                 ) VALUES ($1, $2, $3, $4, $5::jsonb, $6)
                 RETURNING assignment_event_id`,
                [
                    command.commandId,
                    command.postUri,
                    command.assignerDid,
                    command.assigneeDid,
                    JSON.stringify(assignment),
                    command.occurredAt,
                ],
            );

            if (current.current_status !== 'assigned') {
                await client.query(
                    `INSERT INTO request_transition_events (
                        command_id, post_uri, actor_did, actor_role,
                        from_status, to_status, reason, occurred_at
                     ) VALUES ($1, $2, $3, 'coordinator', $4, 'assigned', $5, $6)`,
                    [
                        `assignment-transition:${command.commandId}`,
                        command.postUri,
                        command.assignerDid,
                        current.current_status,
                        `Assigned to ${command.assigneeDid}`,
                        command.occurredAt,
                    ],
                );
            }
            await client.query(
                `UPDATE request_workflows
                 SET current_status = 'assigned', assignment = $2::jsonb,
                     updated_at = $3
                 WHERE post_uri = $1`,
                [command.postUri, JSON.stringify(assignment), command.occurredAt],
            );
            await client.query(
                `INSERT INTO operational_audit_events (
                    command_id, actor_did, action, subject_uri, payload,
                    retention_until, occurred_at
                 ) VALUES ($1, $2, 'request.assigned', $3, $4::jsonb, $5, $6)`,
                [
                    `audit:${command.commandId}`,
                    command.assignerDid,
                    command.postUri,
                    JSON.stringify({ assigneeDid: command.assigneeDid }),
                    command.auditRetentionUntil ?? command.occurredAt,
                    command.occurredAt,
                ],
            );
            const event = inserted.rows[0];
            if (!event) throw new Error('ASSIGNMENT_INSERT_FAILED');
            return {
                applied: true,
                assignmentEventId: String(event.assignment_event_id),
                assignment,
            };
        };
        return transaction ? apply(transaction) : withTransaction(this.pool, apply);
    }

    async respondToAssignment(
        command: LifecycleAssignmentResponseCommand,
        transaction?: PoolClient,
    ): Promise<LifecycleAssignmentResponseOutcome> {
        const apply = async (client: PoolClient): Promise<LifecycleAssignmentResponseOutcome> => {
            const duplicate = await client.query<{
                assignment_event_id: string | number;
                assignment: AssignmentRecord;
                event_type: 'accepted' | 'declined';
            }>(
                `SELECT assignment_event_id, assignment, event_type
                 FROM request_assignment_events WHERE command_id = $1`,
                [command.commandId],
            );
            const existing = duplicate.rows[0];
            if (existing) {
                return {
                    applied: false,
                    assignmentEventId: String(existing.assignment_event_id),
                    assignment: existing.assignment,
                    currentStatus:
                        existing.event_type === 'accepted' ? 'in_progress' : 'triaged',
                };
            }

            const workflow = await client.query<{
                current_status: RequestStatus;
                assignment: AssignmentRecord | null;
            }>(
                `SELECT current_status, assignment FROM request_workflows
                 WHERE post_uri = $1 FOR UPDATE`,
                [command.postUri],
            );
            const current = workflow.rows[0];
            if (!current) throw new Error('REQUEST_WORKFLOW_NOT_FOUND');
            if (!current.assignment || current.assignment.assigneeDid !== command.assigneeDid) {
                throw new Error('ASSIGNMENT_MISMATCH');
            }
            if (current.assignment.status !== 'pending') {
                throw new Error('ASSIGNMENT_ALREADY_RESPONDED');
            }
            if (current.current_status !== 'assigned') {
                throw new Error('ASSIGNMENT_TRANSITION_NOT_ALLOWED');
            }

            const assignment: AssignmentRecord = {
                ...current.assignment,
                status: command.response,
                respondedAt: command.occurredAt,
                ...(command.response === 'declined' && command.reason
                    ? { declineReason: command.reason }
                    : {}),
            };
            const nextStatus: RequestStatus =
                command.response === 'accepted' ? 'in_progress' : 'triaged';
            const reason =
                command.reason ??
                (command.response === 'accepted'
                    ? 'Assignment accepted'
                    : 'Assignment declined');
            const inserted = await client.query<{
                assignment_event_id: string | number;
            }>(
                `INSERT INTO request_assignment_events (
                    command_id, post_uri, assigner_did, assignee_did,
                    assignment, event_type, occurred_at
                 ) VALUES ($1, $2, $3, $4, $5::jsonb, $6, $7)
                 RETURNING assignment_event_id`,
                [
                    command.commandId,
                    command.postUri,
                    current.assignment.assignerDid,
                    command.assigneeDid,
                    JSON.stringify(assignment),
                    command.response,
                    command.occurredAt,
                ],
            );
            await client.query(
                `INSERT INTO request_transition_events (
                    command_id, post_uri, actor_did, actor_role,
                    from_status, to_status, reason, occurred_at
                 ) VALUES ($1, $2, $3, 'volunteer', 'assigned', $4, $5, $6)`,
                [
                    `assignment-response:${command.commandId}`,
                    command.postUri,
                    command.assigneeDid,
                    nextStatus,
                    reason,
                    command.occurredAt,
                ],
            );
            await client.query(
                `UPDATE request_workflows
                 SET current_status = $2, assignment = $3::jsonb, updated_at = $4
                 WHERE post_uri = $1`,
                [
                    command.postUri,
                    nextStatus,
                    JSON.stringify(assignment),
                    command.occurredAt,
                ],
            );
            await client.query(
                `INSERT INTO operational_audit_events (
                    command_id, actor_did, action, subject_uri, payload,
                    retention_until, occurred_at
                 ) VALUES ($1, $2, $3, $4, $5::jsonb, $6, $7)`,
                [
                    `audit:${command.commandId}`,
                    command.assigneeDid,
                    `request.assignment_${command.response}`,
                    command.postUri,
                    JSON.stringify({ assignmentStatus: command.response }),
                    command.auditRetentionUntil ?? command.occurredAt,
                    command.occurredAt,
                ],
            );
            const event = inserted.rows[0];
            if (!event) throw new Error('ASSIGNMENT_RESPONSE_INSERT_FAILED');
            return {
                applied: true,
                assignmentEventId: String(event.assignment_event_id),
                assignment,
                currentStatus: nextStatus,
            };
        };
        return transaction ? apply(transaction) : withTransaction(this.pool, apply);
    }

    async completeHandoff(
        command: LifecycleHandoffCommand,
        transaction?: PoolClient,
    ): Promise<LifecycleHandoffOutcome> {
        const apply = async (client: PoolClient): Promise<LifecycleHandoffOutcome> => {
            const duplicate = await client.query<{
                handoff_event_id: string | number;
                handoff: HandoffMetadata;
            }>(
                `SELECT handoff_event_id, handoff FROM request_handoff_events
                 WHERE command_id = $1`,
                [command.commandId],
            );
            const existing = duplicate.rows[0];
            if (existing) {
                return {
                    applied: false,
                    handoffEventId: String(existing.handoff_event_id),
                    handoff: existing.handoff,
                    currentStatus: 'resolved',
                };
            }

            const workflow = await client.query<{
                current_status: RequestStatus;
                assignment: AssignmentRecord | null;
            }>(
                `SELECT current_status, assignment FROM request_workflows
                 WHERE post_uri = $1 FOR UPDATE`,
                [command.postUri],
            );
            const current = workflow.rows[0];
            if (!current) throw new Error('REQUEST_WORKFLOW_NOT_FOUND');
            if (
                !current.assignment ||
                current.assignment.assigneeDid !== command.completedBy
            ) {
                throw new Error('ASSIGNMENT_MISMATCH');
            }
            if (
                current.current_status !== 'in_progress' ||
                current.assignment.status !== 'accepted'
            ) {
                throw new Error('HANDOFF_TRANSITION_NOT_ALLOWED');
            }

            const handoff: HandoffMetadata = {
                completedBy: command.completedBy,
                completedAt: command.occurredAt,
                ...(command.notes === undefined ? {} : { notes: command.notes }),
                ...(command.recipientConfirmed === undefined
                    ? {}
                    : { recipientConfirmed: command.recipientConfirmed }),
                ...(command.deliveryMethod === undefined
                    ? {}
                    : { deliveryMethod: command.deliveryMethod }),
            };
            const inserted = await client.query<{
                handoff_event_id: string | number;
            }>(
                `INSERT INTO request_handoff_events (
                    command_id, post_uri, completed_by, handoff, occurred_at
                 ) VALUES ($1, $2, $3, $4::jsonb, $5)
                 RETURNING handoff_event_id`,
                [
                    command.commandId,
                    command.postUri,
                    command.completedBy,
                    JSON.stringify(handoff),
                    command.occurredAt,
                ],
            );
            await client.query(
                `INSERT INTO request_transition_events (
                    command_id, post_uri, actor_did, actor_role,
                    from_status, to_status, reason, occurred_at
                 ) VALUES ($1, $2, $3, 'volunteer', 'in_progress', 'resolved',
                           'Handoff completed', $4)`,
                [
                    `handoff-transition:${command.commandId}`,
                    command.postUri,
                    command.completedBy,
                    command.occurredAt,
                ],
            );
            await client.query(
                `UPDATE request_workflows
                 SET current_status = 'resolved', handoff = $2::jsonb, updated_at = $3
                 WHERE post_uri = $1`,
                [command.postUri, JSON.stringify(handoff), command.occurredAt],
            );
            await client.query(
                `INSERT INTO operational_audit_events (
                    command_id, actor_did, action, subject_uri, payload,
                    retention_until, occurred_at
                 ) VALUES ($1, $2, 'request.handoff_completed', $3, $4::jsonb, $5, $6)`,
                [
                    `audit:${command.commandId}`,
                    command.completedBy,
                    command.postUri,
                    JSON.stringify({
                        recipientConfirmed: command.recipientConfirmed ?? false,
                        deliveryMethod: command.deliveryMethod,
                    }),
                    command.auditRetentionUntil ?? command.occurredAt,
                    command.occurredAt,
                ],
            );
            const event = inserted.rows[0];
            if (!event) throw new Error('HANDOFF_INSERT_FAILED');
            return {
                applied: true,
                handoffEventId: String(event.handoff_event_id),
                handoff,
                currentStatus: 'resolved',
            };
        };
        return transaction ? apply(transaction) : withTransaction(this.pool, apply);
    }

    async expireAssignment(
        command: LifecycleAssignmentExpiryCommand,
    ): Promise<LifecycleAssignmentExpiryOutcome> {
        return withTransaction(this.pool, async client => {
            const duplicate = await client.query<{
                assignment_event_id: string | number;
                assignment: AssignmentRecord;
                event_type: string;
            }>(
                `SELECT assignment_event_id, assignment, event_type
                 FROM request_assignment_events WHERE command_id = $1`,
                [command.commandId],
            );
            const existing = duplicate.rows[0];
            if (existing) {
                if (existing.event_type !== 'timed_out') {
                    throw new Error('COMMAND_ID_CONFLICT');
                }
                return {
                    applied: false,
                    assignmentEventId: String(existing.assignment_event_id),
                    assignment: existing.assignment,
                    currentStatus: 'triaged',
                };
            }

            const workflow = await client.query<{
                current_status: RequestStatus;
                assignment: AssignmentRecord | null;
            }>(
                `SELECT current_status, assignment FROM request_workflows
                 WHERE post_uri = $1 FOR UPDATE`,
                [command.postUri],
            );
            const current = workflow.rows[0];
            if (!current) throw new Error('REQUEST_WORKFLOW_NOT_FOUND');
            if (!current.assignment) throw new Error('ASSIGNMENT_NOT_FOUND');
            if (
                current.assignment.status !== 'pending' ||
                current.current_status !== 'assigned'
            ) {
                return {
                    applied: false,
                    assignment: current.assignment,
                    currentStatus: current.current_status,
                };
            }

            const deadline =
                new Date(current.assignment.assignedAt).getTime() +
                current.assignment.timeoutMs;
            if (new Date(command.occurredAt).getTime() < deadline) {
                return {
                    applied: false,
                    assignment: current.assignment,
                    currentStatus: current.current_status,
                };
            }

            const assignment: AssignmentRecord = {
                ...current.assignment,
                status: 'timed_out',
                respondedAt: command.occurredAt,
            };
            const reason = `Assignment to ${assignment.assigneeDid} timed out`;
            const inserted = await client.query<{
                assignment_event_id: string | number;
            }>(
                `INSERT INTO request_assignment_events (
                    command_id, post_uri, assigner_did, assignee_did,
                    assignment, event_type, occurred_at
                 ) VALUES ($1, $2, $3, $4, $5::jsonb, 'timed_out', $6)
                 RETURNING assignment_event_id`,
                [
                    command.commandId,
                    command.postUri,
                    assignment.assignerDid,
                    assignment.assigneeDid,
                    JSON.stringify(assignment),
                    command.occurredAt,
                ],
            );
            await client.query(
                `INSERT INTO request_transition_events (
                    command_id, post_uri, actor_did, actor_role,
                    from_status, to_status, reason, occurred_at
                 ) VALUES ($1, $2, $3, 'coordinator', 'assigned', 'triaged', $4, $5)`,
                [
                    `assignment-timeout:${command.commandId}`,
                    command.postUri,
                    assignment.assignerDid,
                    reason,
                    command.occurredAt,
                ],
            );
            await client.query(
                `UPDATE request_workflows
                 SET current_status = 'triaged', assignment = $2::jsonb, updated_at = $3
                 WHERE post_uri = $1`,
                [command.postUri, JSON.stringify(assignment), command.occurredAt],
            );
            await client.query(
                `INSERT INTO operational_audit_events (
                    command_id, actor_did, action, subject_uri, payload,
                    retention_until, occurred_at
                 ) VALUES ($1, $2, 'request.assignment_timed_out', $3, $4::jsonb, $5, $6)`,
                [
                    `audit:${command.commandId}`,
                    assignment.assignerDid,
                    command.postUri,
                    JSON.stringify({ assigneeDid: assignment.assigneeDid }),
                    command.auditRetentionUntil ?? command.occurredAt,
                    command.occurredAt,
                ],
            );
            const event = inserted.rows[0];
            if (!event) throw new Error('ASSIGNMENT_TIMEOUT_INSERT_FAILED');
            return {
                applied: true,
                assignmentEventId: String(event.assignment_event_id),
                assignment,
                currentStatus: 'triaged',
            };
        });
    }

    async reconcileDeletion(
        command: LifecycleDeletionCommand,
    ): Promise<LifecycleDeletionOutcome> {
        return withTransaction(this.pool, async client => {
            const duplicate = await client.query<{
                payload: { removed?: boolean };
            }>(
                `SELECT payload FROM operational_audit_events
                 WHERE command_id = $1 AND action = 'request.record_deleted'`,
                [command.commandId],
            );
            const existing = duplicate.rows[0];
            if (existing) {
                return {
                    applied: false,
                    removed: existing.payload.removed === true,
                };
            }

            const deleted = await client.query(
                'DELETE FROM request_workflows WHERE post_uri = $1',
                [command.postUri],
            );
            const removed = deleted.rowCount === 1;
            await client.query(
                `INSERT INTO operational_audit_events (
                    command_id, actor_did, action, subject_uri, payload,
                    retention_until, occurred_at
                 ) VALUES ($1, $2, 'request.record_deleted', $3, $4::jsonb, $5, $6)`,
                [
                    command.commandId,
                    command.actorDid,
                    command.postUri,
                    JSON.stringify({ removed }),
                    command.auditRetentionUntil,
                    command.occurredAt,
                ],
            );
            return { applied: true, removed };
        });
    }

    async recordPublicStatusSync(
        command: PublicStatusSyncCommand,
    ): Promise<PublicStatusSyncOutcome> {
        return withTransaction(this.pool, async client => {
            const updated = await client.query(
                `UPDATE request_workflows
                 SET public_status = $2, public_cid = $3, public_synced_at = $4,
                     public_sync_state = 'synced', public_sync_error_code = NULL,
                     public_sync_attempt_id = NULL
                 WHERE post_uri = $1 AND public_sync_attempt_id = $5
                   AND public_sync_state = 'pending'`,
                [command.postUri, command.publicStatus, command.publicCid,
                    command.occurredAt, command.attemptId],
            );
            if (!updated.rowCount) return { applied: false, stale: true };

            // Reconfirming the same CID restores state without a second audit.
            const duplicate = await client.query(
                `SELECT audit_event_id FROM operational_audit_events
                 WHERE command_id = $1 AND action = 'request.public_status_synced'`,
                [command.commandId],
            );
            if (duplicate.rowCount) return { applied: false };
            await client.query(
                `INSERT INTO operational_audit_events (
                    command_id, actor_did, action, subject_uri, payload,
                    retention_until, occurred_at
                 ) VALUES ($1, $2, 'request.public_status_synced', $3, $4::jsonb, $5, $6)`,
                [
                    command.commandId,
                    command.actorDid,
                    command.postUri,
                    JSON.stringify({
                        publicStatus: command.publicStatus,
                        publicCid: command.publicCid,
                    }),
                    command.auditRetentionUntil,
                    command.occurredAt,
                ],
            );
            return { applied: true };
        });
    }

    async markPublicStatusSyncPending(
        command: PublicStatusSyncAttemptCommand,
        client?: PoolClient,
    ): Promise<PublicSyncAttempt | undefined> {
        const updated = await (client ?? this.pool).query<PublicSyncAttempt>(
            `UPDATE request_workflows
             SET public_sync_state = 'pending', public_sync_error_code = NULL,
                 public_sync_attempted_at = $2, public_sync_attempt_id = gen_random_uuid()
             WHERE post_uri = $1
             RETURNING current_status AS "currentStatus", public_sync_attempt_id AS "attemptId"`,
            [command.postUri, command.occurredAt],
        );
        return updated.rows[0];
    }

    async markPublicStatusSyncFailed(
        command: PublicStatusSyncFailureCommand,
    ): Promise<void> {
        await this.pool.query(
            `UPDATE request_workflows
             SET public_sync_state = 'failed', public_sync_error_code = $2,
                 public_sync_attempt_id = NULL
             WHERE post_uri = $1 AND public_sync_attempt_id = $3
               AND public_sync_state = 'pending'`,
            [command.postUri, command.errorCode, command.attemptId],
        );
    }
}

// Read commitments in a separate statement after acquiring the workflow lock.
// A concurrent acceptance may have committed while SELECT FOR UPDATE waited.
export async function lockPickupWorkflow(client: PoolClient, requestUri: string) {
    const result = await client.query<{
        post_uri: string;
        requester_did: string;
        current_status: string;
        helper_capacity: number;
        pickup_configured: boolean;
        post_type: 'request' | 'offer';
    }>(`SELECT post_uri, requester_did, current_status, helper_capacity, pickup_configured, post_type
        FROM request_workflows WHERE post_uri=$1 FOR UPDATE`, [requestUri]);
    const workflow = result.rows[0];
    if (!workflow) throw new PublicHttpError(404, 'REQUEST_NOT_FOUND', 'The request was not found.');

    async function commitments(helperDid?: string) {
        const counts = await client.query<{ occupied: number; active: number; duplicate: boolean }>(
            `SELECT count(*)::int AS occupied, count(*) FILTER (WHERE status='active')::int AS active,
                    coalesce(bool_or(helper_did=$2),false) AS duplicate
             FROM coordination_connections WHERE request_uri=$1 AND status IN ('active','completed')`,
            [requestUri, helperDid ?? null],
        );
        return counts.rows[0]!;
    }

    return {
        workflow,
        commitments,
        async setCapacity(helperCapacity: number, now: Date) {
            if (!workflow.pickup_configured && !['open','triaged'].includes(workflow.current_status))
                throw new PublicHttpError(409, 'LEGACY_ARRANGEMENT_ACTIVE', 'Finish the existing single-helper arrangement before configuring a pickup.');
            const counts = await commitments();
            if (helperCapacity < counts.occupied) throw new PublicHttpError(409, 'CAPACITY_BELOW_COMMITMENTS', 'Capacity cannot be lower than committed places.');
            await client.query(`UPDATE request_workflows SET helper_capacity=$2, pickup_configured=TRUE, updated_at=$3 WHERE post_uri=$1`,
                [requestUri, helperCapacity, now]);
            return counts;
        },
        async assertAdmission(helperDid: string) {
            if (!workflow.pickup_configured) return;
            if (!['open', 'triaged', 'assigned', 'in_progress'].includes(workflow.current_status))
                throw new PublicHttpError(409, 'REQUEST_NOT_AVAILABLE', 'The request is not available for this transition.');
            const { duplicate, occupied } = await commitments(helperDid);
            if (duplicate) throw new PublicHttpError(409, 'HELPER_ALREADY_COMMITTED', 'This helper already has a place.');
            if (occupied >= workflow.helper_capacity) throw new PublicHttpError(409, 'PICKUP_FULL', 'All helper places are committed. Pending offers are retained.');
        },
    };
}
