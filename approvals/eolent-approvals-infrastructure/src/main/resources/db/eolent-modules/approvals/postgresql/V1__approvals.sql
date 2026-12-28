-- The tables of the Approvals module (hub docs/erd/approvals.md). Every table is tenant-scoped: every row carries its tenant,
-- and every foreign key names the tenant too, so a reference can never cross tenants.
create table approvals_requests (
    id uuid not null primary key,
    tenant_id uuid not null,
    flow varchar(100) not null,
    flow_version int not null,
    flow_snapshot text not null,
    subject_module varchar(100) not null,
    subject_entity_type varchar(100) not null,
    subject_entity_id varchar(128) not null,
    title varchar(255) not null,
    link varchar(500) null,
    data text null,
    requested_by uuid not null,
    submitted_by_agent uuid null,
    idempotency_key varchar(255) null,
    state varchar(20) not null,
    current_step int null,
    -- The flow and subject while pending, "final:<id>" once final: unique, so a subject has one pending request per flow (S2).
    pending_marker varchar(600) not null,
    cancel_reason varchar(100) null,
    decided_at timestamp(6) with time zone null,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    lock_version bigint not null,
    constraint uq_approvals_requests_key unique (tenant_id, id),
    constraint uq_approvals_requests_pending unique (tenant_id, pending_marker),
    constraint ck_approvals_requests_state check (state in ('pending', 'approved', 'rejected', 'withdrawn', 'cancelled')),
    constraint ck_approvals_requests_step check ((state = 'pending') = (current_step is not null)),
    constraint ck_approvals_requests_decided check ((state = 'pending') = (decided_at is null))
);
create index ix_approvals_requests_subject on approvals_requests (tenant_id, subject_module, subject_entity_type, subject_entity_id, created_at);
create index ix_approvals_requests_state on approvals_requests (tenant_id, state, created_at);
create index ix_approvals_requests_requester on approvals_requests (tenant_id, requested_by, created_at);

create table approvals_steps (
    id uuid not null primary key,
    tenant_id uuid not null,
    request_id uuid not null,
    step_index int not null,
    name varchar(100) not null,
    state varchar(20) not null,
    due_at timestamp(6) with time zone null,
    started_at timestamp(6) with time zone null,
    next_reminder_at timestamp(6) with time zone null,
    reminders_sent int not null,
    escalated_at timestamp(6) with time zone null,
    -- Whether the flow gives the step a fallback: the job looks at a step after its deadline only if it does (W3).
    escalates boolean not null,
    constraint uq_approvals_steps_key unique (tenant_id, request_id, step_index),
    constraint ck_approvals_steps_state check (state in ('waiting', 'current', 'approved', 'rejected', 'skipped', 'cancelled')),
    constraint ck_approvals_steps_reminders check (reminders_sent >= 0),
    constraint fk_approvals_steps_request foreign key (tenant_id, request_id) references approvals_requests (tenant_id, id)
);
create index ix_approvals_steps_reminder on approvals_steps (tenant_id, state, next_reminder_at);
create index ix_approvals_steps_due on approvals_steps (tenant_id, state, due_at);

create table approvals_assignments (
    id uuid not null primary key,
    tenant_id uuid not null,
    request_id uuid not null,
    step_index int not null,
    principal_id uuid not null,
    source varchar(20) not null,
    approved boolean not null,
    constraint uq_approvals_assignments_person unique (tenant_id, request_id, step_index, principal_id),
    constraint ck_approvals_assignments_source check (source in ('approver', 'fallback')),
    constraint fk_approvals_assignments_step foreign key (tenant_id, request_id, step_index) references approvals_steps (tenant_id, request_id, step_index)
);
create index ix_approvals_assignments_principal on approvals_assignments (tenant_id, principal_id, request_id);

create table approvals_decisions (
    id uuid not null primary key,
    tenant_id uuid not null,
    request_id uuid not null,
    step_index int not null,
    decided_by uuid not null,
    on_behalf_of uuid null,
    outcome varchar(10) not null,
    comment varchar(2000) null,
    decided_at timestamp(6) with time zone not null,
    -- A person decides a step once (D3).
    constraint uq_approvals_decisions_person unique (tenant_id, request_id, step_index, decided_by),
    constraint ck_approvals_decisions_outcome check (outcome in ('approve', 'reject')),
    constraint ck_approvals_decisions_comment check (outcome <> 'reject' or comment is not null),
    constraint fk_approvals_decisions_step foreign key (tenant_id, request_id, step_index) references approvals_steps (tenant_id, request_id, step_index)
);

create table approvals_delegations (
    id uuid not null primary key,
    tenant_id uuid not null,
    delegator_id uuid not null,
    delegate_id uuid not null,
    from_date date not null,
    to_date date not null,
    flows varchar(1000) null,
    created_at timestamp(6) with time zone not null,
    constraint ck_approvals_delegations_people check (delegator_id <> delegate_id),
    constraint ck_approvals_delegations_dates check (to_date >= from_date)
);
create index ix_approvals_delegations_delegate on approvals_delegations (tenant_id, delegate_id, from_date, to_date);
create index ix_approvals_delegations_delegator on approvals_delegations (tenant_id, delegator_id, to_date);
