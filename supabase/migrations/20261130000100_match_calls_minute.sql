-- For match_call's clean-up of rows older than an hour, which runs on every call.
create index match_calls_minute_idx on public.match_calls (minute);
