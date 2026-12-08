import { initializeApp } from "firebase/app";
import {
  getAuth,
  onAuthStateChanged,
  signInWithEmailAndPassword,
  signOut,
} from "firebase/auth";
import {
  arrayRemove,
  arrayUnion,
  collection,
  collectionGroup,
  doc,
  getDoc,
  getDocs,
  getFirestore,
  query,
  serverTimestamp,
  setDoc,
  updateDoc,
  where,
  writeBatch,
} from "firebase/firestore";
import { getFunctions, httpsCallable } from "firebase/functions";
import "./style.css";

const root = document.querySelector("#app");
const configStorageKey = "borac-admin-firebase-config";
const state = {
  config: readConfig(),
  auth: null,
  db: null,
  functions: null,
  started: false,
  user: null,
  profile: null,
  users: [],
  userGroupNames: null,
  userGroupNamesError: "",
  groups: [],
  selectedGroupId: null,
  page: "groups",
  month: new Date().toISOString().slice(0, 7),
  people: [],
  payments: new Map(),
  modal: null,
  notice: "",
  busy: false,
};

function readConfig() {
  try {
    return JSON.parse(localStorage.getItem(configStorageKey) || "null");
  } catch {
    return null;
  }
}

function parseFirebaseConfig(text) {
  try {
    return JSON.parse(text);
  } catch {
    const objectText = text.match(/\{[\s\S]*\}/)?.[0];
    if (!objectText) throw new Error("Nije pronađen Firebase config objekat.");
    const jsonText = objectText
      .replace(/([{,]\s*)([A-Za-z_$][\w$]*)\s*:/g, '$1"$2":')
      .replace(/'([^'\\]*(?:\\.[^'\\]*)*)'/g, (_, value) => JSON.stringify(value.replace(/\\'/g, "'")))
      .replace(/,\s*}/g, "}");
    return JSON.parse(jsonText);
  }
}

function escapeHtml(value = "") {
  return String(value).replace(/[&<>"']/g, (character) => ({
    "&": "&amp;",
    "<": "&lt;",
    ">": "&gt;",
    '"': "&quot;",
    "'": "&#39;",
  })[character]);
}

function money(value) {
  return `${Number(value || 0).toFixed(2)} KM`;
}

function prettyDate(timestamp) {
  if (!timestamp?.toDate) return "—";
  return new Intl.DateTimeFormat("bs-BA").format(timestamp.toDate());
}

function renderSetup(error = "") {
  root.innerHTML = `
    <main class="auth-page">
      <section class="auth-card">
        <div class="brand-mark">B</div>
        <p class="eyebrow">BORAC · ADMINISTRACIJA</p>
        <h1>Poveži Firebase projekat</h1>
        <p class="muted">U Firebase konzoli dodaj Web aplikaciju, kopiraj njen Firebase config iz isječka koda ili JSON-a i zalijepi ga ispod. Konfiguracija se čuva samo u ovom pregledniku.</p>
        <form id="config-form" class="stack">
          <label for="firebase-config">Firebase Web config JSON</label>
          <textarea id="firebase-config" rows="9" spellcheck="false" placeholder='{"apiKey":"...","authDomain":"...","projectId":"...","appId":"..."}'></textarea>
          ${error ? `<p class="error">${escapeHtml(error)}</p>` : ""}
          <button class="primary" type="submit">Poveži projekat</button>
        </form>
        <p class="tiny">Konfiguracija aplikacije nije administratorska tajna. Nikada ne unosite service-account JSON.</p>
      </section>
    </main>`;
}

function renderLogin(error = "") {
  root.innerHTML = `
    <main class="auth-page">
      <section class="auth-card">
        <div class="brand-mark">B</div>
        <p class="eyebrow">BORAC · ADMINISTRACIJA</p>
        <h1>Prijava administratora</h1>
        <p class="muted">Prijavi se nalogom koji ima ulogu administratora u Firestore-u.</p>
        <form id="login-form" class="stack">
          <label for="email">E-mail</label>
          <input id="email" name="email" type="email" autocomplete="username" required />
          <label for="password">Lozinka</label>
          <input id="password" name="password" type="password" autocomplete="current-password" required />
          ${error ? `<p class="error">${escapeHtml(error)}</p>` : ""}
          <button class="primary" type="submit">Prijavi se</button>
        </form>
        <button class="text-button" data-action="reset-config" type="button">Promijeni Firebase projekat</button>
      </section>
    </main>`;
}

function currentGroup() {
  return state.groups.find((group) => group.id === state.selectedGroupId) || null;
}

function render() {
  if (!state.config) {
    renderSetup();
    return;
  }
  if (!state.started || !state.user || !state.profile) {
    if (!state.started || state.busy) {
      root.innerHTML = `<main class="auth-page"><div class="loading"><span class="spinner"></span><p>Povezivanje...</p></div></main>`;
      return;
    }
    renderLogin(state.notice);
    return;
  }
  renderDashboard();
}

function renderDashboard() {
  const group = currentGroup();
  const selectedIds = new Set(group?.coachIds || []);
  const coachNames = state.users
    .filter((user) => selectedIds.has(user.id))
    .map((user) => user.name);
  const paidCount = state.people.filter((person) => state.payments.has(person.id)).length;
  const collected = [...state.payments.values()].reduce((total, payment) => total + Number(payment.amount || 0), 0);

  root.innerHTML = `
    <div class="app-shell">
      <aside class="sidebar">
        <a class="brand" href="#" data-action="go-groups"><span class="brand-mark small">B</span><span>Borac<span class="brand-sub">Uplate</span></span></a>
        <nav class="main-nav">
          <button class="${state.page === "groups" ? "active" : ""}" data-action="go-groups"><span>▦</span> Grupe</button>
          <button class="${state.page === "users" ? "active" : ""}" data-action="go-users"><span>♙</span> Korisnici</button>
        </nav>
        <div class="sidebar-heading"><span>GRUPE</span><button class="icon-button" title="Nova grupa" data-action="new-group">+</button></div>
        <div class="group-nav">
          ${state.groups.map((item) => `
            <button class="group-link ${item.id === state.selectedGroupId && state.page === "groups" ? "selected" : ""}" data-action="select-group" data-id="${escapeHtml(item.id)}">
              <span class="group-dot"></span><span class="group-name">${escapeHtml(item.name)}</span><span class="count">${item.coachIds.length}</span>
            </button>`).join("") || `<p class="empty-note">Još nema grupa.</p>`}
        </div>
        <div class="sidebar-footer">
          <div class="avatar">${escapeHtml((state.profile.name || "A").slice(0, 1).toUpperCase())}</div>
          <div class="user-summary"><strong>${escapeHtml(state.profile.name || "Administrator")}</strong><span>Administrator</span></div>
          <button class="icon-button" title="Odjava" data-action="logout">↗</button>
        </div>
      </aside>

      <main class="main-area">
        <header class="topbar">
          <div><p class="eyebrow">EVIDENCIJA UPLATA</p><h1>${state.page === "users" ? "Korisnici i prava" : escapeHtml(group?.name || "Izaberite grupu")}</h1></div>
          <div class="topbar-actions">
            ${state.page === "groups" && group ? `<label class="month-picker"><span>MJESEC</span><input type="month" id="month-picker" value="${escapeHtml(state.month)}" /></label>` : ""}
            <span class="email-chip">${escapeHtml(state.user.email || "")}</span>
          </div>
        </header>
        ${state.notice ? `<div class="notice">${escapeHtml(state.notice)}<button class="icon-button" data-action="clear-notice">×</button></div>` : ""}
        ${state.busy ? `<div class="busy-line"></div>` : ""}
        ${state.page === "users" ? renderUsersPage() : renderGroupPage(group, coachNames, paidCount, collected)}
      </main>
      ${renderModal()}
    </div>`;
}

function renderGroupPage(group, coachNames, paidCount, collected) {
  if (!group) {
    return `<section class="welcome-card"><div class="welcome-icon">▦</div><h2>Počnite od grupe</h2><p>Izaberite grupu u meniju ili napravite novu i dodijelite joj trenere.</p><button class="primary" data-action="new-group">Kreiraj grupu</button></section>`;
  }

  const unpaid = state.people.length - paidCount;
  return `
    <section class="content">
      <div class="group-toolbar">
        <div><p class="muted small-text">Treneri</p><div class="coach-chips">${coachNames.map((name) => `<span class="chip">${escapeHtml(name)}</span>`).join("") || `<span class="chip warning">Nisu dodijeljeni</span>`}</div></div>
        <div class="toolbar-buttons">
          <button class="secondary" data-action="edit-group" data-id="${escapeHtml(group.id)}">Uredi grupu</button>
          <button class="danger-outline" data-action="delete-group" data-id="${escapeHtml(group.id)}">Obriši</button>
        </div>
      </div>
      <div class="stats-grid">
        <article class="stat-card"><span>Djeca u grupi</span><strong>${state.people.length}</strong><small>Aktivnih članova</small></article>
        <article class="stat-card"><span>Evidentirane uplate</span><strong>${paidCount}</strong><small>Za ${escapeHtml(state.month)}</small></article>
        <article class="stat-card"><span>Bez evidentirane uplate</span><strong>${unpaid}</strong><small>Za izabrani mjesec</small></article>
        <article class="stat-card"><span>Ukupno naplaćeno</span><strong>${money(collected)}</strong><small>Za izabrani mjesec</small></article>
      </div>
      <section class="panel">
        <div class="panel-heading">
          <div><h2>Djeca i mjesečne uplate</h2><p class="muted">Pregled za ${escapeHtml(state.month)}. Uređivanje cijene ne mijenja ranije evidentirane uplate.</p></div>
          <div class="toolbar-buttons">
            <button class="secondary" data-action="export-csv">Izvezi CSV</button>
            <button class="primary" data-action="new-person">Dodaj dijete</button>
          </div>
        </div>
        <div class="table-wrap">
          <table>
            <thead><tr><th>Ime i prezime</th><th>Mjesečni iznos</th><th>Stanje</th><th>Uplaćeno</th><th>Datum</th><th></th></tr></thead>
            <tbody>
              ${state.people.map((person) => {
                const payment = state.payments.get(person.id);
                const status = !payment ? "Nije evidentirano" : Number(payment.amount) < Number(person.monthlyAmount) ? "Djelimično" : "Uplaćeno";
                const statusClass = !payment ? "unpaid" : Number(payment.amount) < Number(person.monthlyAmount) ? "partial" : "paid";
                return `<tr>
                  <td><strong>${escapeHtml(person.name)}</strong></td>
                  <td>${money(person.monthlyAmount)}</td>
                  <td><span class="status ${statusClass}">${status}</span></td>
                  <td>${payment ? money(payment.amount) : "—"}</td>
                  <td>${payment ? prettyDate(payment.paidAt) : "—"}</td>
                  <td class="row-actions">
                    <button class="text-button" data-action="edit-person" data-id="${escapeHtml(person.id)}">Uredi</button>
                    <button class="text-button" data-action="edit-payment" data-id="${escapeHtml(person.id)}">${payment ? "Izmijeni uplatu" : "Evidentiraj"}</button>
                    <button class="text-button danger-text" data-action="delete-person" data-id="${escapeHtml(person.id)}">Obriši</button>
                  </td>
                </tr>`;
              }).join("") || `<tr><td class="empty-cell" colspan="6">Nema djece u ovoj grupi. Dodajte prvog člana.</td></tr>`}
            </tbody>
          </table>
        </div>
      </section>
    </section>`;
}

function renderUsersPage() {
  return `
    <section class="content">
      <div class="panel">
        <div class="panel-heading">
          <div><h2>Korisnički nalozi</h2><p class="muted">Dodijelite korisnicima grupe i odredite da li su treneri, imaju samo pregled ili mogu praviti izvještaje.</p></div>
          <button class="primary" data-action="new-user">Kreiraj korisnika</button>
        </div>
        <div class="user-list">
          ${state.users.filter((user) => user.role !== "admin").map((user) => {
            const groupNames = state.userGroupNames?.get(user.id);
            const groupLabel = groupNames
              ? (groupNames.length ? `Grupe: ${escapeHtml(groupNames.join(", "))}` : "Nema dodijeljene grupe")
              : (state.userGroupNamesError ? "Dodijeljene grupe nisu učitane" : "Učitavanje dodijeljenih grupa...");
            return `<article class="user-row">
              <div class="avatar">${escapeHtml((user.name || "U").slice(0, 1).toUpperCase())}</div>
              <div class="user-row-main"><strong>${escapeHtml(user.name)}</strong><span>${escapeHtml(user.email)}</span><small class="user-assigned-groups">${groupLabel}</small></div>
              <button class="secondary" data-action="edit-access" data-id="${escapeHtml(user.id)}">Uredi grupe i prava</button>
            </article>`;
          }).join("") || `<p class="empty-cell">Još nema korisničkih naloga.</p>`}
        </div>
      </div>
    </section>`;
}

function renderModal() {
  if (!state.modal) return "";
  const modal = state.modal;
  if (modal.type === "group") {
    const group = state.groups.find((item) => item.id === modal.id);
    return `<div class="overlay"><section class="modal-card" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">${group ? "POSTAVKE GRUPE" : "NOVA GRUPA"}</p><h2>${group ? "Uredi grupu" : "Kreiraj grupu"}</h2></div><button class="icon-button" data-action="close-modal">×</button></div>
      <form data-form="group" class="stack">
        <label for="group-name">Naziv grupe</label><input id="group-name" name="name" required value="${escapeHtml(group?.name || "")}" />
        <fieldset><legend>Treneri <span class="required">· najmanje jedan</span></legend>
          <div class="check-list">${state.users.filter((user) => user.role !== "admin").map((user) => `
            <label class="check-row"><input type="checkbox" name="coachIds" value="${escapeHtml(user.id)}" ${group?.coachIds.includes(user.id) ? "checked" : ""} /><span><strong>${escapeHtml(user.name)}</strong><small>${escapeHtml(user.email)}</small></span></label>
          `).join("") || `<p class="muted">Prvo napravite korisnički nalog za trenera.</p>`}</div>
        </fieldset>
        <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit" ${state.busy ? "disabled" : ""}>Sačuvaj</button></div>
      </form>
    </section></div>`;
  }
  if (modal.type === "person") {
    const person = state.people.find((item) => item.id === modal.id);
    return `<div class="overlay"><section class="modal-card" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">${person ? "UREĐIVANJE ČLANA" : "NOVI ČLAN"}</p><h2>${person ? "Uredi dijete" : "Dodaj dijete"}</h2></div><button class="icon-button" data-action="close-modal">×</button></div>
      <form data-form="person" class="stack"><label>Ime i prezime</label><input name="name" required value="${escapeHtml(person?.name || "")}" />
      <label>Mjesečna cijena (KM)</label><input name="amount" type="number" min="0" step="0.01" required value="${person ? Number(person.monthlyAmount) : ""}" />
      <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit">Sačuvaj</button></div></form>
    </section></div>`;
  }
  if (modal.type === "payment") {
    const person = state.people.find((item) => item.id === modal.id);
    const payment = state.payments.get(modal.id);
    return `<div class="overlay"><section class="modal-card" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">UPLATA · ${escapeHtml(state.month)}</p><h2>${escapeHtml(person?.name || "")}</h2></div><button class="icon-button" data-action="close-modal">×</button></div>
      <form data-form="payment" class="stack"><label>Iznos (KM)</label><input name="amount" type="number" min="0.01" step="0.01" required value="${payment ? Number(payment.amount) : Number(person?.monthlyAmount || 0)}" />
      <label>Napomena</label><input name="note" value="${escapeHtml(payment?.note || "")}" />
      <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit">Sačuvaj uplatu</button></div></form>
    </section></div>`;
  }
  if (modal.type === "user") {
    return `<div class="overlay"><section class="modal-card" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">NOVI NALOG</p><h2>Kreiraj korisnika</h2></div><button class="icon-button" data-action="close-modal">×</button></div>
      <form data-form="user" class="stack"><label>Ime i prezime</label><input name="name" required />
      <label>E-mail</label><input name="email" type="email" required />
      <label>Početna lozinka (najmanje 6 znakova)</label><input name="password" type="password" minlength="6" required />
      <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit">Kreiraj</button></div></form>
    </section></div>`;
  }
  if (modal.type === "access") {
    const user = state.users.find((item) => item.id === modal.id);
    return `<div class="overlay"><section class="modal-card wide-modal" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">PRAVA PRISTUPA</p><h2>${escapeHtml(user?.name || "")}</h2><p class="muted">${escapeHtml(user?.email || "")}</p></div><button class="icon-button" data-action="close-modal">×</button></div>
      ${modal.loading ? `<div class="loading"><span class="spinner"></span></div>` : `
        <form data-form="access" class="stack">
          <div class="access-list">${state.groups.map((group) => {
            const assignment = modal.assignments.get(group.id);
            return `<div class="access-row"><div><strong>${escapeHtml(group.name)}</strong><small>${group.coachIds.length} trenera</small></div>
              <select name="access-${escapeHtml(group.id)}">
                <option value="none" ${!assignment ? "selected" : ""}>Bez pristupa</option>
                <option value="view" ${assignment && !assignment.canRecord ? "selected" : ""}>Samo pregled</option>
                <option value="coach" ${assignment?.canRecord ? "selected" : ""}>Trener · unos uplata</option>
              </select>
              <label class="inline-check"><input type="checkbox" name="report-${escapeHtml(group.id)}" ${assignment?.canReport ? "checked" : ""} ${assignment ? "" : "disabled"} /> PDF izvještaj</label>
            </div>`;
          }).join("") || `<p class="muted">Kreirajte grupu prije dodjele prava.</p>`}</div>
          <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit">Sačuvaj prava</button></div>
        </form>`}
    </section></div>`;
  }
  return "";
}

async function loadAdminData() {
  state.userGroupNames = null;
  state.userGroupNamesError = "";
  const [groupsSnapshot, usersSnapshot] = await Promise.all([
    getDocs(collection(state.db, "groups")),
    getDocs(collection(state.db, "users")),
  ]);
  state.groups = groupsSnapshot.docs.map((snapshot) => ({
    id: snapshot.id,
    name: snapshot.get("name") || "",
    coachIds: Array.isArray(snapshot.get("coachIds")) ? snapshot.get("coachIds") : [],
  })).sort((a, b) => a.name.localeCompare(b.name));
  state.users = usersSnapshot.docs.map((snapshot) => ({
    id: snapshot.id,
    name: snapshot.get("name") || "",
    email: snapshot.get("email") || "",
    role: snapshot.get("role") || "member",
  })).sort((a, b) => a.name.localeCompare(b.name));
  if (!state.groups.some((group) => group.id === state.selectedGroupId)) {
    state.selectedGroupId = state.groups[0]?.id || null;
  }
  if (state.page === "users") await loadUserGroupNames();
  if (state.selectedGroupId) await loadGroupData();
}

async function loadUserGroupNames() {
  state.userGroupNamesError = "";
  const groupNamesById = new Map(state.groups.map((group) => [group.id, group.name]));
  try {
    const userAssignments = await Promise.all(state.users
      .filter((user) => user.role !== "admin")
      .map(async (user) => {
        const snapshot = await getDocs(collection(state.db, "users", user.id, "assignments"));
        const groupNames = snapshot.docs
          .map((assignment) => groupNamesById.get(assignment.id) || assignment.get("groupName") || "")
          .filter(Boolean)
          .sort((a, b) => a.localeCompare(b));
        return [user.id, groupNames];
      }));
    state.userGroupNames = new Map(userAssignments);
  } catch (error) {
    state.userGroupNamesError = error.message || "Dodijeljene grupe se ne mogu učitati.";
    throw error;
  }
}

async function loadGroupData() {
  const groupId = state.selectedGroupId;
  if (!groupId) {
    state.people = [];
    state.payments = new Map();
    return;
  }
  const peopleRef = collection(state.db, "groups", groupId, "people");
  const paymentsRef = collection(state.db, "groups", groupId, "monthlyPayments", state.month, "payments");
  const [peopleSnapshot, paymentsSnapshot] = await Promise.all([getDocs(peopleRef), getDocs(paymentsRef)]);
  state.people = peopleSnapshot.docs
    .map((snapshot) => ({ id: snapshot.id, ...snapshot.data() }))
    .filter((person) => person.active !== false)
    .sort((a, b) => a.name.localeCompare(b.name));
  state.payments = new Map(paymentsSnapshot.docs.map((snapshot) => [snapshot.id, snapshot.data()]));
}

function startFirebase(config) {
  try {
    const app = initializeApp(config);
    state.auth = getAuth(app);
    state.db = getFirestore(app);
    state.functions = getFunctions(app, "europe-west1");
    state.started = true;
    render();
    onAuthStateChanged(state.auth, async (user) => {
      state.user = user;
      state.profile = null;
      if (!user) {
        state.busy = false;
        state.page = "groups";
        render();
        return;
      }
      state.notice = "";
      state.busy = true;
      render();
      try {
        const profileSnapshot = await getDoc(doc(state.db, "users", user.uid));
        if (!profileSnapshot.exists() || profileSnapshot.get("role") !== "admin") {
          await signOut(state.auth);
          state.notice = "Ovaj nalog nema administratorska prava.";
          return;
        }
        state.profile = {
          name: profileSnapshot.get("name") || user.displayName || user.email || "Administrator",
        };
        await loadAdminData();
      } catch (error) {
        state.notice = error.message || "Administratorski podaci se ne mogu učitati.";
      } finally {
        state.busy = false;
        render();
      }
    });
  } catch (error) {
    state.started = false;
    renderSetup(error.message || "Firebase konfiguracija nije ispravna.");
  }
}

function assignmentRef(userId, groupId) {
  return doc(state.db, "users", userId, "assignments", groupId);
}

function groupRef(groupId) {
  return doc(state.db, "groups", groupId);
}

async function saveGroup(form) {
  const name = form.get("name").trim();
  const coachIds = form.getAll("coachIds").map(String);
  if (!name || coachIds.length === 0) throw new Error("Unesite naziv i izaberite najmanje jednog trenera.");
  const existing = state.groups.find((group) => group.id === state.modal.id);
  const batch = writeBatch(state.db);

  if (!existing) {
    const newGroupRef = doc(collection(state.db, "groups"));
    batch.set(newGroupRef, { name, coachIds, createdAt: serverTimestamp() });
    coachIds.forEach((userId) => batch.set(assignmentRef(userId, newGroupRef.id), {
      groupName: name,
      canRecord: true,
      canReport: false,
    }));
    await batch.commit();
    state.selectedGroupId = newGroupRef.id;
  } else {
    const userIds = [...new Set([...state.users.map((user) => user.id), ...existing.coachIds, ...coachIds])];
    const snapshots = await Promise.all(userIds.map((userId) => getDoc(assignmentRef(userId, existing.id))));
    batch.update(groupRef(existing.id), { name, coachIds });
    userIds.forEach((userId, index) => {
      const current = snapshots[index];
      const canReport = current.get("canReport") === true;
      if (coachIds.includes(userId)) {
        batch.set(assignmentRef(userId, existing.id), { groupName: name, canRecord: true, canReport });
      } else if (existing.coachIds.includes(userId) && current.exists() && !canReport) {
        batch.delete(assignmentRef(userId, existing.id));
      } else if (current.exists()) {
        batch.set(assignmentRef(userId, existing.id), { groupName: name, canRecord: false, canReport });
      }
    });
    await batch.commit();
  }

  state.modal = null;
  await loadAdminData();
}

async function savePerson(form) {
  const group = currentGroup();
  if (!group) throw new Error("Prvo izaberite grupu.");
  const name = form.get("name").trim();
  const amount = Number(form.get("amount"));
  if (!name || !Number.isFinite(amount) || amount < 0) throw new Error("Unesite ispravno ime i cijenu.");
  const personId = state.modal.id;
  if (personId) {
    await updateDoc(doc(state.db, "groups", group.id, "people", personId), { name, monthlyAmount: amount });
  } else {
    await setDoc(doc(collection(state.db, "groups", group.id, "people")), {
      name, monthlyAmount: amount, active: true,
    });
  }
  state.modal = null;
  await loadGroupData();
}

async function savePayment(form) {
  const group = currentGroup();
  const personId = state.modal.id;
  const amount = Number(form.get("amount"));
  const note = form.get("note").trim();
  if (!group || !Number.isFinite(amount) || amount <= 0) throw new Error("Unesite ispravan iznos uplate.");
  await setDoc(doc(state.db, "groups", group.id, "monthlyPayments", state.month, "payments", personId), {
    month: state.month,
    groupId: group.id,
    personId,
    amount,
    paidAt: serverTimestamp(),
    note,
    updatedBy: state.user.uid,
    updatedAt: serverTimestamp(),
  });
  state.modal = null;
  await loadGroupData();
}

async function saveUser(form) {
  const name = form.get("name").trim();
  const email = form.get("email").trim();
  const password = form.get("password");
  if (!name || !email.includes("@") || password.length < 6) throw new Error("Provjerite ime, e-mail i lozinku.");
  await httpsCallable(state.functions, "createUser")({ name, email, password });
  state.modal = null;
  await loadAdminData();
}

async function loadAssignments(userId) {
  const snapshot = await getDocs(collection(state.db, "users", userId, "assignments"));
  return new Map(snapshot.docs.map((item) => [item.id, {
    canRecord: item.get("canRecord") === true,
    canReport: item.get("canReport") === true,
  }]));
}

async function saveAccess(form) {
  const userId = state.modal.id;
  const assignments = [];
  const changes = [];
  for (const group of state.groups) {
    const access = form.get(`access-${group.id}`) || "none";
    const canReport = access !== "none" && form.get(`report-${group.id}`) === "on";
    if (access !== "none") {
      assignments.push({
        groupId: group.id,
        groupName: group.name,
        canRecord: access === "coach",
        canReport,
      });
    }
    const wasCoach = group.coachIds.includes(userId);
    const becomesCoach = access === "coach";
    if (wasCoach && !becomesCoach && group.coachIds.length <= 1) {
      throw new Error(`Dodijelite drugog trenera grupi „${group.name}“ prije uklanjanja posljednjeg trenera.`);
    }
    if (wasCoach !== becomesCoach) changes.push({ group, becomesCoach });
  }

  const existing = await getDocs(collection(state.db, "users", userId, "assignments"));
  const batch = writeBatch(state.db);
  const assignmentsByGroup = new Map(assignments.map((assignment) => [assignment.groupId, assignment]));
  const existingGroupIds = new Set(existing.docs.map((item) => item.id));
  existing.docs.forEach((item) => {
    const assignment = assignmentsByGroup.get(item.id);
    if (!assignment) {
      batch.delete(item.ref);
      return;
    }
    batch.set(assignmentRef(userId, assignment.groupId), {
      groupName: assignment.groupName,
      canRecord: assignment.canRecord,
      canReport: assignment.canReport,
    });
  });
  assignments.filter((assignment) => !existingGroupIds.has(assignment.groupId)).forEach((assignment) => {
    batch.set(assignmentRef(userId, assignment.groupId), {
      groupName: assignment.groupName,
      canRecord: assignment.canRecord,
      canReport: assignment.canReport,
    });
  });
  changes.forEach(({ group, becomesCoach }) => {
    batch.update(groupRef(group.id), {
      coachIds: becomesCoach ? arrayUnion(userId) : arrayRemove(userId),
    });
  });
  await batch.commit();
  state.modal = null;
  await loadAdminData();
}

async function deletePerson(personId) {
  const group = currentGroup();
  if (!group) return;
  if (!window.confirm("Obrisati dijete i sve njegove evidencije uplata?")) return;
  const personRef = doc(state.db, "groups", group.id, "people", personId);
  const refs = new Map([[personRef.path, personRef]]);
  const legacy = await getDocs(collection(state.db, "groups", group.id, "people", personId, "payments"));
  legacy.docs.forEach((item) => refs.set(item.ref.path, item.ref));
  const payments = await getDocs(query(collectionGroup(state.db, "payments"), where("personId", "==", personId)));
  payments.docs
    .filter((item) => item.ref.path.startsWith(`groups/${group.id}/monthlyPayments/`))
    .forEach((item) => refs.set(item.ref.path, item.ref));
  await deleteRefs([...refs.values()]);
  await loadGroupData();
}

async function deleteGroup(groupId) {
  const group = state.groups.find((item) => item.id === groupId);
  if (!group || !window.confirm(`Obrisati grupu „${group.name}“, djecu i sve evidencije uplata?`)) return;
  const base = doc(state.db, "groups", groupId);
  const refs = new Map([[base.path, base]]);
  const people = await getDocs(collection(state.db, "groups", groupId, "people"));
  people.docs.forEach((person) => refs.set(person.ref.path, person.ref));
  for (const person of people.docs) {
    const legacy = await getDocs(collection(state.db, "groups", groupId, "people", person.id, "payments"));
    legacy.docs.forEach((payment) => refs.set(payment.ref.path, payment.ref));
    const payments = await getDocs(query(collectionGroup(state.db, "payments"), where("personId", "==", person.id)));
    payments.docs
      .filter((payment) => payment.ref.path.startsWith(`groups/${groupId}/monthlyPayments/`))
      .forEach((payment) => refs.set(payment.ref.path, payment.ref));
  }
  const months = await getDocs(collection(state.db, "groups", groupId, "monthlyPayments"));
  for (const month of months.docs) {
    refs.set(month.ref.path, month.ref);
    const payments = await getDocs(collection(state.db, "groups", groupId, "monthlyPayments", month.id, "payments"));
    payments.docs.forEach((payment) => refs.set(payment.ref.path, payment.ref));
  }
  for (const user of state.users) {
    const assignment = assignmentRef(user.id, groupId);
    if ((await getDoc(assignment)).exists()) refs.set(assignment.path, assignment);
  }
  await deleteRefs([...refs.values()]);
  state.selectedGroupId = null;
  await loadAdminData();
}

async function deleteRefs(refs) {
  for (let index = 0; index < refs.length; index += 450) {
    const batch = writeBatch(state.db);
    refs.slice(index, index + 450).forEach((reference) => batch.delete(reference));
    await batch.commit();
  }
}

function exportCsv() {
  const rows = [["Ime i prezime", "Mjesečna cijena (KM)", "Uplaćeno (KM)", "Status"]];
  state.people.forEach((person) => {
    const payment = state.payments.get(person.id);
    rows.push([
      person.name,
      Number(person.monthlyAmount || 0).toFixed(2),
      payment ? Number(payment.amount || 0).toFixed(2) : "0.00",
      payment ? (Number(payment.amount) < Number(person.monthlyAmount) ? "Djelimično" : "Uplaćeno") : "Nije evidentirano",
    ]);
  });
  const csv = rows.map((row) => row.map((cell) => `"${String(cell).replace(/"/g, '""')}"`).join(";")).join("\r\n");
  const blob = new Blob(["\uFEFF", csv], { type: "text/csv;charset=utf-8" });
  const link = document.createElement("a");
  link.href = URL.createObjectURL(blob);
  link.download = `uplate_${currentGroup()?.name.replace(/[^a-z0-9_-]/gi, "_") || "grupa"}_${state.month}.csv`;
  link.click();
  URL.revokeObjectURL(link.href);
}

async function withBusy(action) {
  state.busy = true;
  state.notice = "";
  render();
  try {
    await action();
  } catch (error) {
    state.notice = error.message || "Operacija nije uspjela.";
  } finally {
    state.busy = false;
    render();
  }
}

root.addEventListener("click", async (event) => {
  const button = event.target.closest("[data-action]");
  if (!button) return;
  const id = button.dataset.id;
  switch (button.dataset.action) {
    case "reset-config":
      await signOut(state.auth);
      localStorage.removeItem(configStorageKey);
      location.reload();
      break;
    case "logout":
      state.notice = "";
      await signOut(state.auth);
      break;
    case "go-groups":
      state.page = "groups";
      render();
      break;
    case "go-users":
      state.page = "users";
      if (state.userGroupNames) render();
      else await withBusy(loadUserGroupNames);
      break;
    case "select-group":
      state.selectedGroupId = id;
      state.page = "groups";
      await withBusy(loadGroupData);
      break;
    case "new-group":
      state.modal = { type: "group" };
      render();
      break;
    case "edit-group":
      state.modal = { type: "group", id };
      render();
      break;
    case "delete-group":
      await withBusy(() => deleteGroup(id));
      break;
    case "new-person":
      state.modal = { type: "person" };
      render();
      break;
    case "edit-person":
      state.modal = { type: "person", id };
      render();
      break;
    case "delete-person":
      await withBusy(() => deletePerson(id));
      break;
    case "edit-payment":
      state.modal = { type: "payment", id };
      render();
      break;
    case "new-user":
      state.modal = { type: "user" };
      render();
      break;
    case "edit-access":
      state.modal = { type: "access", id, loading: true, assignments: new Map() };
      render();
      try {
        state.modal.assignments = await loadAssignments(id);
        state.modal.loading = false;
      } catch (error) {
        state.modal = null;
        state.notice = error.message || "Prava korisnika se ne mogu učitati.";
      }
      render();
      break;
    case "export-csv":
      exportCsv();
      break;
    case "close-modal":
      state.modal = null;
      render();
      break;
    case "clear-notice":
      state.notice = "";
      render();
      break;
  }
});

root.addEventListener("change", async (event) => {
  if (event.target.id === "month-picker") {
    state.month = event.target.value;
    await withBusy(loadGroupData);
  }
  if (event.target.matches(".access-row select")) {
    const report = event.target.closest(".access-row").querySelector('input[type="checkbox"]');
    report.disabled = event.target.value === "none";
    if (report.disabled) report.checked = false;
  }
});

root.addEventListener("submit", async (event) => {
  const form = event.target;
  event.preventDefault();
  if (form.id === "config-form") {
    try {
      const config = parseFirebaseConfig(form.querySelector("textarea").value);
      const required = ["apiKey", "authDomain", "projectId", "appId"];
      if (required.some((key) => typeof config[key] !== "string" || !config[key])) {
        throw new Error("Firebase config mora sadržavati apiKey, authDomain, projectId i appId.");
      }
      localStorage.setItem(configStorageKey, JSON.stringify(config));
      state.config = config;
      startFirebase(config);
    } catch (error) {
      renderSetup(error.message || "Config JSON nije ispravan.");
    }
    return;
  }
  if (form.id === "login-form") {
    const data = new FormData(form);
    await withBusy(async () => signInWithEmailAndPassword(state.auth, data.get("email"), data.get("password")));
    return;
  }
  const data = new FormData(form);
  const operation = form.dataset.form;
  await withBusy(async () => {
    if (operation === "group") await saveGroup(data);
    if (operation === "person") await savePerson(data);
    if (operation === "payment") await savePayment(data);
    if (operation === "user") await saveUser(data);
    if (operation === "access") await saveAccess(data);
  });
});

if (state.config) startFirebase(state.config);
else renderSetup();
