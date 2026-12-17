import "jsr:@supabase/functions-js/edge-runtime.d.ts";

const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Content-Type": "application/json",
};
const reply = (status: number, data: unknown) => new Response(JSON.stringify(data), { status, headers: cors });

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") return reply(405, { error: "Method not allowed" });

  try {
    const auth = req.headers.get("Authorization") ?? "";
    const jwt = auth.replace(/^Bearer\s+/i, "");
    if (!jwt) return reply(401, { error: "Sign in required." });

    const url = Deno.env.get("SUPABASE_URL")!;
    const service = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
    const anon = Deno.env.get("SUPABASE_ANON_KEY")!;
    const adminHeaders = { apikey: service, Authorization: `Bearer ${service}`, "Content-Type": "application/json" };

    const userRes = await fetch(`${url}/auth/v1/user`, { headers: { apikey: anon, Authorization: `Bearer ${jwt}` } });
    if (!userRes.ok) return reply(401, { error: "Session expired. Sign in again." });
    const authUser = await userRes.json();

    const profileRes = await fetch(`${url}/rest/v1/profiles?select=id,role,is_active&id=eq.${authUser.id}&limit=1`, { headers: adminHeaders });
    const profiles = await profileRes.json();
    if (!profiles[0]?.is_active || profiles[0]?.role !== "admin") return reply(403, { error: "Administrator access required." });

    const input = await req.json();
    const action = String(input.action ?? "");
    const rest = async (path: string, method = "GET", body?: unknown, prefer?: string) => {
      const response = await fetch(`${url}/rest/v1/${path}`, {
        method,
        headers: { ...adminHeaders, ...(prefer ? { Prefer: prefer } : {}) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      });
      const raw = await response.text();
      if (!response.ok) throw new Error(raw || `Database request failed (${response.status})`);
      return raw ? JSON.parse(raw) : null;
    };

    if (action === "create_personnel") {
      const fullName = String(input.full_name ?? "").trim();
      const username = String(input.username ?? "").trim().toLowerCase();
      const password = String(input.password ?? "");
      const role = String(input.role ?? "");
      if (!fullName || !/^[a-z0-9._-]{3,32}$/.test(username) || password.length < 8 || !["field", "coverage", "scanner"].includes(role)) {
        return reply(400, { error: "Check the name, username, password (8+ characters), and access type." });
      }
      const existing = await rest(`profiles?select=id&username=eq.${encodeURIComponent(username)}&limit=1`);
      if (existing.length) return reply(409, { error: "That username is already in use." });
      const createRes = await fetch(`${url}/auth/v1/admin/users`, {
        method: "POST", headers: adminHeaders,
        body: JSON.stringify({ email: `${username}@projectdoc.local`, password, email_confirm: true }),
      });
      const created = await createRes.json();
      if (!createRes.ok) return reply(400, { error: created.msg ?? created.message ?? "Unable to create account." });
      await rest("profiles", "POST", { id: created.id, username, display_name: fullName, role, is_active: true }, "return=minimal");
      return reply(200, { success: true, username });
    }

    if (action === "set_active") {
      const id = String(input.profile_id ?? "");
      await rest(`profiles?id=eq.${id}`, "PATCH", { is_active: !!input.is_active }, "return=minimal");
      return reply(200, { success: true });
    }

    if (action === "remove_account") {
      const id = String(input.profile_id ?? "");
      await rest(`profiles?id=eq.${id}`, "PATCH", { is_active: false }, "return=minimal");
      await rest(`assignments?assigned_to=eq.${id}`, "PATCH", { is_active: false }, "return=minimal");
      return reply(200, { success: true, preserved_submissions: true });
    }

    if (action === "remove_assignments") {
      const id = String(input.profile_id ?? "");
      const schoolId = input.school_catalog_id ? String(input.school_catalog_id) : "";
      const filter = `assignments?assigned_to=eq.${id}${schoolId ? `&school_catalog_id=eq.${schoolId}` : ""}`;
      await rest(filter, "PATCH", { is_active: false }, "return=minimal");
      return reply(200, { success: true });
    }

    if (action === "assign_schools") {
      const profileIds: string[] = Array.isArray(input.profile_ids) ? input.profile_ids.map(String) : [];
      const schoolIds: number[] = Array.isArray(input.school_catalog_ids) ? input.school_catalog_ids.map(Number).filter(Number.isFinite) : [];
      if (!profileIds.length || !schoolIds.length) return reply(400, { error: "Select at least one personnel account and one school." });
      const rows: Record<string, unknown>[] = [];
      for (const profileId of profileIds) {
        const target = await rest(`profiles?select=id,role,is_active&id=eq.${profileId}&limit=1`);
        const p = target[0];
        if (!p?.is_active || !["field", "coverage", "scanner"].includes(p.role)) continue;
        const types = p.role === "field" ? ["coverage", "scanner"] : [p.role];
        for (const school_catalog_id of schoolIds) {
          for (const assignment_type of types) rows.push({ school_catalog_id, assigned_to: profileId, assignment_type, assigned_by: authUser.id, is_active: true });
        }
      }
      if (!rows.length) return reply(400, { error: "No active compatible personnel accounts were selected." });
      await rest("assignments?on_conflict=school_catalog_id,assigned_to,assignment_type", "POST", rows, "resolution=merge-duplicates,return=minimal");
      return reply(200, { success: true, assignments_created: rows.length });
    }

    if (action === "update_password") {
      const id = String(input.profile_id ?? "");
      const password = String(input.password ?? "");
      if (password.length < 8) return reply(400, { error: "Password must contain at least 8 characters." });
      const update = await fetch(`${url}/auth/v1/admin/users/${id}`, { method: "PUT", headers: adminHeaders, body: JSON.stringify({ password }) });
      if (!update.ok) return reply(400, { error: "Unable to update password." });
      return reply(200, { success: true });
    }

    return reply(400, { error: "Unknown administrator action." });
  } catch (error) {
    console.error("projectdoc-admin", error);
    return reply(500, { error: "The requested administrator action could not be completed." });
  }
});
