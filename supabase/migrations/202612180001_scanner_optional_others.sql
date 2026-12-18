-- Scanner completion requires only the four mandatory documents.
-- "Others" remains an optional upload category and must not block completion.
drop policy if exists assignment_completions_insert_owner on public.assignment_completions;
create policy assignment_completions_insert_owner
on public.assignment_completions for insert to authenticated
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
            where s.assignment_id = a.id
              and s.uploaded_by = (select auth.uid())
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
            where s.assignment_id = a.id
              and s.uploaded_by = (select auth.uid())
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
