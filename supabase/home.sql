-- The house (#521): which accounts are the household whose devices the home-devices function hands out (their local
-- keys switch the lights). No policies: only the service role, inside the function, reads it.
-- Add the household's account by hand:  insert into public.home_owners (account_id) values ('<the account''s id>');
create table if not exists public.home_owners (
  account_id uuid primary key references auth.users (id) on delete cascade,
  added_at timestamptz not null default now()
);
alter table public.home_owners enable row level security;
