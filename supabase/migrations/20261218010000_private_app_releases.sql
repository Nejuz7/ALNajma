-- Private AL NAJMA release records. APK objects are accessible only through
-- short-lived signed URLs minted by the authenticated Edge Function.
create table if not exists public.app_releases (
    version_code integer primary key check (version_code > 0),
    version_name text not null check (length(version_name) between 1 and 40),
    application_id text not null check (application_id = 'com.alnajma.app'),
    release_notes text not null default '',
    apk_filename text not null check (length(apk_filename) between 1 and 180),
    apk_storage_path text not null unique check (apk_storage_path !~ '(^/|\.\.)'),
    sha256 text not null check (sha256 ~ '^[0-9a-f]{64}$'),
    signing_certificate_sha256 text not null check (signing_certificate_sha256 ~ '^[0-9a-f]{64}$'),
    release_date timestamptz not null,
    mandatory boolean not null default false,
    is_latest boolean not null default false,
    created_at timestamptz not null default now()
);

alter table public.app_releases enable row level security;
revoke all on table public.app_releases from public, anon, authenticated;
grant select, insert, update on table public.app_releases to service_role;
create unique index if not exists app_releases_one_latest
    on public.app_releases (is_latest) where is_latest;

-- The release bucket is private. End users receive no direct object access;
-- the Edge Function's service-role client creates five-minute signed URLs.
insert into storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
values ('app-releases', 'app-releases', false, 157286400, array['application/vnd.android.package-archive'])
on conflict (id) do update set
    public = false,
    file_size_limit = excluded.file_size_limit,
    allowed_mime_types = excluded.allowed_mime_types;

-- Restrict the new release bucket even if broader authenticated Storage
-- policies are added elsewhere; service_role bypasses RLS for server uploads.
drop policy if exists app_releases_service_role_only on storage.objects;
create policy app_releases_service_role_only
    on storage.objects as restrictive for all to public
    using (bucket_id <> 'app-releases')
    with check (bucket_id <> 'app-releases');

create or replace function public.publish_app_release(
    p_version_code integer,
    p_version_name text,
    p_application_id text,
    p_release_notes text,
    p_apk_filename text,
    p_apk_storage_path text,
    p_sha256 text,
    p_signing_certificate_sha256 text,
    p_release_date timestamptz,
    p_mandatory boolean
) returns void
language plpgsql
security definer
set search_path = public
as $$
declare
    latest_version integer;
begin
    if p_application_id <> 'com.alnajma.app' then
        raise exception 'Unexpected application id';
    end if;
    if p_sha256 !~ '^[0-9a-f]{64}$' or p_signing_certificate_sha256 !~ '^[0-9a-f]{64}$' then
        raise exception 'Invalid release digest';
    end if;
    select max(version_code) into latest_version from public.app_releases;
    if p_version_code <= coalesce(latest_version, 0) then
        raise exception 'Release version code must be higher than the previous release';
    end if;
    update public.app_releases set is_latest = false where is_latest;
    insert into public.app_releases (
        version_code, version_name, application_id, release_notes, apk_filename,
        apk_storage_path, sha256, signing_certificate_sha256, release_date,
        mandatory, is_latest
    ) values (
        p_version_code, p_version_name, p_application_id, p_release_notes, p_apk_filename,
        p_apk_storage_path, p_sha256, p_signing_certificate_sha256, p_release_date,
        p_mandatory, true
    );
end;
$$;

revoke all on function public.publish_app_release(
    integer, text, text, text, text, text, text, text, timestamptz, boolean
) from public, anon, authenticated;
grant execute on function public.publish_app_release(
    integer, text, text, text, text, text, text, text, timestamptz, boolean
) to service_role;
