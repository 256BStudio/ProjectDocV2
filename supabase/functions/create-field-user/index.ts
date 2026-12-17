import { createClient } from "https://esm.sh/@supabase/supabase-js@2";
const cors = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type", "Access-Control-Allow-Methods": "POST, OPTIONS" };
Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") return Response.json({ error: "Method not allowed" }, { status: 405, headers: cors });
  const url=Deno.env.get("SUPABASE_URL"); const anon=Deno.env.get("SUPABASE_ANON_KEY"); const service=Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  if(!url||!anon||!service) return Response.json({error:"Server configuration is incomplete"},{status:500,headers:cors});
  const auth=req.headers.get("Authorization");
  if(!auth?.startsWith("Bearer ")) return Response.json({error:"Missing access token"},{status:401,headers:cors});
  const caller=createClient(url,anon,{global:{headers:{Authorization:auth}},auth:{persistSession:false,autoRefreshToken:false}});
  const admin=createClient(url,service,{auth:{persistSession:false,autoRefreshToken:false}});
  const {data:userData,error:userError}=await caller.auth.getUser();
  if(userError||!userData.user) return Response.json({error:"Invalid session"},{status:401,headers:cors});
  const {data:actor,error:actorError}=await admin.from("profiles").select("role,is_active").eq("id",userData.user.id).maybeSingle();
  if(actorError||actor?.role!=="admin"||actor?.is_active!==true) return Response.json({error:"Administrator access required"},{status:403,headers:cors});
  const body=await req.json().catch(()=>({}));
  const displayName=String(body.display_name??"").trim();
  const username=String(body.username??"").trim().toLowerCase();
  const password=String(body.password??"");
  const role=String(body.role??"");
  if(displayName.length<2||!/^[a-z0-9._-]{3,32}$/.test(username)||password.length<8||!["coverage","scanner","field"].includes(role))
    return Response.json({error:"Enter a name, valid username, password of at least 8 characters, and access type."},{status:400,headers:cors});
  const email=username+"@users.projectdoc.invalid";
  const {data:created,error:createError}=await admin.auth.admin.createUser({email,password,email_confirm:true,user_metadata:{display_name:displayName,username}});
  if(createError||!created.user) return Response.json({error:createError?.message??"Account creation failed"},{status:400,headers:cors});
  const {error:insertError}=await admin.from("profiles").insert({id:created.user.id,username,display_name:displayName,role,is_active:true});
  if(insertError){await admin.auth.admin.deleteUser(created.user.id);return Response.json({error:insertError.message.includes("profiles_username")?"That username is already taken.":"Profile creation failed."},{status:400,headers:cors});}
  return Response.json({id:created.user.id,username,role},{headers:cors});
});