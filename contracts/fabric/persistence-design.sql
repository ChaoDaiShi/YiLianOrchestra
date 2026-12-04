-- D-001 design DDL. This file is not wired into the v0.3 deployment.
CREATE SCHEMA fabric;

CREATE TABLE fabric.definitions (
    definition_id text NOT NULL,
    definition_version integer NOT NULL CHECK (definition_version > 0),
    dsl_version text NOT NULL,
    registry_version integer NOT NULL CHECK (registry_version > 0),
    digest text NOT NULL CHECK (digest ~ '^[0-9a-f]{64}$'),
    compiled_graph jsonb NOT NULL,
    published_by uuid NOT NULL,
    published_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (definition_id, definition_version)
);

CREATE TABLE fabric.runs (
    run_id uuid PRIMARY KEY,
    goal_id uuid NOT NULL,
    owner_id uuid NOT NULL,
    definition_id text NOT NULL,
    definition_version integer NOT NULL,
    parent_run_id uuid REFERENCES fabric.runs (run_id),
    parent_node_id text,
    parent_node_epoch integer,
    state text NOT NULL CHECK (state IN (
        'READY', 'RUNNING', 'WAITING', 'PAUSED', 'REPAIR_PENDING',
        'BLOCKED', 'SUCCEEDED', 'FAILED', 'CANCELLED'
    )),
    run_revision bigint NOT NULL DEFAULT 1 CHECK (run_revision > 0),
    graph_revision integer NOT NULL DEFAULT 1 CHECK (graph_revision > 0),
    last_event_seq bigint NOT NULL DEFAULT 1 CHECK (last_event_seq > 0),
    deadline_at timestamptz,
    CHECK (
        (parent_run_id IS NULL AND parent_node_id IS NULL AND parent_node_epoch IS NULL)
        OR (parent_run_id IS NOT NULL AND parent_node_id IS NOT NULL AND parent_node_epoch IS NOT NULL AND parent_node_epoch > 0)
    ),
    FOREIGN KEY (definition_id, definition_version)
        REFERENCES fabric.definitions (definition_id, definition_version)
);

CREATE UNIQUE INDEX runs_primary_goal ON fabric.runs (goal_id) WHERE parent_run_id IS NULL;
CREATE INDEX runs_definition ON fabric.runs (definition_id, definition_version);
CREATE INDEX runs_parent ON fabric.runs (parent_run_id, parent_node_id, parent_node_epoch);

CREATE TABLE fabric.graph_revisions (
    run_id uuid NOT NULL REFERENCES fabric.runs (run_id),
    graph_revision integer NOT NULL CHECK (graph_revision > 0),
    base_graph_revision integer CHECK (base_graph_revision < graph_revision),
    origin_event_seq bigint,
    definition_id text NOT NULL,
    definition_version integer NOT NULL,
    digest text NOT NULL CHECK (digest ~ '^[0-9a-f]{64}$'),
    compiled_graph jsonb NOT NULL,
    input_refs jsonb NOT NULL,
    affected_nodes text[] NOT NULL DEFAULT '{}',
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run_id, graph_revision),
    FOREIGN KEY (run_id, base_graph_revision) REFERENCES fabric.graph_revisions,
    FOREIGN KEY (definition_id, definition_version) REFERENCES fabric.definitions,
    CHECK (
        (graph_revision = 1 AND base_graph_revision IS NULL)
        OR (graph_revision > 1 AND base_graph_revision IS NOT NULL)
    )
);

CREATE INDEX graph_definition ON fabric.graph_revisions (definition_id, definition_version);
CREATE INDEX graph_previous ON fabric.graph_revisions (run_id, base_graph_revision);

ALTER TABLE fabric.runs ADD CONSTRAINT runs_current_graph
    FOREIGN KEY (run_id, graph_revision) REFERENCES fabric.graph_revisions
    DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE fabric.nodes (
    run_id uuid NOT NULL REFERENCES fabric.runs (run_id),
    node_id text NOT NULL,
    node_epoch integer NOT NULL CHECK (node_epoch > 0),
    introduced_in_graph integer NOT NULL,
    is_current boolean NOT NULL DEFAULT true,
    status text NOT NULL CHECK (status IN (
        'PENDING', 'READY', 'WAITING', 'DISPATCHED', 'ACKNOWLEDGED',
        'SUCCEEDED', 'FAILED', 'UNKNOWN', 'SKIPPED', 'CANCELLED'
    )),
    placement text NOT NULL CHECK (placement IN ('local', 'cloud')),
    node_digest text NOT NULL CHECK (node_digest ~ '^[0-9a-f]{64}$'),
    inputs jsonb NOT NULL DEFAULT '{}',
    output_refs jsonb NOT NULL DEFAULT '{}',
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    PRIMARY KEY (run_id, node_id, node_epoch),
    FOREIGN KEY (run_id, introduced_in_graph) REFERENCES fabric.graph_revisions
);

