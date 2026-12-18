(function () {
  "use strict";
  const Native = window.ProjectDocNative;
  if (!Native) return;
  let introSeenTimerScheduled = false;
  let syncRequested = false;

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
  const asObject = value => value && typeof value === "object" && !Array.isArray(value) ? value : {};
  const asList = value => Array.isArray(value) ? value.filter(item => item && typeof item === "object") : [];
  function normalizeSchool(value) {
    const s = asObject(value);
    const photo = asObject(s.photoTasks);
    const scan = asObject(s.scanTasks);
    Object.keys(photo).forEach(k => { photo[k] = asObject(photo[k]); });
    Object.keys(scan).forEach(k => { scan[k] = asObject(scan[k]); });
    return {
      ...s,
      id: String(s.id ?? s.schoolId ?? ""),
      catalogId: s.catalogId ?? s.schoolCatalogId ?? s.id ?? "",
      name: String(s.name ?? s.schoolName ?? "Unnamed School"),
      project: String(s.project ?? s.projectName ?? ""),
      lot: String(s.lot ?? s.lotName ?? ""),
      region: String(s.region ?? ""),
      division: String(s.division ?? ""),
      photoTasks: photo,
      scanTasks: scan,
      othersFiles: Array.isArray(s.othersFiles) ? s.othersFiles.filter(x => x && typeof x === "object") : []
    };
  }
  function normalizeAccount(value) {
    const a = asObject(value);
    return { ...a, id:String(a.id ?? ""), name:String(a.name ?? a.displayName ?? a.username ?? "Personnel"),
      username:String(a.username ?? ""), role:String(a.role ?? "field").toLowerCase(),
      access:String(a.access ?? accessName(a.role)), active:a.active !== false,
      assignedProjects:Array.isArray(a.assignedProjects) ? a.assignedProjects : [] };
  }
  function normalizeFile(value) {
    const f = asObject(value);
    return { ...f, id:String(f.id ?? ""), schoolId:String(f.schoolId ?? f.school_id ?? ""),
      schoolName:String(f.schoolName ?? f.school_name ?? ""), project:String(f.project ?? ""),
      lot:String(f.lot ?? ""), fileName:String(f.fileName ?? f.file_name ?? f.name ?? ""),
      category:String(f.category ?? f.task ?? "Evidence"), mimeType:String(f.mimeType ?? f.mime_type ?? ""),
      driveUrl:String(f.driveUrl ?? f.drive_url ?? f.webViewLink ?? "") };
  }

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
    state.accounts = asList(data.accounts).map(normalizeAccount);
    state.schools = asList(data.schools).map(normalizeSchool).filter(s => s.id);
    state.files = asList(data.files).map(normalizeFile).filter(f => f.fileName || f.driveUrl);
    state.offlineQueue = asList(data.offlineQueue).map(q => ({ ...q, files:Number(q.files || 0),
      schoolId:String(q.schoolId ?? q.school_id ?? ""), name:String(q.name ?? q.schoolName ?? "School"),
      project:String(q.project ?? "") }));
    state.activeAssignments = asList(data.activeAssignments);
    state.metrics = asObject(data.metrics);
    state.catalog = asObject(data.catalog || state.catalog || { projects:[], lots:[], regions:[], divisions:[] });
    state.pendingCount = Number(data.pendingCount || 0);
    if (profile) {
      if (!state.selectedSchoolId || !state.schools.some(s => String(s.id) === String(state.selectedSchoolId))) {
        state.selectedSchoolId = state.schools.length ? String(state.schools[0].id) : "";
      }
      document.getElementById("login-screen").style.display = "none";
      document.getElementById("main-app").classList.add("active");
       document.getElementById("projectdoc-data-refresh-overlay")?.remove(); // Never block workspace for a refresh.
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
      if (running) return; // WorkManager continues uploads in the background.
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
  window.filterSearchRows = function(input, targetId, stateKey) {
    if (stateKey) state[stateKey] = input.value;
    const q = String(input.value || '').trim().toLowerCase();
    const target = document.getElementById(targetId);
    if (!target) return;
    Array.from(target.children).forEach(row => { row.style.display = !q || row.textContent.toLowerCase().includes(q) ? '' : 'none'; });
  };
  window.switchTab = function (tab) {
    const allowed = state.role === "admin" ? ["overview","assign","accounts","files"] : ["overview","schools","work"];
    if (!allowed.includes(tab) || state.tab === tab) return;
    state.tab = tab;
    // Use the guarded workspace renderer. Do not refresh Supabase on every tab
    // tap: an asynchronous snapshot can replace the nav during the next touch.
    render();
    if (state.role === "admin" && tab === "assign" && !state.catalog.projects.length) {
      Native.loadCatalog("project_name", "", "", "");
    }
  };
  // One delegated click handler owns bottom-tab navigation. The buttons have no
  // inline onclick, avoiding duplicate dispatch and keeping replaced nav nodes safe.
  document.addEventListener("click", function(event) {
    const target = event.target;
    const button = target && target.closest ? target.closest("#bottom-nav [data-nav-tab]") : null;
    if (!button || button.disabled) return;
    event.preventDefault();
    event.stopImmediatePropagation();
    window.switchTab(button.getAttribute("data-nav-tab"));
  }, true);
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
            oninput="filterSearchRows(this, 'assign-school-results', 'assignSchoolSearch')" />
          <div id="assign-school-results" class="list-stack" style="max-height:190px;overflow-y:auto;">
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
          oninput="filterSearchRows(this, 'assign-account-results', 'assignAccountSearch')" />
        <div id="assign-account-results" class="list-stack">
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
          oninput="filterSearchRows(this, 'account-search-results', 'accountSearch')" />
        <div id="account-search-results" class="list-stack">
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
          oninput="filterSearchRows(this, 'admin-file-search-results', 'fileSearch')" />
        <div id="admin-file-search-results" class="list-stack">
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

  function inAppPreviewUrl(raw) {
    const url = String(raw || "");
    if (!url) return "";
    const fileId = url.match(/drive\.google\.com\/file\/d\/([^/?#]+)/i)?.[1] ||
      url.match(/[?&]id=([^&#]+)/i)?.[1];
    return fileId ? "https://drive.google.com/file/d/" + encodeURIComponent(fileId) + "/preview" : url;
  }
  window.showInAppFilePreview = function(encodedUrl, encodedName) {
    const fileName = decodeURIComponent(encodedName || "Evidence");
    const url = inAppPreviewUrl(decodeURIComponent(encodedUrl || ""));
    if (!url) { showToast("Preview is not available for this file."); return; }
    openModal(`
      <div class="box-header" style="margin-bottom:8px;">
        <div class="item-title" style="min-width:0;overflow-wrap:anywhere;">${esc(fileName || "File Preview")}</div>
        <button class="btn btn-tonal btn-sm" onclick="closeModal()">Close</button>
      </div>
      <iframe title="Project DOC File Preview" src="${esc(url)}" style="display:block;width:100%;height:68vh;min-height:360px;border:1px solid var(--border-hairline);border-radius:10px;background:#fff;" allow="autoplay"></iframe>`);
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
            <div class="list-item-row"><div class="item-title">${esc(f.fileName)}</div><span class="badge badge-blue">${f.mimeType==="application/pdf"?"PDF":"Image"}</span></div>
            <div class="item-sub">${esc(f.category)} • ${esc(f.uploader)}</div>
            ${f.driveUrl ? `<iframe title="Preview ${esc(f.fileName)}" loading="lazy" src="${esc(inAppPreviewUrl(f.driveUrl))}" style="display:block;width:100%;height:116px;margin-top:8px;border:1px solid var(--border-hairline);border-radius:8px;background:#fff;pointer-events:none;"></iframe>` : '<div class="item-sub" style="margin-top:8px;">Preview unavailable — no Drive link was returned.</div>'}
            <div class="filter-row" style="margin-top:7px;">
              <button class="btn btn-primary btn-sm" ${!f.driveUrl?'disabled':''} onclick="showInAppFilePreview('${encodeURIComponent(f.driveUrl||"")}','${encodeURIComponent(f.fileName||"Evidence")}')">View In App</button>
              <button class="btn btn-tonal btn-sm" onclick="NativeProjectDocReview('${esc(f.id)}','Approved')">Approve</button>
              <button class="btn btn-danger btn-sm" onclick="NativeProjectDocReview('${esc(f.id)}','Needs Revision')">Needs Revision</button>
            </div>
          </div>`).join("") : '<div class="item-sub">No Drive files uploaded yet.</div>'}
      </div>
      <button class="btn btn-tonal" onclick="closeModal()">Close</button>`);
  };

  window.connectProjectDocDrive = function () { Native.connectDrive(); };
  window.NativeProjectDocReview = function (id,status) { Native.reviewFile(id,status); closeModal(); };
  window.NativeProjectDocOpenFile = function (encoded) { window.showInAppFilePreview(encoded, "Evidence Preview"); };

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
          <button class="btn btn-primary btn-sm" style="width:auto;" ${!state.isOnline||totalQ===0||syncRequested?'disabled':''} onclick="syncNow()">Sync Now</button>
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
