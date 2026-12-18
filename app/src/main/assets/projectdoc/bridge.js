(function () {
  "use strict";
  const Native = window.ProjectDocNative;
  if (!Native) return;
  let introSeenTimerScheduled = false;
  let syncRequested = false;

  function showInitialDataRefreshOverlay() {
    let style = document.getElementById("projectdoc-data-refresh-style");
    if (!style) {
      style = document.createElement("style");
      style.id = "projectdoc-data-refresh-style";
      style.textContent = `
        #projectdoc-data-refresh-overlay{position:fixed;inset:0;z-index:99999;display:grid;place-items:center;
          padding:24px;background:rgba(7,25,54,.82);backdrop-filter:blur(6px);}
        #projectdoc-data-refresh-overlay .sync-card{width:min(330px,100%);background:#fff;border:1px solid #CBD5E1;
          border-radius:22px;padding:25px 22px;text-align:center;box-shadow:0 18px 50px rgba(0,0,0,.28);}
        #projectdoc-data-refresh-overlay .sync-spinner{width:48px;height:48px;border:4px solid #DBE6F8;
          border-top-color:#143B75;border-radius:50%;margin:0 auto 16px;animation:pd-sync-spin .8s linear infinite;}
        #projectdoc-data-refresh-overlay .sync-title{font-size:16px;font-weight:800;color:#071936;margin-bottom:6px;}
        #projectdoc-data-refresh-overlay .sync-message{font-size:12px;line-height:1.5;color:#52627A;}
        @keyframes pd-sync-spin{to{transform:rotate(360deg)}}
      `;
      document.head.appendChild(style);
    }
    let overlay = document.getElementById("projectdoc-data-refresh-overlay");
    if (!overlay) {
      overlay = document.createElement("div");
      overlay.id = "projectdoc-data-refresh-overlay";
      document.body.appendChild(overlay);
    }
    overlay.innerHTML = `<div class="sync-card" role="status" aria-live="polite">
      <div class="sync-spinner"></div><div class="sync-title">Refreshing Latest Records</div>
      <div class="sync-message">Project DOC is checking your latest assignments, school records, and submissions before opening the workspace.</div>
    </div>`;
  }

  function showDriveSyncOverlay(message) {
    let style = document.getElementById("projectdoc-sync-style");
    if (!style) {
      style = document.createElement("style");
      style.id = "projectdoc-sync-style";
      style.textContent = `
        #projectdoc-sync-overlay{position:fixed;inset:0;z-index:100000;display:grid;place-items:center;
          padding:24px;background:rgba(7,25,54,.78);backdrop-filter:blur(5px);}
        #projectdoc-sync-overlay .sync-card{width:min(320px,100%);background:#fff;border:1px solid #CBD5E1;
          border-radius:22px;padding:25px 22px;text-align:center;box-shadow:0 18px 50px rgba(0,0,0,.28);}
        #projectdoc-sync-overlay .sync-spinner{width:48px;height:48px;border:4px solid #DBE6F8;
          border-top-color:#143B75;border-radius:50%;margin:0 auto 16px;animation:pd-sync-spin .8s linear infinite;}
        #projectdoc-sync-overlay .sync-title{font-size:16px;font-weight:800;color:#071936;margin-bottom:6px;}
        #projectdoc-sync-overlay .sync-message{font-size:12px;line-height:1.5;color:#52627A;}
        @keyframes pd-sync-spin{to{transform:rotate(360deg)}}
      `;
      document.head.appendChild(style);
    }
    let overlay = document.getElementById("projectdoc-sync-overlay");
    if (!overlay) {
      overlay = document.createElement("div");
      overlay.id = "projectdoc-sync-overlay";
      document.body.appendChild(overlay);
    }
    overlay.innerHTML = `<div class="sync-card" role="status" aria-live="polite">
      <div class="sync-spinner"></div><div class="sync-title">Syncing to Google Drive</div>
      <div class="sync-message">${esc(message || "Uploading your files. Please keep Project DOC open and do not tap Sync again.")}</div>
    </div>`;
  }

  const taskNames = {
    DR: "Delivery Receipt (DR)",
    IAR: "Inspection and Acceptance Report (IAR)",
    ITR: "Inventory Transfer Report (ITR)",
    CCD: "Certificate of Complete Delivery (CCD)"
  };
  const esc = value => String(value == null ? "" : value).replace(/[&<>"']/g, ch =>
    ({ "&":"&amp;", "<":"&lt;", ">":"&gt;", '"':"&quot;", "'":"&#39;" }[ch]));
  const parse = raw => {
    try { return typeof raw === "string" ? JSON.parse(raw) : (raw || {}); }
    catch (_) { return {}; }
  };
  const accessName = role => ({ admin:"Admin", coverage:"Coverage", scanner:"Scanner", field:"Field" }[role] || role || "Field");

  function applySnapshot(raw) {
    const data = parse(raw);
    const profile = data.profile || null;
    state.introPlayed = !!data.introPlayed;
    const splash = document.getElementById("splash-screen");
    if (state.introPlayed && splash) {
      splash.style.display = "none";
    } else if (!introSeenTimerScheduled) {
      introSeenTimerScheduled = true;
      setTimeout(() => {
        state.introPlayed = true;
        Native.markIntroSeen();
      }, 4400);
    }
    state.isOnline = !!data.isOnline;
    state.driveConnected = !!data.driveConnected;
    state.dataSyncStatus = String(data.dataSyncStatus || 'idle').toLowerCase();
    state.lastSyncedAt = Number(data.lastSyncedAt || 0);
    state.role = profile ? String(profile.role || "").toLowerCase() : null;
    state.user = profile ? { name: profile.displayName || profile.username || "User" } : null;
    state.accounts = Array.isArray(data.accounts) ? data.accounts : [];
    state.schools = Array.isArray(data.schools) ? data.schools : [];
    state.files = Array.isArray(data.files) ? data.files : [];
    state.offlineQueue = Array.isArray(data.offlineQueue) ? data.offlineQueue : [];
    state.activeAssignments = Array.isArray(data.activeAssignments) ? data.activeAssignments : [];
    state.metrics = data.metrics || {};
    state.catalog = data.catalog || state.catalog || { projects:[], lots:[], regions:[], divisions:[] };
    state.pendingCount = Number(data.pendingCount || 0);
    if (profile) {
      if (!state.selectedSchoolId || !state.schools.some(s => String(s.id) === String(state.selectedSchoolId))) {
        state.selectedSchoolId = state.schools.length ? String(state.schools[0].id) : "";
      }
      document.getElementById("login-screen").style.display = "none";
      document.getElementById("main-app").classList.add("active");
      if (state.isOnline && state.dataSyncStatus === "refreshing") showInitialDataRefreshOverlay();
      else document.getElementById("projectdoc-data-refresh-overlay")?.remove();
      if (!state.tab) state.tab = "overview";
      render();
    } else {
      state.role = null;
      state.user = null;
      document.getElementById("projectdoc-data-refresh-overlay")?.remove();
      document.getElementById("main-app").classList.remove("active");
      document.getElementById("login-screen").style.display = "flex";
      const loginButton = document.querySelector("#login-screen .btn-primary");
      if (loginButton) {
        loginButton.disabled = false;
        loginButton.textContent = "Sign In";
      }
      const passwordField = document.getElementById("login-password");
      if (passwordField) passwordField.value = "";
    }
  }

  window.ProjectDoc = {
    onSnapshot: applySnapshot,
    onLoginError: message => {
      const btn = document.querySelector("#login-screen .btn-primary");
      if (btn) { btn.disabled = false; btn.textContent = "Sign In"; }
      const passwordField = document.getElementById("login-password");
      if (passwordField) passwordField.value = "";
      showToast(message || "Login failed.");
    },
    onNotice: message => showToast(message || ""),
    onSyncState: (running, succeeded, message) => {
      if (!syncRequested) return;
      if (running) {
        showDriveSyncOverlay(message || "Uploading your files. Please do not close Project DOC.");
        return;
      }
      syncRequested = false;
      state.syncBusy = false;
      document.getElementById("projectdoc-sync-overlay")?.remove();
      renderContent();
      showToast(message || (succeeded ? "Drive sync completed." : "Drive sync did not complete. Try again."));
    },
    onCatalog: (column, raw) => {
      const data = parse(raw);
      const key = ({ project_name:"projects", lot_name:"lots", region:"regions", division:"divisions" })[column];
      if (key) state.catalog[key] = Array.isArray(data.values) ? data.values : [];
      if (column === "project_name" && !state.assignProject && state.catalog.projects.length) {
        state.assignProject = state.catalog.projects[0];
        Native.loadCatalog("lot_name", state.assignProject, "", "");
      }
      if (column === "lot_name" && state.assignLot && !state.catalog.lots.includes(state.assignLot)) state.assignLot = "";
      renderContent();
    },
    onSchoolResults: raw => {
      const data = parse(raw);
      state.assignCandidates = Array.isArray(data.schools) ? data.schools : [];
      renderContent();
    }
  };

  window.handleLogin = function () {
    const username = document.getElementById("login-username").value.trim();
    const password = document.getElementById("login-password").value;
    if (!username || !password) { showToast("Enter your username and password."); return; }
    const button = document.querySelector("#login-screen .btn-primary");
    if (button) { button.disabled = true; button.textContent = "Signing In…"; }
    Native.login(username, password);
  };

  window.signOut = function () {
    state.tab = "overview";
    state.selectedSchoolId = "";
    const button = document.querySelector("#login-screen .btn-primary");
    if (button) { button.disabled = false; button.textContent = "Sign In"; }
    const username = document.getElementById("login-username");
    const password = document.getElementById("login-password");
    if (username) username.value = "";
    if (password) password.value = "";
    Native.signOut();
  };
  window.toggleOnline = function () {
    Native.refresh();
    showToast("Refreshing connection status…");
  };
  window.switchTab = function (tab) {
    state.tab = tab;
    render();
    if (state.role === "admin" && tab === "assign" && !state.catalog.projects.length) {
      Native.loadCatalog("project_name", "", "", "");
    }
    // Refresh the Supabase snapshot whenever the user opens a data-bearing panel.
    // This keeps newly uploaded/reassigned school evidence from remaining stale in the UI.
    if (["overview","schools","work","files","accounts"].includes(tab)) Native.refresh();
  };
  window.syncNow = function () {
    if (syncRequested) return;
    if (!state.isOnline) {
      showToast("Offline: files are safely saved on this phone and will sync when connected.");
      return;
    }
    if (!state.driveConnected) {
      showToast("Connect Google Drive before syncing.");
      return;
    }
    syncRequested = true;
    state.syncBusy = true;
    renderContent();
    showDriveSyncOverlay("Uploading your queued files. Please keep Project DOC open to prevent duplicate submissions.");
    Native.syncNow();
  };

  window.createAccount = function () {
    const name = document.getElementById("new-name")?.value.trim() || "";
    const username = document.getElementById("new-user")?.value.trim() || "";
    const password = document.getElementById("new-pass")?.value || "";
    const access = document.getElementById("new-role")?.value || "Field";
    const role = ({ Field:"field", Coverage:"coverage", Scanner:"scanner" })[access] || "field";
    if (!name || !username || password.length < 8) {
      showToast("Enter a full name, username, and password with at least 8 characters.");
      return;
    }
    Native.createAccount(name, username, password, role);
  };

  window.adminAssignHTML = function () {
    const cat = state.catalog || { projects:[], lots:[], regions:[], divisions:[] };
    const options = (items, value, emptyText) => `<option value="">${emptyText}</option>` +
      (items || []).map(x => `<option value="${esc(x)}" ${String(x)===String(value)?"selected":""}>${esc(x)}</option>`).join("");
    const canSchools = !!(state.assignProject && state.assignLot && state.assignRegion && state.assignDivision);
    const candidates = (state.assignCandidates || []).filter(s =>
      String(s.sid || s.id).toLowerCase().includes((state.assignSchoolSearch || "").toLowerCase()) ||
      String(s.name || "").toLowerCase().includes((state.assignSchoolSearch || "").toLowerCase())
    );
    const accounts = state.accounts.filter(a => a.role !== "admin" &&
      (!state.assignAccountSearch || a.username.toLowerCase().includes(state.assignAccountSearch.toLowerCase())));
    return `
      <div class="curved-box">
        <div class="box-title" style="margin-bottom:8px;">1. Select Project Details</div>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;">
          <div class="field-group" style="margin:0;"><label>Project</label>
            <select class="select" onchange="state.assignProject=this.value;state.assignLot='';state.assignRegion='';state.assignDivision='';state.assignCandidates=[];NativeProjectDocLoad('lot_name');renderContent();">${options(cat.projects,state.assignProject,"Choose Project…")}</select>
          </div>
          <div class="field-group" style="margin:0;"><label>Lot</label>
            <select class="select" ${!state.assignProject?"disabled":""} onchange="state.assignLot=this.value;state.assignRegion='';state.assignDivision='';NativeProjectDocLoad('region');renderContent();">${options(cat.lots,state.assignLot,"Choose Lot…")}</select>
          </div>
          <div class="field-group" style="margin:0;"><label>Region</label>
            <select class="select" ${!state.assignLot?"disabled":""} onchange="state.assignRegion=this.value;state.assignDivision='';NativeProjectDocLoad('division');renderContent();">${options(cat.regions,state.assignRegion,"Choose Region…")}</select>
          </div>
          <div class="field-group" style="margin:0;"><label>Division</label>
            <select class="select" ${!state.assignRegion?"disabled":""} onchange="state.assignDivision=this.value;state.assignCandidates=[];NativeProjectDocSearchSchools();renderContent();">${options(cat.divisions,state.assignDivision,"Choose Division…")}</select>
          </div>
        </div>
        ${canSchools ? `
          <div class="box-header" style="margin-top:12px;margin-bottom:6px;">
            <div class="item-title">Schools (${candidates.length})</div>
            <div style="display:flex;gap:5px;">
              <button class="mini-btn" onclick="selectAllAssignSchools()">Select All</button>
              <button class="mini-btn" onclick="clearAssignSchools()">Unselect All</button>
            </div>
          </div>
          <input class="input" style="margin-bottom:8px;" placeholder="Search by SID or School Name…" value="${esc(state.assignSchoolSearch)}"
            oninput="state.assignSchoolSearch=this.value;NativeProjectDocSearchSchools();" />
          <div class="list-stack" style="max-height:190px;overflow-y:auto;">
            ${candidates.map(s=>`
              <label class="check-row">
                <input type="checkbox" ${state.assignSchoolIds.includes(String(s.catalogId))?"checked":""} onchange="toggleAssignSchool('${esc(s.catalogId)}')" />
                <div><div class="item-title">(${esc(s.sid)}) ${esc(s.name)}</div><div class="item-sub">${esc(s.project)} • ${esc(s.lot)}</div></div>
              </label>`).join("")}
          </div>` : `<div class="item-italic" style="margin-top:10px;">Choose Project, Lot, Region, and Division in order to view schools.</div>`}
      </div>
      <div class="curved-box">
        <div class="box-header" style="margin-bottom:6px;">
          <div class="box-title">2. Assign to Account</div>
          <div style="display:flex;gap:5px;">
            <button class="mini-btn" onclick="selectAllAssignUsers()">Select All</button>
            <button class="mini-btn" onclick="clearAssignUsers()">Unselect All</button>
          </div>
        </div>
        <input class="input" style="margin-bottom:8px;" placeholder="Search by Username…" value="${esc(state.assignAccountSearch)}"
          oninput="state.assignAccountSearch=this.value;renderContent();" />
        <div class="list-stack">
          ${accounts.map(a=>`
            <label class="check-row">
              <input type="checkbox" ${state.assignUsernames.includes(a.username)?"checked":""} ${!a.active?"disabled":""} onchange="toggleAssignUser('${esc(a.username)}')" />
              <div style="flex:1;">
                <div class="list-item-row"><div class="item-title">${esc(a.name)}</div><span class="badge badge-blue">${esc(a.access || accessName(a.role))}</span></div>
                <div class="list-item-row" style="margin-top:2px;"><div class="item-italic">${esc(a.username)}</div>
                  <span style="font-size:11px;font-weight:700;color:${a.active?'var(--success)':'var(--danger)'}">${a.active?'Active':'Inactive'}</span></div>
              </div>
            </label>`).join("")}
        </div>
        <button class="btn btn-primary" style="margin-top:12px;" onclick="saveProjectDocAssignments()">Save Assignments</button>
      </div>`;
  };

  window.selectAllAssignSchools = function () {
    const query = String(state.assignSchoolSearch || "").trim().toLowerCase();
    const visible = (state.assignCandidates || []).filter(s =>
      String(s.sid || s.id).toLowerCase().includes(query) ||
      String(s.name || "").toLowerCase().includes(query)
    );
    const selected = new Set((state.assignSchoolIds || []).map(String));
    visible.forEach(s => selected.add(String(s.catalogId)));
    state.assignSchoolIds = Array.from(selected);
    renderContent();
  };
  window.clearAssignSchools = function () {
    state.assignSchoolIds = [];
    renderContent();
  };
  window.selectAllAssignUsers = function () {
    const query = String(state.assignAccountSearch || "").trim().toLowerCase();
    const visible = (state.accounts || []).filter(a =>
      a.role !== "admin" && a.active &&
      (!query || String(a.username || "").toLowerCase().includes(query))
    );
    const selected = new Set(state.assignUsernames || []);
    visible.forEach(a => selected.add(a.username));
    state.assignUsernames = Array.from(selected);
    renderContent();
  };
  window.clearAssignUsers = function () {
    state.assignUsernames = [];
    renderContent();
  };

  window.toggleAssignSchool = function (id) {
    id = String(id);
    const i = state.assignSchoolIds.indexOf(id);
    if (i >= 0) state.assignSchoolIds.splice(i,1); else state.assignSchoolIds.push(id);
  };
  window.toggleAssignUser = function (username) {
    const i = state.assignUsernames.indexOf(username);
    if (i >= 0) state.assignUsernames.splice(i,1); else state.assignUsernames.push(username);
  };
  window.NativeProjectDocLoad = function (column) {
    const cat = { project_name:["","", ""], lot_name:[state.assignProject,"",""], region:[state.assignProject,state.assignLot,""], division:[state.assignProject,state.assignLot,state.assignRegion] }[column] || ["","",""];
    Native.loadCatalog(column,cat[0],cat[1],cat[2]);
  };
  window.NativeProjectDocSearchSchools = function () {
    if (!state.assignDivision) return;
    Native.searchSchools(state.assignSchoolSearch || "",state.assignProject || "",state.assignLot || "",
      state.assignRegion || "",state.assignDivision || "",0);
  };
  window.saveProjectDocAssignments = function () {
    const userIds = state.accounts.filter(a=>state.assignUsernames.includes(a.username)).map(a=>a.id);
    const schoolIds = (state.assignCandidates || []).filter(s=>state.assignSchoolIds.includes(String(s.catalogId))).map(s=>Number(s.catalogId));
    if (!userIds.length || !schoolIds.length) { showToast("Select at least one active account and one school."); return; }
    Native.assign(JSON.stringify(userIds),JSON.stringify(schoolIds));
  };

  window.adminAccountsHTML = function () {
    const list = state.accounts.filter(a => a.role !== "admin" &&
      (!state.accountSearch || a.username.toLowerCase().includes(state.accountSearch.toLowerCase()) ||
       a.name.toLowerCase().includes(state.accountSearch.toLowerCase())));
    return `
      <div class="curved-box">
        <div class="box-title" style="margin-bottom:10px;">Create Field Personnel</div>
        <div class="field-group"><label>Full Name</label><input id="new-name" class="input" placeholder="e.g. Elena Cruz" /></div>
        <div class="field-group"><label>Username (3–32 Letters, Numbers, ._-)</label><input id="new-user" class="input" placeholder="elena.field" /></div>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;">
          <div class="field-group"><label>Temporary Password (8+)</label><input id="new-pass" class="input" type="password" placeholder="••••••••" /></div>
          <div class="field-group"><label>Personnel Access Type</label><select id="new-role" class="select"><option>Field</option><option>Coverage</option><option>Scanner</option></select></div>
        </div>
        <button class="btn btn-primary" onclick="createAccount()">Create Account</button>
      </div>
      <div class="curved-box">
        <div class="box-title" style="margin-bottom:8px;">Active Personnel</div>
        <input class="input" style="margin-bottom:8px;" placeholder="Search by Username…" value="${esc(state.accountSearch)}"
          oninput="state.accountSearch=this.value;renderContent();" />
        <div class="list-stack">
          ${list.map(a=>`
            <div class="list-item" style="cursor:pointer;" onclick="openAccountModal('${esc(a.username)}')">
              <div class="list-item-row"><div class="item-title">${esc(a.name)}</div><span class="badge badge-blue">${esc(a.access || accessName(a.role))}</span></div>
              <div class="list-item-row"><div class="item-italic">${esc(a.username)}</div>
                <span style="font-size:11px;font-weight:700;color:${a.active?'var(--success)':'var(--danger)'}">${a.active?'Active':'Inactive'}</span></div>
            </div>`).join("")}
        </div>
      </div>`;
  };

  window.openAccountModal = function (username) {
    const account = state.accounts.find(a=>a.username===username);
    if (!account) return;
    openModal(`
      <div class="box-title" style="margin-bottom:4px;">Edit ${esc(account.name)}</div>
      <div class="item-italic" style="margin-bottom:12px;">${esc(account.username)} • ${esc(account.access || accessName(account.role))}</div>
      <div class="field-group"><label>Username</label><input id="account-edit-username" class="input" value="${esc(account.username)}" /></div>
      <div class="field-group"><label>New Password (8+ characters; blank keeps current)</label><input id="account-edit-password" class="input" type="password" placeholder="Leave blank to keep current" /></div>
      <div class="item-sub" style="margin-bottom:12px;">Assigned Projects: ${esc((account.assignedProjects||[]).join(", ") || "None")}</div>
      <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;">
        <button class="btn btn-tonal" onclick="closeModal()">Cancel</button>
        <button class="btn btn-primary" onclick="saveProjectDocAccount('${esc(account.id)}')">Save Changes</button>
        <button class="btn btn-tonal" onclick="NativeProjectDocSetActive('${esc(account.id)}',${!account.active})">${account.active?"Disable Account":"Enable Account"}</button>
        <button class="btn btn-danger" onclick="NativeProjectDocRemoveAccount('${esc(account.id)}')">Remove Account</button>
        ${(account.assignedProjects||[]).length?'<button class="btn btn-danger" style="grid-column:1 / -1;" onclick="NativeProjectDocClearAssignments(\''+esc(account.id)+'\')">Clear All Assignments</button>':''}
      </div>`);
  };

  window.saveProjectDocAccount = function (id) {
    const username = document.getElementById("account-edit-username")?.value.trim() || "";
    const password = document.getElementById("account-edit-password")?.value || "";
    Native.updateAccount(id,username,password);
  };
  window.NativeProjectDocSetActive = function (id,active) { Native.setAccountActive(id,active); closeModal(); };
  window.NativeProjectDocRemoveAccount = function (id) { Native.removeAccount(id); closeModal(); };
  window.NativeProjectDocClearAssignments = function (id) { Native.clearAssignments(id); closeModal(); };
  window.clearProjectDocAssignments = function (id) { Native.clearAssignments(id); };

  window.adminFilesHTML = function () {
    const query = (state.fileSearch || "").toLowerCase();
    const grouped = new Map();
    state.files.forEach(file => {
      const key = `${file.schoolId}|${file.project}|${file.lot}`;
      if (!grouped.has(key)) grouped.set(key, {
        id:String(file.schoolId),name:file.schoolName,project:file.project,lot:file.lot,
        region:file.region,division:file.division,files:0
      });
      grouped.get(key).files++;
    });
    state.schools.forEach(s => {
      const key = `${s.id}|${s.project}|${s.lot}`;
      if (!grouped.has(key)) grouped.set(key,{id:String(s.id),name:s.name,project:s.project,
        lot:s.lot,region:s.region,division:s.division,files:0});
    });
    const schools = [...grouped.values()].filter(s =>
      `${s.project} ${s.lot} ${s.id} ${s.name}`.toLowerCase().includes(query)
    );
    return `
      <div class="curved-box">
        <div class="box-title" style="margin-bottom:4px;">School Files</div>
        <div class="path-box">ProjectDocV2 &gt; PROJECT &gt; LOT &gt; REGION &gt; DIVISION &gt; SCHOOL</div>
        <input class="input" style="margin:10px 0;" placeholder="Search Project, Lot, School ID, Name…" value="${esc(state.fileSearch)}"
          oninput="state.fileSearch=this.value;renderContent();" />
        <div class="list-stack">
          ${schools.slice(0,40).map(s=>{
            const assigned = state.schools.find(x=>String(x.id)===String(s.id) && x.project===s.project && x.lot===s.lot);
            const complete = assigned ? isComplete(assigned,"field") : false;
            const badge = assigned ? (complete?'<span class="badge badge-green">Completed</span>':'<span class="badge badge-red">Incomplete</span>')
              : '<span class="badge badge-blue">Files Stored</span>';
            return `<div class="list-item" style="cursor:pointer;" onclick="openSchoolFilesModal('${esc(s.id)}','${esc(s.project)}','${esc(s.lot)}')">
              <div class="list-item-row"><div class="item-title">(${esc(s.id)}) ${esc(s.name)}</div>${badge}</div>
              <div class="item-sub">${s.files} uploaded file(s) • Tap to view</div>
            </div>`;
          }).join("")}
          ${schools.length===0?'<div class="item-sub">No matching schools or uploaded files.</div>':''}
        </div>
      </div>`;
  };

  window.openSchoolFilesModal = function (sid,project,lot) {
    const files = state.files.filter(f=>String(f.schoolId)===String(sid) &&
      (!project || f.project===project) && (!lot || f.lot===lot));
    const assigned = state.schools.find(s=>String(s.id)===String(sid) &&
      (!project || s.project===project) && (!lot || s.lot===lot));
    const first = files[0];
    const school = assigned || (first ? {id:sid,name:first.schoolName,project:first.project,lot:first.lot} : null);
    if (!school) { showToast("No school record or uploaded files found."); return; }
    openModal(`
      <div class="box-title" style="margin-bottom:4px;">${esc(school.name)}</div>
      <div class="item-sub" style="margin-bottom:12px;">ID: ${esc(school.id)} • ${files.length} file(s)</div>
      <div class="list-stack" style="margin-bottom:12px;">
        ${files.length ? files.map(f=>`
          <div class="list-item">
            <div class="list-item-row"><div class="item-title">${esc(f.fileName)}</div><span class="badge badge-blue">${f.mimeType==="application/pdf"?"PDF":"JPG"}</span></div>
            <div class="item-sub">${esc(f.category)} • ${esc(f.uploader)}</div>
            <div class="filter-row" style="margin-top:5px;">
              <button class="btn btn-tonal btn-sm" onclick="NativeProjectDocOpenFile('${encodeURIComponent(f.driveUrl||"")}')">View</button>
              <button class="btn btn-tonal btn-sm" onclick="NativeProjectDocReview('${esc(f.id)}','Approved')">Approve</button>
              <button class="btn btn-danger btn-sm" onclick="NativeProjectDocReview('${esc(f.id)}','Needs Revision')">Needs Revision</button>
            </div>
          </div>`).join("") : '<div class="item-sub">No Drive files uploaded yet.</div>'}
      </div>
      <button class="btn btn-primary" onclick="closeModal()">Close</button>`);
  };

  window.connectProjectDocDrive = function () { Native.connectDrive(); };
  window.NativeProjectDocReview = function (id,status) { Native.reviewFile(id,status); closeModal(); };
  window.NativeProjectDocOpenFile = function (encoded) { try { Native.openFile(decodeURIComponent(encoded)); } catch (_) {} };

  window.fieldOverviewHTML = function () {
    const totalQ = state.offlineQueue.reduce((sum,q)=>sum+Number(q.files||0),0);
    return `
      <div class="curved-box">
        <div class="kpi-grid">
          <div class="kpi-card"><div class="kpi-val">${state.schools.length}</div><div class="kpi-lbl">Total Assigned Schools</div></div>
          <div class="kpi-card"><div class="kpi-val">${countAllFiles()}</div><div class="kpi-lbl">Total Synced / Uploaded</div></div>
          <div class="kpi-card"><div class="kpi-val">${totalQ}</div><div class="kpi-lbl">Unsynced / Pending</div></div>
          <div class="kpi-card" style="display:flex;flex-direction:column;justify-content:center;gap:6px;">
            <div style="display:flex;align-items:center;justify-content:space-between;font-size:11.5px;font-weight:700;"><span>Google Drive</span><span class="dot ${state.driveConnected?'green':'red'}"></span></div>
            <button class="btn btn-tonal btn-sm" onclick="connectProjectDocDrive()">${state.driveConnected?'Connected':'Sign In Google'}</button>
          </div>
        </div>
      </div>
      <div class="curved-box" style="padding:10px;">
        <button type="button" class="btn btn-primary" style="width:100%;min-height:48px;" onclick="window.switchTab('schools')">🏫 View Assigned Schools</button>
      </div>
      <div class="curved-box">
        <div class="box-header">
          <div><div class="box-title">Offline Upload Queue</div><div class="box-sub">${totalQ} File(s) Waiting</div></div>
          <button class="btn btn-primary btn-sm" style="width:auto;" ${!state.isOnline||totalQ===0||syncRequested?'disabled':''} onclick="syncNow()">${syncRequested?'Uploading…':'Sync Now'}</button>
        </div>
        <div class="list-stack">
          ${state.offlineQueue.length ? state.offlineQueue.map(q=>`
            <div class="list-item">
              <div class="list-item-row"><div class="item-title">(${esc(q.schoolId)}) ${esc(q.name)}</div><span class="badge badge-amber">${q.files} Waiting</span></div>
              <div class="item-italic">Phone Storage &gt; ${esc(q.project)}_${esc(q.schoolId)}_${esc(q.name)}</div>
            </div>`).join("") : '<div class="item-sub" style="text-align:center;padding:10px;">No pending files ✓</div>'}
        </div>
      </div>`;
  };

  window.removeTask = function (sid,type,key) {
    const task = type === "photo" ? key : (key === "OTHERS" ? "Others" : (taskNames[key] || key));
    Native.removeSubmission(String(sid),task);
  };
  window.removeOtherFile = function (sid,index) {
    const school = state.schools.find(s=>String(s.id)===String(sid));
    const file = school?.othersFiles?.[Number(index)];
    if (!school || !file) { showToast("File not found."); return; }
    Native.removeOtherFile(String(school.catalogId),file.file || "");
  };
  window.openPhotoCamera = function (task) {
    const school = state.schools.find(s=>String(s.id)===String(state.selectedSchoolId));
    if (!school) { showToast("Select an assigned school first."); return; }
    Native.capturePhoto(String(school.catalogId),task);
  };
  window.openScannerCamera = function (task) {
    const school = state.schools.find(s=>String(s.id)===String(state.selectedSchoolId));
    if (!school) { showToast("Select an assigned school first."); return; }
    const tag = state.scanOthersType === "Custom" ? (state.scanCustomName || "Custom") : state.scanOthersType;
    openModal(`
      <div class="box-title" style="margin-bottom:4px;">Scanner Settings</div>
      <div class="item-sub" style="margin-bottom:12px;">${esc(task==="OTHERS"?"Others (Multiple Files)":(taskNames[task]||task))} • PDF • Max 9.9 MB</div>
      <div class="field-group"><label>Capture Mode</label>
        <select class="select" id="native-scan-mode">
          <option value="Auto" ${state.scanMode==="Auto"?"selected":""}>Automatic • ML Scanner</option>
          <option value="Manual" ${state.scanMode==="Manual"?"selected":""}>Manual • Multi-Page Camera</option>
        </select>
      </div>
      <div class="field-group"><label>Maximum Pages</label>
        <select class="select" id="native-scan-page-limit">
          ${[5,10,20,30].map(n=>`<option value="${n}" ${n===20?"selected":""}>${n} Pages</option>`).join("")}
        </select>
      </div>
      <div class="field-group"><label>PDF Paper Size</label>
        <select class="select" id="native-scan-size">
          ${["A4","Letter","8.5 x 14"].map(v=>`<option value="${v}">${v}</option>`).join("")}
        </select>
      </div>
      <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-top:12px;">
        <button class="btn btn-tonal" onclick="closeModal()">Cancel</button>
        <button class="btn btn-primary" onclick="startNativeScan('${esc(task)}')">Start Scanner</button>
      </div>`);
  };
  window.startNativeScan = function(task) {
    const school = state.schools.find(s=>String(s.id)===String(state.selectedSchoolId));
    if (!school) { closeModal(); showToast("Select an assigned school first."); return; }
    const mode = document.getElementById("native-scan-mode")?.value || "Auto";
    const pages = Number(document.getElementById("native-scan-page-limit")?.value || 20);
    const size = document.getElementById("native-scan-size")?.value || "A4";
    const tag = state.scanOthersType === "Custom" ? (state.scanCustomName || "Custom") : state.scanOthersType;
    state.scanMode = mode;
    closeModal();
    Native.captureScanner(String(school.catalogId),task,mode,pages,size,tag,state.scanCustomName || "");
  };

  // Native hydration replaces sample content before the first panel is shown.
  const initial = parse(Native.getInitialState());
  applySnapshot(initial);
  Native.refresh();
})();