CREATE UNIQUE INDEX nodes_current_epoch ON fabric.nodes (run_id, node_id) WHERE is_current;
CREATE INDEX nodes_graph ON fabric.nodes (run_id, introduced_in_graph);

ALTER TABLE fabric.runs ADD CONSTRAINT runs_parent_node
    FOREIGN KEY (parent_run_id, parent_node_id, parent_node_epoch) REFERENCES fabric.nodes
    DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE fabric.devices (
    device_id uuid PRIMARY KEY,
    subject_id uuid NOT NULL,
    platform text NOT NULL,
    capability_versions jsonb NOT NULL DEFAULT '{}',
    state text NOT NULL CHECK (state IN ('registered', 'bound', 'revoked')),
    revoked_at timestamptz
);

CREATE INDEX devices_subject ON fabric.devices (subject_id);

CREATE TABLE fabric.grants (
    grant_id uuid PRIMARY KEY,
    subject_id uuid NOT NULL,
    device_id uuid REFERENCES fabric.devices (device_id),
    capability text NOT NULL,
    scope jsonb NOT NULL,
    scope_revision integer NOT NULL CHECK (scope_revision > 0),
    granted_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    CHECK (expires_at > granted_at)
);

CREATE INDEX grants_device ON fabric.grants (device_id);
CREATE INDEX grants_active_subject ON fabric.grants (subject_id, capability, expires_at) WHERE revoked_at IS NULL;

CREATE TABLE fabric.dispatches (
    dispatch_id uuid PRIMARY KEY,
    run_id uuid NOT NULL,
    node_id text NOT NULL,
    node_epoch integer NOT NULL,
    graph_revision integer NOT NULL,
    participant_id uuid NOT NULL,
    device_id uuid REFERENCES fabric.devices (device_id),
    attempt integer NOT NULL CHECK (attempt > 0),
    execution_key text NOT NULL CHECK (execution_key ~ '^[0-9a-f]{64}$'),
    status text NOT NULL CHECK (status IN ('dispatched', 'acknowledged', 'succeeded', 'failed', 'unknown', 'expired')),
    lease_owner text NOT NULL,
    not_before timestamptz NOT NULL,
    lease_until timestamptz NOT NULL,
    acknowledged_at timestamptz,
    UNIQUE (run_id, node_id, node_epoch, participant_id, attempt),
    UNIQUE (run_id, dispatch_id),
    FOREIGN KEY (run_id, node_id, node_epoch) REFERENCES fabric.nodes,
    FOREIGN KEY (run_id, graph_revision) REFERENCES fabric.graph_revisions,
    CHECK (lease_until > not_before)
);

CREATE INDEX dispatches_graph ON fabric.dispatches (run_id, graph_revision);
CREATE INDEX dispatches_device ON fabric.dispatches (device_id, not_before, dispatch_id);
CREATE INDEX dispatches_lease ON fabric.dispatches (lease_until) WHERE status IN ('dispatched', 'acknowledged');

CREATE TABLE fabric.approval_requests (
    approval_id uuid PRIMARY KEY,
    run_id uuid NOT NULL,
    node_id text NOT NULL,
    node_epoch integer NOT NULL,
    subject_ids uuid[] NOT NULL CHECK (cardinality(subject_ids) > 0),
    effect_digest text NOT NULL CHECK (effect_digest ~ '^[0-9a-f]{64}$'),
    scope_revision integer NOT NULL CHECK (scope_revision > 0),
    expires_at timestamptz NOT NULL,
    status text NOT NULL CHECK (status IN ('waiting', 'approved', 'rejected', 'expired')),
    FOREIGN KEY (run_id, node_id, node_epoch) REFERENCES fabric.nodes
);

CREATE INDEX approval_requests_node ON fabric.approval_requests (run_id, node_id, node_epoch);

CREATE TABLE fabric.approval_votes (
    approval_id uuid NOT NULL REFERENCES fabric.approval_requests (approval_id),
    subject_id uuid NOT NULL,
    source_device_id uuid REFERENCES fabric.devices (device_id),
    decision text NOT NULL CHECK (decision IN ('approved', 'rejected')),
    request_digest text NOT NULL CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    recorded_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (approval_id, subject_id)
);

CREATE INDEX approval_votes_device ON fabric.approval_votes (source_device_id);


CREATE TABLE fabric.events (
    run_id uuid NOT NULL REFERENCES fabric.runs (run_id),
    event_seq bigint NOT NULL CHECK (event_seq > 0),
    event_id uuid NOT NULL UNIQUE,
    signal_id uuid,
    kind text NOT NULL,
    graph_revision integer NOT NULL,
    actor_id uuid,
    occurred_at timestamptz NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    payload jsonb NOT NULL,
    PRIMARY KEY (run_id, event_seq),
    UNIQUE (run_id, signal_id),
    FOREIGN KEY (run_id, graph_revision) REFERENCES fabric.graph_revisions
);

CREATE INDEX events_graph ON fabric.events (run_id, graph_revision);

