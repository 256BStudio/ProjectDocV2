create or replace function public.guard_submission_review_fields()
returns trigger
language plpgsql
security invoker
set search_path = public, private
as $$
begin
  if not private.is_admin() then
    if new.review_status is distinct from old.review_status
       or new.review_note is distinct from old.review_note
       or new.reviewed_by is distinct from old.reviewed_by
       or new.reviewed_at is distinct from old.reviewed_at then
      raise exception 'Only administrators can change review decisions.';
    end if;
  end if;
  return new;
end;
$$;

drop trigger if exists submissions_guard_review_fields on public.submissions;
create trigger submissions_guard_review_fields
before update on public.submissions
for each row execute function public.guard_submission_review_fields();
