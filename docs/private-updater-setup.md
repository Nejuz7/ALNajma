# AL NAJMA private in-app updates

The updater is implemented but stays unavailable until the private service is configured. The app has no Supabase URL/key by default and fails closed when those build values are blank. No backend credentials or production signing key are stored in this repository.

## Supabase setup

1. Create or select the private Supabase project. Keep email/password sign-up disabled. Create exactly two Auth users through the Supabase dashboard. Registration alone does not grant release access.
2. Copy the UUID of each user from **Authentication → Users**. The Edge Function requires a server-side allowlist containing exactly two different UUIDs.
3. Link this project with the Supabase CLI and apply the migration:

   ```sh
   supabase link --project-ref YOUR_PROJECT_REF
   supabase db push
   ```

   The migration creates the metadata table and private `app-releases` bucket, denies direct client table access, and adds a monotonic version publishing RPC.
4. Configure function secrets with real values only in the Supabase secret store. `supabase/.env.example` is a names-only template.

   ```sh
   supabase secrets set SUPABASE_ANON_KEY='your-anon-key' SUPABASE_SERVICE_ROLE_KEY='server-only-key' ALLOWED_USER_IDS='uuid-one,uuid-two' PUBLISH_RELEASE_TOKEN='long-random-secret'
   ```

   Supabase normally supplies `SUPABASE_URL` to Edge Functions. Set it as a function secret if your project does not. Never put the service-role key or publisher token in Android, the repository, or build variables.
5. Deploy the function whose folder is `supabase/functions/alnajma-release`:

   ```sh
   supabase functions deploy alnajma-release
   ```

## Android build configuration

The app reads these public client values from environment variables or Gradle properties:

- `ALNAJMA_SUPABASE_URL` / `alnajmaSupabaseUrl`
- `ALNAJMA_SUPABASE_ANON_KEY` / `alnajmaSupabaseAnonKey`

The anon key is public and protected by server-side authorization; never use the service-role key here. Auth tokens are encrypted with Android Keystore. Passwords are used only for the HTTPS Auth request and are not stored.

## GitHub Actions release publishing

Configure these settings on the private repository:

- Variable `ALNAJMA_SUPABASE_URL`.
- Secrets `ALNAJMA_SUPABASE_ANON_KEY`, `SUPABASE_SERVICE_ROLE_KEY`, and `ALNAJMA_SUPABASE_PUBLISH_TOKEN`.
- Secrets `ALNAJMA_RELEASE_KEYSTORE_BASE64`, `ALNAJMA_RELEASE_STORE_PASSWORD`, `ALNAJMA_RELEASE_KEY_ALIAS`, and `ALNAJMA_RELEASE_KEY_PASSWORD`, all for the existing production signing identity.

Base64-encode the existing production keystore locally before saving it as a GitHub secret; do not commit it. The workflow pins the signer fingerprint from the current signed release and rejects builds signed by a different certificate. Run **Publish private AL NAJMA update** with a version code higher than the project baseline and latest published record. The workflow signs and verifies the APK, calculates its SHA-256 and signer fingerprint, uploads it to the private bucket, then publishes metadata through the publisher-protected function. The database rejects reused or decreasing version codes. GitHub public Releases are not used.

If the APK signer differs from the installed app, the client rejects it before the Android installer opens. Matching signing identity and a higher version code allow an in-place update that preserves app data.

## Runtime behavior and verification limits

The function validates each access token with Supabase Auth and serves metadata only to the two allowlisted user IDs. It issues a five-minute signed Storage URL. The app compares version codes, validates package ID, checks APK SHA-256 and signing certificate against the installed app, then invokes Android's standard installer. Android may require the user to allow AL NAJMA to install packages and confirm the install.

This source setup is not a deployed service. Before release use, configure the two user UUIDs and secrets, apply the migration, deploy the Edge Function, build with the project URL and anon key, and run authorized/unauthorized and installation tests. The app deliberately reports the service unavailable until its Android URL/key are configured.
