import { createClient } from "npm:@supabase/supabase-js@2";

type Attachment = { bucket_id: string; object_path: string };
type ExpiringMessage = {
  id: string;
  message_type: string;
  message_attachments?: Attachment[] | null;
};

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });

async function sha256(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return [...new Uint8Array(digest)].map((byte) => byte.toString(16).padStart(2, "0")).join("");
}

Deno.serve(async (req: Request) => {
  if (req.method !== "POST") return json({ error: "Method not allowed" }, 405);

  const url = Deno.env.get("SUPABASE_URL");
  const publishableKeys = JSON.parse(Deno.env.get("SUPABASE_PUBLISHABLE_KEYS") ?? "{}");
  const secretKeys = JSON.parse(Deno.env.get("SUPABASE_SECRET_KEYS") ?? "{}");
  const publishableKey = publishableKeys.default ?? Deno.env.get("SUPABASE_ANON_KEY");
  const secretKey = secretKeys.default ?? Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  const cleanupToken = req.headers.get("x-cleanup-token");

  if (!url || !publishableKey || !secretKey || !cleanupToken) {
    return json({ error: "Unauthorized" }, 401);
  }

  // Only a SHA-256 hash is readable through the public table; the token stays in Vault.
  const verifier = createClient(url, publishableKey, {
    auth: { autoRefreshToken: false, persistSession: false },
  });
  const [{ data: guard, error: guardError }, suppliedHash] = await Promise.all([
    verifier.from("vlachati_cleanup_guard").select("token_hash").eq("singleton", true).maybeSingle(),
    sha256(cleanupToken),
  ]);
  if (guardError || !guard || guard.token_hash !== suppliedHash) {
    return json({ error: "Unauthorized" }, 401);
  }

  const supabase = createClient(url, secretKey, {
    auth: { autoRefreshToken: false, persistSession: false },
  });

  // Current app attachment types: image, video, audio (voice notes and music), file.
  const rules = [
    { type: "video", days: 3 },
    { type: "image", days: 4 },
    { type: "audio", days: 4 },
    { type: "file", days: 4 },
    { type: "text", days: 4 },
  ];

  const totals: Record<string, number> = {};
  try {
    for (const rule of rules) {
      const cutoff = new Date(Date.now() - rule.days * 24 * 60 * 60 * 1000).toISOString();
      let deleted = 0;

      while (true) {
        const { data, error } = await supabase
          .from("messages")
          .select("id,message_type,message_attachments(bucket_id,object_path)")
          .eq("message_type", rule.type)
          .lt("created_at", cutoff)
          .order("created_at", { ascending: true })
          .limit(500);

        if (error) throw new Error(`Could not load expired ${rule.type} messages: ${error.message}`);
        const rows = (data ?? []) as ExpiringMessage[];
        if (rows.length === 0) break;

        const byBucket = new Map<string, Set<string>>();
        for (const row of rows) {
          for (const attachment of row.message_attachments ?? []) {
            if (!attachment.bucket_id || !attachment.object_path) continue;
            if (!byBucket.has(attachment.bucket_id)) byBucket.set(attachment.bucket_id, new Set());
            byBucket.get(attachment.bucket_id)!.add(attachment.object_path);
          }
        }

        // Storage objects must be removed through the Storage API, not SQL.
        for (const [bucket, pathsSet] of byBucket) {
          const paths = [...pathsSet];
          for (let i = 0; i < paths.length; i += 1000) {
            const { error: storageError } = await supabase.storage.from(bucket).remove(paths.slice(i, i + 1000));
            if (storageError) throw new Error(`Could not remove expired files from ${bucket}: ${storageError.message}`);
          }
        }

        const ids = rows.map((row) => row.id);
        const { error: deleteError } = await supabase.from("messages").delete().in("id", ids);
        if (deleteError) throw new Error(`Could not delete expired ${rule.type} messages: ${deleteError.message}`);

        deleted += ids.length;
        if (rows.length < 500) break;
      }
      totals[rule.type] = deleted;
    }

    return json({ success: true, deleted_messages: totals });
  } catch (error) {
    console.error("Expired chat content cleanup failed:", error);
    return json({ success: false, error: String(error) }, 500);
  }
});