ALTER TABLE fabric.graph_revisions ADD CONSTRAINT graph_origin_event
    FOREIGN KEY (run_id, origin_event_seq) REFERENCES fabric.events
    DEFERRABLE INITIALLY DEFERRED;

CREATE INDEX graph_origin ON fabric.graph_revisions (run_id, origin_event_seq);

CREATE TABLE fabric.subscriptions (
    run_id uuid NOT NULL,
    node_id text NOT NULL,
    node_epoch integer NOT NULL,
    signal_kind text NOT NULL,
    correlation_key text NOT NULL,
    expires_at timestamptz NOT NULL,
    matched_signal_id uuid,
    PRIMARY KEY (run_id, node_id, node_epoch),
    FOREIGN KEY (run_id, node_id, node_epoch) REFERENCES fabric.nodes,
    FOREIGN KEY (run_id, matched_signal_id) REFERENCES fabric.events (run_id, signal_id)
);

CREATE INDEX subscriptions_signal ON fabric.subscriptions (signal_kind, correlation_key, expires_at)
    WHERE matched_signal_id IS NULL;
CREATE INDEX subscriptions_match ON fabric.subscriptions (run_id, matched_signal_id);

CREATE TABLE fabric.evidence (
    evidence_id uuid PRIMARY KEY,
    run_id uuid NOT NULL REFERENCES fabric.runs (run_id),
    dispatch_id uuid,
    execution_key text CHECK (execution_key ~ '^[0-9a-f]{64}$'),
    kind text NOT NULL CHECK (kind IN ('PROVIDER_CONFIRMED', 'DEVICE_OBSERVED', 'USER_REPORTED')),
    origin text NOT NULL,
    source_key text NOT NULL,
    provider_ref text,
    summary jsonb NOT NULL,
    observed_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (run_id, origin, source_key),
    FOREIGN KEY (run_id, dispatch_id) REFERENCES fabric.dispatches (run_id, dispatch_id),
    CHECK (dispatch_id IS NULL OR execution_key IS NOT NULL)
);

CREATE INDEX evidence_dispatch ON fabric.evidence (run_id, dispatch_id);

CREATE TABLE fabric.jobs (
    job_id uuid PRIMARY KEY,
    job_key text NOT NULL UNIQUE,
    run_id uuid NOT NULL REFERENCES fabric.runs (run_id),
    node_id text,
    node_epoch integer,
    kind text NOT NULL,
    status text NOT NULL CHECK (status IN ('ready', 'leased', 'done', 'blocked')),
    payload jsonb NOT NULL DEFAULT '{}',
    available_at timestamptz NOT NULL,
    lease_owner text,
    lease_until timestamptz,
    attempt integer NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    FOREIGN KEY (run_id, node_id, node_epoch) REFERENCES fabric.nodes,
    CHECK ((node_id IS NULL) = (node_epoch IS NULL)),
    CHECK (status <> 'leased' OR (lease_owner IS NOT NULL AND lease_until IS NOT NULL))
);

CREATE INDEX jobs_node ON fabric.jobs (run_id, node_id, node_epoch);
CREATE INDEX jobs_ready ON fabric.jobs (available_at, job_id) WHERE status = 'ready';
CREATE INDEX jobs_lease ON fabric.jobs (lease_until, job_id) WHERE status = 'leased';

CREATE TABLE fabric.command_keys (
    actor_id uuid NOT NULL,
    command_key text NOT NULL,
    command_path text NOT NULL,
    payload_digest text NOT NULL CHECK (payload_digest ~ '^[0-9a-f]{64}$'),
    response_status integer CHECK (response_status BETWEEN 200 AND 599),
    result_ref jsonb,
    recorded_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (actor_id, command_key)
);

CREATE INDEX command_keys_expiry ON fabric.command_keys (expires_at);

CREATE TABLE fabric.repair_previews (
    preview_id uuid PRIMARY KEY,
    run_id uuid NOT NULL,
    signal_id uuid NOT NULL,
    base_graph_revision integer NOT NULL,
    boundary_digest text NOT NULL CHECK (boundary_digest ~ '^[0-9a-f]{64}$'),
    affected_nodes text[] NOT NULL DEFAULT '{}',
    retained_nodes text[] NOT NULL DEFAULT '{}',
    required_approvals text[] NOT NULL DEFAULT '{}',
    candidate_graph jsonb,
    status text NOT NULL CHECK (status IN ('pending', 'ready', 'blocked', 'applied', 'expired')),
    expires_at timestamptz NOT NULL,
    FOREIGN KEY (run_id, signal_id) REFERENCES fabric.events (run_id, signal_id),
    FOREIGN KEY (run_id, base_graph_revision) REFERENCES fabric.graph_revisions,
    CHECK (status NOT IN ('ready', 'applied') OR candidate_graph IS NOT NULL)
);

CREATE INDEX repair_signal ON fabric.repair_previews (run_id, signal_id);
CREATE INDEX repair_base_graph ON fabric.repair_previews (run_id, base_graph_revision);
