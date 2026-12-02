-- The TV apps ask for their newest release with the publishable key alone (the anon role), and new tables give
-- anon no privileges here (pg_default_acl), so the select policy alone answered "permission denied".
grant select on public.app_versions to anon;
