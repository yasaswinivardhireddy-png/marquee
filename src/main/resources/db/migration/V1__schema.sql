-- Reference data: plans and per-country prices (amounts in minor units).
create table plans (
    code        text primary key,
    name        text not null,
    max_streams int  not null,
    quality     text not null,
    rank        int  not null unique
);

create table plan_prices (
    plan_code    text    not null references plans (code),
    country      char(2) not null,
    currency     char(3) not null,
    amount_minor bigint  not null check (amount_minor > 0),
    primary key (plan_code, country)
);

create table members (
    id         uuid primary key,
    email      text        not null,
    country    char(2)     not null,
    status     text        not null check (status in ('PENDING', 'ACTIVE', 'SIGNUP_DECLINED')),
    created_at timestamptz not null
);
-- One live member per email; a declined sign-up frees the address for another try.
create unique index members_email_key on members (lower(email)) where status <> 'SIGNUP_DECLINED';

create table subscriptions (
    id                   uuid primary key,
    member_id            uuid        not null unique references members (id),
    plan_code            text        not null references plans (code),
    pending_plan_code    text references plans (code),
    status               text        not null check (status in ('PENDING', 'ACTIVE', 'ON_HOLD', 'CANCELLED', 'DECLINED')),
    billing_source       text        not null check (billing_source in ('DIRECT', 'PARTNER')),
    partner_code         text,
    partner_ref          text,
    payment_token        text,
    country              char(2)     not null,
    currency             char(3)     not null,
    period_start         timestamptz not null,
    period_end           timestamptz not null,
    cancel_at_period_end boolean     not null default false,
    grace_until          timestamptz,
    next_attempt_at      timestamptz,
    lease_owner          text,
    lease_until          timestamptz,
    version              bigint      not null default 0,
    unique (partner_code, partner_ref)
);
create index subscriptions_due on subscriptions (next_attempt_at) where next_attempt_at is not null;
create index subscriptions_grace on subscriptions (grace_until) where grace_until is not null;

-- Prorated charges that the next renewal invoice picks up exactly once.
create table adjustments (
    id              uuid primary key,
    subscription_id uuid        not null references subscriptions (id),
    amount_minor    bigint      not null,
    reason          text        not null,
    invoice_id      uuid,
    created_at      timestamptz not null
);

create table invoices (
    id              uuid primary key,
    subscription_id uuid        not null references subscriptions (id),
    kind            text        not null check (kind in ('SIGNUP', 'RENEWAL')),
    due_at          timestamptz not null,
    plan_code       text        not null,
    amount_minor    bigint      not null,
    currency        char(3)     not null,
    status          text        not null check (status in ('OPEN', 'PAID', 'FAILED')),
    attempts        int         not null default 0,
    created_at      timestamptz not null,
    paid_at         timestamptz,
    -- exactly one invoice per subscription and billing date, whichever instance creates it first
    unique (subscription_id, kind, due_at)
);

create table payments (
    id              uuid primary key,
    invoice_id      uuid        not null references invoices (id),
    attempt         int         not null,
    idempotency_key text        not null,
    outcome         text        not null check (outcome in ('SUCCEEDED', 'SOFT_DECLINE', 'HARD_DECLINE')),
    processor_ref   text,
    decline_code    text,
    created_at      timestamptz not null,
    unique (invoice_id, attempt)
);

create table idempotency_keys (
    scope           text        not null,
    key             text        not null,
    request_hash    text        not null,
    resource_id     uuid,
    state           text        not null check (state in ('STARTED', 'COMPLETED')),
    response_status int,
    response_body   text,
    created_at      timestamptz not null,
    updated_at      timestamptz not null,
    primary key (scope, key)
);

-- Transactional outbox: events are written in the same transaction as the state change they describe.
create table outbox (
    id           bigserial primary key,
    event_id     uuid        not null unique,
    member_id    uuid        not null,
    type         text        not null,
    payload      text        not null,
    created_at   timestamptz not null,
    published_at timestamptz
);
create index outbox_unpublished on outbox (id) where published_at is null;

-- Member messaging: one notification per event, however many times the event is delivered.
create table notifications (
    event_id   uuid primary key,
    member_id  uuid        not null,
    template   text        not null,
    channel    text        not null,
    created_at timestamptz not null
);

-- The simulated payment processor's own ledger (idempotent by key), used for audits.
create table sim_charges (
    idempotency_key text primary key,
    token           text        not null,
    amount_minor    bigint      not null,
    currency        char(3)     not null,
    outcome         text        not null,
    decline_code    text,
    processor_ref   text        not null,
    created_at      timestamptz not null
);

-- Shared clock offset so that several instances can fast-forward time together in simulations.
create table sim_clock (
    id             int primary key check (id = 1),
    offset_seconds bigint not null
);
insert into sim_clock values (1, 0);

insert into plans (code, name, max_streams, quality, rank) values
    ('BASIC', 'Basic', 1, 'HD', 1),
    ('STANDARD', 'Standard', 2, 'Full HD', 2),
    ('PREMIUM', 'Premium', 4, 'Ultra HD and HDR', 3);

insert into plan_prices (plan_code, country, currency, amount_minor) values
    ('BASIC', 'US', 'USD', 999), ('STANDARD', 'US', 'USD', 1599), ('PREMIUM', 'US', 'USD', 2299),
    ('BASIC', 'GB', 'GBP', 799), ('STANDARD', 'GB', 'GBP', 1299), ('PREMIUM', 'GB', 'GBP', 1899),
    ('BASIC', 'IN', 'INR', 19900), ('STANDARD', 'IN', 'INR', 39900), ('PREMIUM', 'IN', 'INR', 59900);
