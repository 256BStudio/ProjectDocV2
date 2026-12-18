-- Share submissions and completion state at the school + task level.
-- The uploader remains attribution; active personnel assigned to the same school/task
-- can view and update the current evidence, including after reassignment.

alter table public.submissions
  add column if not exists school_catalog_id bigint,
  add column if not exists assignment_type text;

update public.submissions s
set school_catalog_id = a.school_catalog_id,
    assignment_type = a.assignment_type
from public.assignments a
where a.id = s.assignment_id
  and (s.school_catalog_id is null or s.assignment_type is null);

do $$
begin
  if exists (
    select 1 from public.submissions
    where school_catalog_id is null or assignment_type is null
  ) then
    raise exception 'Cannot backfill all submission school/task identities from assignments.';
  end if;
end $$;

do $$
begin
  if not exists (
    select 1 from pg_constraint
    where conrelid = 'public.submissions'::regclass
      and conname = 'submissions_school_catalog_id_fkey'
  ) then
    alter table public.submissions
      add constraint submissions_school_catalog_id_fkey
      foreign key (school_catalog_id) references public.school_catalog(id);
  end if;
  if not exists (
    select 1 from pg_constraint
    where conrelid = 'public.submissions'::regclass
      and conname = 'submissions_assignment_type_check'
  ) then
    alter table public.submissions
      add constraint submissions_assignment_type_check
      check (assignment_type in ('coverage','scanner'));
  end if;
end $$;

alter table public.submissions
  alter column school_catalog_id set not null,
  alter column assignment_type set not null;

create index if not exists submissions_school_task_lookup_idx
  on public.submissions (school_catalog_id, assignment_type, category, submitted_at desc);

create unique index if not exists submissions_one_active_file_per_school_task_idx
  on public.submissions (school_catalog_id, assignment_type, category)
  where deleted_at is null and lower(category) <> 'others';

create or replace function private.derive_submission_school_task()
returns trigger
language plpgsql
security invoker
set search_path = public
as $$
declare
  expected_school_id bigint;
  expected_type text;
begin
  select a.school_catalog_id, a.assignment_type
    into expected_school_id, expected_type
  from public.assignments a
  where a.id = new.assignment_id;

  if not found then
    raise exception 'Submission assignment does not exist.';
  end if;

  if new.school_catalog_id is null then
    new.school_catalog_id := expected_school_id;
  end if;
  if new.assignment_type is null or btrim(new.assignment_type) = '' then
    new.assignment_type := expected_type;
  end if;

  if new.school_catalog_id <> expected_school_id
     or new.assignment_type <> expected_type then
    raise exception 'Submission school/task identity must match its assignment.';
  end if;

  return new;
end;
$$;

drop trigger if exists submissions_derive_school_task on public.submissions;
create trigger submissions_derive_school_task
before insert or update of assignment_id, school_catalog_id, assignment_type
on public.submissions
for each row execute function private.derive_submission_school_task();

drop policy if exists submissions_read_admin_or_active_uploader on public.submissions;
create policy submissions_read_admin_or_assigned_school_task
on public.submissions
for select
to authenticated
using (
  (select private.is_admin())
  or (
    uploaded_by = (select auth.uid())
    and exists (
      select 1 from public.profiles p
      where p.id = (select auth.uid()) and p.is_active = true
    )
  )
  or exists (
    select 1
    from public.assignments a
    join public.profiles p on p.id = a.assigned_to
    where a.school_catalog_id = submissions.school_catalog_id
      and a.assignment_type = submissions.assignment_type
      and a.assigned_to = (select auth.uid())
      and a.is_active = true
      and p.is_active = true
      and (
        (a.assignment_type = 'coverage' and p.role in ('coverage','field'))
        or
        (a.assignment_type = 'scanner' and p.role in ('scanner','field'))
      )
  )
);

drop policy if exists submissions_admin_or_uploader_update on public.submissions;
create policy submissions_admin_or_assigned_school_task_update
on public.submissions
for update
to authenticated
using (
  (select private.is_admin())
  or uploaded_by = (select auth.uid())
  or exists (
    select 1
    from public.assignments a
    join public.profiles p on p.id = a.assigned_to
    where a.school_catalog_id = submissions.school_catalog_id
      and a.assignment_type = submissions.assignment_type
      and a.assigned_to = (select auth.uid())
      and a.is_active = true
      and p.is_active = true
      and (
        (a.assignment_type = 'coverage' and p.role in ('coverage','field'))
        or
        (a.assignment_type = 'scanner' and p.role in ('scanner','field'))
      )
  )
)
with check (
  (select private.is_admin())
  or uploaded_by = (select auth.uid())
  or exists (
    select 1
    from public.assignments a
    join public.profiles p on p.id = a.assigned_to
    where a.school_catalog_id = submissions.school_catalog_id
      and a.assignment_type = submissions.assignment_type
      and a.assigned_to = (select auth.uid())
      and a.is_active = true
      and p.is_active = true
      and (
        (a.assignment_type = 'coverage' and p.role in ('coverage','field'))
        or
        (a.assignment_type = 'scanner' and p.role in ('scanner','field'))
      )
  )
);

drop policy if exists submissions_insert_admin_or_assigned on public.submissions;
create policy submissions_insert_admin_or_assigned
on public.submissions
for insert
to authenticated
with check (
  (select private.is_admin())
  or (
    uploaded_by = (select auth.uid())
    and exists (
      select 1
      from public.assignments a
      join public.profiles p on p.id = a.assigned_to
      where a.id = submissions.assignment_id
        and a.school_catalog_id = submissions.school_catalog_id
        and a.assignment_type = submissions.assignment_type
        and a.assigned_to = (select auth.uid())
        and a.is_active = true
        and p.is_active = true
        and (
          (p.role in ('coverage','field') and a.assignment_type = 'coverage')
          or
          (p.role in ('scanner','field') and a.assignment_type = 'scanner')
        )
    )
  )
);

drop policy if exists assignment_completions_insert_owner on public.assignment_completions;
create policy assignment_completions_insert_owner
on public.assignment_completions
for insert
to authenticated
with check (
  completed_by = (select auth.uid())
  and exists (
    select 1
    from public.assignments a
    join public.profiles p on p.id = a.assigned_to
    where a.id = assignment_completions.assignment_id
      and a.assigned_to = (select auth.uid())
      and a.is_active = true
      and p.is_active = true
      and (
        (
          a.assignment_type = 'coverage'
          and p.role in ('coverage','field')
          and (
            select count(distinct s.category)
            from public.submissions s
            where s.school_catalog_id = a.school_catalog_id
              and s.assignment_type = 'coverage'
              and s.deleted_at is null
              and s.category = any(array['Package/Item','Receiving Personnel','Delivery Signage']::text[])
          ) = 3
        )
        or
        (
          a.assignment_type = 'scanner'
          and p.role in ('scanner','field')
          and (
            select count(distinct s.category)
            from public.submissions s
            where s.school_catalog_id = a.school_catalog_id
              and s.assignment_type = 'scanner'
              and s.deleted_at is null
              and s.category = any(array[
                'Delivery Receipt (DR)',
                'Inspection and Acceptance Report (IAR)',
                'Inventory Transfer Report (ITR)',
                'Certificate of Complete Delivery (CCD)'
              ]::text[])
          ) = 4
        )
      )
  )
);
