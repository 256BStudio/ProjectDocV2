alter table public.profiles drop constraint if exists profiles_role_check;
alter table public.profiles add constraint profiles_role_check
  check (role = any (array['admin','coverage','scanner','field']::text[]));

create unique index if not exists profiles_username_lower_unique
  on public.profiles (lower(username)) where username is not null;

alter table public.submissions
  add column if not exists local_uri text,
  add column if not exists file_size_bytes bigint,
  add column if not exists sync_status text not null default 'pending',
  add column if not exists drive_folder_path text,
  add column if not exists deleted_at timestamptz,
  add column if not exists updated_at timestamptz not null default now();

alter table public.submissions drop constraint if exists submissions_sync_status_check;
alter table public.submissions add constraint submissions_sync_status_check
  check (sync_status = any (array['pending','uploading','synced','failed','deleted']::text[]));

update public.submissions
set sync_status = case when drive_file_id is not null then 'synced' else 'pending' end
where sync_status = 'pending';

create index if not exists submissions_assignment_category_idx
  on public.submissions (assignment_id, category);

create index if not exists assignments_assigned_to_active_idx
  on public.assignments (assigned_to, is_active);
