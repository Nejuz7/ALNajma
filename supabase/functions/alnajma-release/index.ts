import { createClient } from "npm:@supabase/supabase-js@2";

const APP_ID = "com.alnajma.app";
const SUPABASE_URL = Deno.env.get("SUPABASE_URL") ?? "";
const ANON_KEY = Deno.env.get("SUPABASE_ANON_KEY") ?? "";
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
const ALLOWED_USERS = (Deno.env.get("ALLOWED_USER_IDS") ?? "")
  .split(",").map((id) => id.trim().toLowerCase()).filter(Boolean);
const PUBLISH_TOKEN = Deno.env.get("PUBLISH_RELEASE_TOKEN") ?? "";
const DOWNLOAD_TTL_SECONDS = 300;

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
    },
  });

function bearer(req: Request): string | null {
  const value = req.headers.get("Authorization") ?? "";
  const match = /^Bearer\s+(.+)$/i.exec(value);
  return match?.[1] ?? null;
}

function constantTimeEquals(a: string, b: string): boolean {
  const encoder = new TextEncoder();
  const left = encoder.encode(a);
  const right = encoder.encode(b);
  let diff = left.length ^ right.length;
  const length = Math.max(left.length, right.length);
  for (let i = 0; i < length; i++) diff |= (left[i] ?? 0) ^ (right[i] ?? 0);
  return diff === 0;
}

function validAuthorizedUserConfiguration(): boolean {
  return ALLOWED_USERS.length === 2 && ALLOWED_USERS[0] !== ALLOWED_USERS[1] &&
    ALLOWED_USERS.every((id) =>
      /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i
        .test(id)
    );
}

async function publish(req: Request): Promise<Response> {
  if (!PUBLISH_TOKEN || !constantTimeEquals(bearer(req) ?? "", PUBLISH_TOKEN)) {
    return json({ error: "unauthorized" }, 401);
  }
  if (!SUPABASE_URL || !ANON_KEY || !SERVICE_KEY) {
    return json({ error: "service_unavailable" }, 503);
  }
  const body = await req.json().catch(() => null);
  if (
    !body || body.applicationId !== APP_ID ||
    !Number.isSafeInteger(body.versionCode) ||
    body.versionCode <= 0 || typeof body.versionName !== "string" ||
    typeof body.apkFilename !== "string" ||
    typeof body.apkStoragePath !== "string" ||
    typeof body.sha256 !== "string" || !/^[0-9a-f]{64}$/.test(body.sha256) ||
    typeof body.signingCertificateSha256 !== "string" ||
    !/^[0-9a-f]{64}$/.test(body.signingCertificateSha256) ||
    typeof body.releaseDate !== "string" || typeof body.mandatory !== "boolean"
  ) {
    return json({ error: "invalid_release_metadata" }, 400);
  }
  const storagePath = body.apkStoragePath as string;
  if (
    body.apkFilename !== "app-release.apk" ||
    storagePath !== `releases/${body.versionCode}/app-release.apk`
  ) {
    return json({ error: "invalid_storage_path" }, 400);
  }
  const admin = createClient(SUPABASE_URL, SERVICE_KEY, {
    auth: { persistSession: false, autoRefreshToken: false },
  });
  const { error } = await admin.rpc("publish_app_release", {
    p_version_code: body.versionCode,
    p_version_name: body.versionName,
    p_application_id: APP_ID,
    p_release_notes: String(body.releaseNotes ?? "").slice(0, 8000),
    p_apk_filename: body.apkFilename,
    p_apk_storage_path: storagePath,
    p_sha256: body.sha256,
    p_signing_certificate_sha256: body.signingCertificateSha256,
    p_release_date: body.releaseDate,
    p_mandatory: body.mandatory,
  });
  if (error) {
    console.error(
      "Release publication rejected",
      error.code ?? "database_error",
    );
    return json({ error: "release_publication_rejected" }, 409);
  }
  return json({ published: true }, 201);
}

async function checkLatest(req: Request): Promise<Response> {
  if (
    !SUPABASE_URL || !ANON_KEY || !SERVICE_KEY ||
    !validAuthorizedUserConfiguration()
  ) {
    return json({ error: "service_unavailable" }, 503);
  }
  const token = bearer(req);
  if (!token) return json({ error: "authentication_required" }, 401);
  const userClient = createClient(SUPABASE_URL, ANON_KEY, {
    global: { headers: { Authorization: `Bearer ${token}` } },
    auth: { persistSession: false, autoRefreshToken: false },
  });
  const { data: { user }, error: authError } = await userClient.auth.getUser(
    token,
  );
  if (authError || !user) {
    return json({ error: "authentication_required" }, 401);
  }
  if (!ALLOWED_USERS.includes(user.id)) {
    return json({ error: "access_denied" }, 403);
  }

  const admin = createClient(SUPABASE_URL, SERVICE_KEY, {
    auth: { persistSession: false, autoRefreshToken: false },
  });
  const { data: release, error } = await admin.from("app_releases")
    .select(
      "version_code,version_name,application_id,release_notes,apk_filename,apk_storage_path,sha256,signing_certificate_sha256,release_date,mandatory",
    )
    .eq("is_latest", true).maybeSingle();
  if (error) {
    console.error(
      "Latest release lookup failed",
      error.code ?? "database_error",
    );
    return json({ error: "service_unavailable" }, 503);
  }
  if (!release) return json({ release: null });
  const { data: signed, error: signError } = await admin.storage
    .from("app-releases").createSignedUrl(
      release.apk_storage_path,
      DOWNLOAD_TTL_SECONDS,
    );
  if (signError || !signed?.signedUrl) {
    console.error(
      "Signed release URL could not be created",
      signError?.name ?? "storage_error",
    );
    return json({ error: "service_unavailable" }, 503);
  }
  const downloadUrl = new URL(signed.signedUrl, SUPABASE_URL).toString();
  return json({
    release: {
      versionCode: release.version_code,
      versionName: release.version_name,
      applicationId: release.application_id,
      releaseNotes: release.release_notes,
      apkFilename: release.apk_filename,
      apkStoragePath: release.apk_storage_path,
      sha256: release.sha256,
      signingCertificateSha256: release.signing_certificate_sha256,
      releaseDate: release.release_date,
      mandatory: release.mandatory,
      signedDownloadUrl: downloadUrl,
    },
  });
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204 });
  try {
    if (req.method === "POST") return await publish(req);
    if (req.method === "GET") return await checkLatest(req);
    return json({ error: "method_not_allowed" }, 405);
  } catch (error) {
    console.error(
      "Release endpoint failed",
      error instanceof Error ? error.name : "unknown_error",
    );
    return json({ error: "service_unavailable" }, 503);
  }
});
