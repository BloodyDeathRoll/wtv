-- The newest released version of each app, for its Settings → About → Check for updates.
-- Android TV has no Play in-app updates, and the desktop builds are not public, so the apps read it here.
-- Readable by anyone; written with the secret key once a release is out. Each release, after its upload:
--   insert into public.app_versions (app, version, code, url) values ('wtv', '<versionName>', <versionCode>,
--     'market://details?id=com.wtv.app') on conflict (app) do update set version = excluded.version,
--     code = excluded.code, url = excluded.url, released_at = now();
-- (app 'player': com.wtv.player; app 'desktop': the pubspec version and build number, and the release page.)
-- Until an app has its row, its check says it is up to date.
create table public.app_versions (
  app      text primary key check (app in ('wtv', 'player', 'desktop')),
  -- As the app shows it (versionName / pubspec version), and the number it compares (versionCode / build number).
  version  text not null,
  code     integer not null,
  -- Where the update is: the Play Store page, or the desktop release.
  url      text not null,
  released_at timestamptz not null default now()
);

alter table public.app_versions enable row level security;
create policy app_versions_select_all on public.app_versions for select to anon, authenticated using (true);
revoke insert, update, delete, truncate on public.app_versions from anon, authenticated;

-- WTV Player 0.9.0 is on Play's internal test track (2026-12-01). WTV and the desktop get theirs at their next release.
insert into public.app_versions (app, version, code, url) values
  ('player', '0.9.0', 10, 'market://details?id=com.wtv.player');
