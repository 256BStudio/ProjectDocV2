import "jsr:@supabase/functions-js/edge-runtime.d.ts";

const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Content-Type": "application/json",
};
const json = (status: number, data: unknown) => new Response(JSON.stringify(data), { status, headers: cors });

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") return json(405, { error: "Method not allowed" });

  try {
    const { username, password } = await req.json();
    const normalized = String(username ?? "").trim().toLowerCase();
    if (!/^[a-z0-9._-]{3,32}$/.test(normalized) || typeof password !== "string" || password.length < 1) {
      return json(400, { error: "Enter a valid username and password." });
    }

    const url = Deno.env.get("SUPABASE_URL")!;
    const service = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
    const anon = Deno.env.get("SUPABASE_ANON_KEY")!;
    const headers = { apikey: service, Authorization: `Bearer ${service}` };

    const profileRes = await fetch(`${url}/rest/v1/profiles?select=id,username,display_name,role,is_active&username=eq.${encodeURIComponent(normalized)}&limit=1`, { headers });
    if (!profileRes.ok) throw new Error("Unable to verify account.");
    const profiles = await profileRes.json();
    const profile = profiles[0];
    if (!profile || !profile.is_active) return json(401, { error: "Invalid username or password." });

    const authUserRes = await fetch(`${url}/auth/v1/admin/users/${profile.id}`, { headers });
    if (!authUserRes.ok) return json(401, { error: "Account credentials are not available. Ask an administrator to reset the account." });
    const authUser = await authUserRes.json();
    if (!authUser.email) return json(401, { error: "Account credentials are not configured." });

    const tokenRes = await fetch(`${url}/auth/v1/token?grant_type=password`, {
      method: "POST",
      headers: { apikey: anon, "Content-Type": "application/json" },
      body: JSON.stringify({ email: authUser.email, password }),
    });
    const tokenData = await tokenRes.json();
    if (!tokenRes.ok) return json(401, { error: "Invalid username or password." });

    return json(200, {
      access_token: tokenData.access_token,
      refresh_token: tokenData.refresh_token,
      expires_in: tokenData.expires_in,
      profile,
    });
  } catch (error) {
    console.error("projectdoc-login", error);
    return json(500, { error: "Sign in is temporarily unavailable." });
  }
});
