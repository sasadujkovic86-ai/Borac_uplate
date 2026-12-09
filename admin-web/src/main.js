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
  deleteDoc,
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
import {
  accountAmount,
  confirmCashHandover as confirmHandoverTransaction,
  deleteCashPayment,
  recordCashDisbursement as recordDisbursementTransaction,
  recordCashPayment,
  rejectCashHandover as rejectHandoverTransaction,
  resetCashAccountToZero,
  resolveCashDiscrepancy as resolveDiscrepancyTransaction,
  settleCashDiscrepancy,
  setCashOpeningBalance as setOpeningBalanceTransaction,
} from "./cash-ledger.js";
import "./style.css";

const root = document.querySelector("#app");
const configStorageKey = "borac-admin-firebase-config";
const state = {
  config: readConfig(),
  auth: null,
  db: null,
  started: false,
  user: null,
  profile: null,
  users: [],
  userGroupNames: null,
  userGroupNamesError: "",
  groups: [],
  cashAccounts: [],
  cashHandovers: [],
  cashDiscrepancies: [],
  cashHistoryHandovers: [],
  cashHistoryDiscrepancies: [],
  cashHistoryDisbursements: [],
  cashHistoryLoaded: false,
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
        <h1>Prijava</h1>
        <p class="muted">Prijavi se administratorskim ili blagajničkim nalogom.</p>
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
  const isAdmin = state.profile.role === "admin";
  const isCashier = state.profile.role === "cashier";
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
          ${isAdmin ? `<button class="${state.page === "users" ? "active" : ""}" data-action="go-users"><span>♙</span> Korisnici</button>` : ""}
          ${(isAdmin || isCashier) ? `<button class="${state.page === "cash" ? "active" : ""}" data-action="go-cash"><span>₥</span> Blagajna</button>` : ""}
        </nav>
        <div class="sidebar-heading"><span>GRUPE</span>${isAdmin ? `<button class="icon-button" title="Nova grupa" data-action="new-group">+</button>` : ""}</div>
        <div class="group-nav">
          ${state.groups.map((item) => `
            <button class="group-link ${item.id === state.selectedGroupId && state.page === "groups" ? "selected" : ""}" data-action="select-group" data-id="${escapeHtml(item.id)}">
              <span class="group-dot"></span><span class="group-name">${escapeHtml(item.name)}</span><span class="count">${item.coachIds.length}</span>
            </button>`).join("") || `<p class="empty-note">Još nema grupa.</p>`}
        </div>
        <div class="sidebar-footer">
          <div class="avatar">${escapeHtml((state.profile.name || "A").slice(0, 1).toUpperCase())}</div>
          <div class="user-summary"><strong>${escapeHtml(state.profile.name || "Korisnik")}</strong><span>${isAdmin ? "Administrator" : isCashier ? "Blagajna" : "Korisnik"}</span></div>
          <button class="icon-button" title="Odjava" data-action="logout">↗</button>
        </div>
      </aside>

      <main class="main-area">
        <header class="topbar">
          <div><p class="eyebrow">EVIDENCIJA UPLATA</p><h1>${state.page === "users" ? "Korisnici i prava" : state.page === "cash" ? "Blagajna" : escapeHtml(group?.name || "Izaberite grupu")}</h1></div>
          <div class="topbar-actions">
            ${state.page === "groups" && group ? `<label class="month-picker"><span>MJESEC</span><input type="month" id="month-picker" value="${escapeHtml(state.month)}" /></label>` : ""}
            <span class="email-chip">${escapeHtml(state.user.email || "")}</span>
          </div>
        </header>
        ${state.notice ? `<div class="notice">${escapeHtml(state.notice)}<button class="icon-button" data-action="clear-notice">×</button></div>` : ""}
        ${state.busy ? `<div class="busy-line"></div>` : ""}
        ${state.page === "users" ? renderUsersPage() : state.page === "cash" ? renderCashPage() : renderGroupPage(group, coachNames, paidCount, collected)}
      </main>
      ${renderModal()}
    </div>`;
}

function renderGroupPage(group, coachNames, paidCount, collected) {
  if (!group) {
    const isAdmin = state.profile.role === "admin";
    return `<section class="welcome-card"><div class="welcome-icon">▦</div><h2>${isAdmin ? "Počnite od grupe" : "Izaberite grupu"}</h2><p>${isAdmin ? "Izaberite grupu u meniju ili napravite novu i dodijelite joj trenere." : "Izaberite grupu za pregled uplata."}</p>${isAdmin ? `<button class="primary" data-action="new-group">Kreiraj grupu</button>` : ""}</section>`;
  }

  const isAdmin = state.profile.role === "admin";
  const unpaid = state.people.filter((person) =>
    Number(person.monthlyAmount) > 0 && !state.payments.has(person.id)
  ).length;
  return `
    <section class="content">
      <div class="group-toolbar">
        ${isAdmin ? `<div><p class="muted small-text">Treneri</p><div class="coach-chips">${coachNames.map((name) => `<span class="chip">${escapeHtml(name)}</span>`).join("") || `<span class="chip warning">Nisu dodijeljeni</span>`}</div></div>` : `<p class="muted small-text">Pregled mjesečnih uplata</p>`}
        ${isAdmin ? `<div class="toolbar-buttons">
          <button class="secondary" data-action="edit-group" data-id="${escapeHtml(group.id)}">Uredi grupu</button>
          <button class="danger-outline" data-action="delete-group" data-id="${escapeHtml(group.id)}">Obriši</button>
        </div>` : ""}
      </div>
      <div class="stats-grid">
        <article class="stat-card"><span>Djeca u grupi</span><strong>${state.people.length}</strong><small>Aktivnih članova</small></article>
        <article class="stat-card"><span>Evidentirane uplate</span><strong>${paidCount}</strong><small>Za ${escapeHtml(state.month)}</small></article>
        <article class="stat-card"><span>Bez evidentirane uplate</span><strong>${unpaid}</strong><small>Samo osobe koje plaćaju članarinu</small></article>
        <article class="stat-card"><span>Ukupno naplaćeno</span><strong>${money(collected)}</strong><small>Za izabrani mjesec</small></article>
      </div>
      <section class="panel">
        <div class="panel-heading">
          <div><h2>Djeca i mjesečne uplate</h2><p class="muted">Pregled za ${escapeHtml(state.month)}. Uređivanje cijene ne mijenja ranije evidentirane uplate.</p></div>
          <div class="toolbar-buttons">
            ${isAdmin ? `<button class="secondary" data-action="export-csv">Izvezi CSV</button>
            <button class="primary" data-action="new-person">Dodaj dijete</button>` : ""}
          </div>
        </div>
        <div class="table-wrap">
          <table>
            <thead><tr><th>Ime i prezime</th><th>Mjesečni iznos</th><th>Stanje</th><th>Uplaćeno</th><th>Datum</th><th></th></tr></thead>
            <tbody>
              ${state.people.map((person) => {
                const payment = state.payments.get(person.id);
                const isExempt = Number(person.monthlyAmount) <= 0;
                const status = isExempt && !payment
                  ? "Bez naplate"
                  : !payment ? "Nije evidentirano" : Number(payment.amount) < Number(person.monthlyAmount) ? "Djelimično" : "Uplaćeno";
                const statusClass = isExempt && !payment
                  ? "exempt"
                  : !payment ? "unpaid" : Number(payment.amount) < Number(person.monthlyAmount) ? "partial" : "paid";
                return `<tr>
                  <td><strong>${escapeHtml(person.name)}</strong></td>
                  <td>${money(person.monthlyAmount)}</td>
                  <td><span class="status ${statusClass}">${status}</span></td>
                  <td>${payment ? money(payment.amount) : "—"}</td>
                  <td>${payment ? prettyDate(payment.paidAt) : "—"}</td>
                  <td class="row-actions">
                    ${isAdmin ? `<button class="text-button" data-action="edit-person" data-id="${escapeHtml(person.id)}">Uredi</button>
                    ${!isExempt || payment ? `<button class="text-button" data-action="edit-payment" data-id="${escapeHtml(person.id)}">${payment ? "Izmijeni uplatu" : "Evidentiraj"}</button>` : ""}
                    ${payment ? `<button class="text-button danger-text" data-action="delete-payment" data-id="${escapeHtml(person.id)}">Obriši uplatu</button>` : ""}
                    <button class="text-button danger-text" data-action="delete-person" data-id="${escapeHtml(person.id)}">Obriši</button>` : ""}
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
          <div><h2>Korisnički nalozi</h2><p class="muted">Prvo napravite nalog u Firebase Authentication, pa ovdje unesite njegov UID i dodijelite grupe.</p></div>
          <button class="primary" data-action="new-user">Dodaj Auth nalog</button>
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
              <button class="text-button danger-text" data-action="delete-user-profile" data-id="${escapeHtml(user.id)}">Obriši profil</button>
            </article>`;
          }).join("") || `<p class="empty-cell">Još nema korisničkih naloga.</p>`}
        </div>
      </div>
    </section>`;
}

function cashDisbursementAccounts() {
  if (state.profile.role === "cashier") {
    const account = state.cashAccounts.find((item) => item.id === state.user.uid);
    return account && accountAmount(account, "availableCents") > 0
      ? [{
        id: state.user.uid,
        name: state.profile.name || "Blagajna",
        amount: accountAmount(account, "availableCents"),
      }]
      : [];
  }
  if (state.profile.role !== "admin") return [];
  return state.users.filter((user) => user.role === "cashier").flatMap((user) => {
    const account = state.cashAccounts.find((item) => item.id === user.id);
    const amount = account ? accountAmount(account, "availableCents") : 0;
    return amount > 0 ? [{ id: user.id, name: user.name || user.email || user.id, amount }] : [];
  });
}

function renderCashPage() {
    const ownAccount = state.cashAccounts.find((account) => account.id === state.user.uid);
    const isAdmin = state.profile.role === "admin";
    const isCashier = state.profile.role === "cashier";
    const disbursementAccounts = cashDisbursementAccounts();
    const totalHeld = state.cashAccounts.reduce((sum, account) => sum + accountAmount(account, "availableCents"), 0);
    return `
      <section class="content">
        <div class="stats-grid">
          <article class="stat-card"><span>${isAdmin ? "Gotovina evidentirana kod korisnika" : "Gotovina u blagajni"}</span><strong>${money(isAdmin ? totalHeld : accountAmount(ownAccount, "availableCents"))}</strong><small>Potvrđeni iznos</small></article>
          <article class="stat-card"><span>Predaje na potvrdi</span><strong>${state.cashHandovers.length}</strong><small>Čekaju blagajnu</small></article>
          <article class="stat-card"><span>Otvorene razlike</span><strong>${state.cashDiscrepancies.length}</strong><small>Manjak ili višak za razjašnjenje</small></article>
        </div>
        ${isAdmin ? `<section class="panel">
          <div class="panel-heading"><div><h2>Početno stanje trenera</h2><p class="muted">Prije početka korištenja unesite gotovinu koju svaki trener već fizički drži.</p></div></div>
          <div class="cash-list">
            ${state.users.filter((user) => user.role !== "admin" && user.role !== "cashier" &&
              state.groups.some((group) => group.coachIds.includes(user.id))).map((user) => {
              const account = state.cashAccounts.find((item) => item.id === user.id);
              return `<article class="cash-row">
                <div class="cash-row-main">
                  <strong>${escapeHtml(user.name)}</strong>
                  <span>${account?.openingBalanceSet ? `Početno stanje: ${money(accountAmount(account, "openingBalanceCents"))}` : "Početno stanje nije postavljeno"}</span>
                </div>
                ${account?.openingBalanceSet
                  ? `<span class="status paid">Postavljeno</span>`
                  : `<button class="secondary" data-action="set-opening-balance" data-id="${escapeHtml(user.id)}">Unesi početno stanje</button>`}
              </article>`;
            }).join("") || `<p class="empty-cell">Nema trenera za početno stanje.</p>`}
          </div>
        </section>` : ""}
        ${isAdmin || isCashier ? `<section class="panel">
          <div class="panel-heading">
            <div><h2>Isplate i polaganja</h2><p class="muted">Evidentiraj polaganje gotovine na račun ili gotovinsku isplatu. Iznos se skida sa odabranog računa blagajne.</p></div>
            <button class="primary" data-action="new-cash-disbursement" ${disbursementAccounts.length ? "" : "disabled"}>Nova isplata / polaganje</button>
          </div>
          ${disbursementAccounts.length ? "" : `<p class="empty-cell">Nema raspoložive gotovine za isplatu.</p>`}
        </section>` : ""}
        ${isAdmin ? `<section class="panel">
          <div class="panel-heading"><div><h2>Korekcija stanja gotovine</h2><p class="muted">Samo administrator može postaviti stanje računa na nulu. Korekcija ostaje zabilježena u dnevniku.</p></div></div>
          <div class="cash-list">
            ${state.cashAccounts.filter((account) => accountAmount(account, "availableCents") !== 0).map((account) => {
              const user = state.users.find((item) => item.id === account.id);
              return `<article class="cash-row">
                <div class="cash-row-main">
                  <strong>${escapeHtml(user?.name || user?.email || account.id)}</strong>
                  <span>Trenutno stanje: ${money(accountAmount(account, "availableCents"))}</span>
                </div>
                <button class="text-button danger-text" data-action="reset-cash-account" data-id="${escapeHtml(account.id)}">Postavi stanje na 0 KM</button>
              </article>`;
            }).join("") || `<p class="empty-cell">Sva gotovinska stanja su već nula.</p>`}
          </div>
        </section>` : ""}
        <section class="panel">
          <div class="panel-heading"><div><h2>Predaje gotovine</h2><p class="muted">Blagajna potvrđuje iznos koji je stvarno prebrojan.</p></div></div>
          <div class="cash-list">
            ${state.cashHandovers.map((handover) => `
              <article class="cash-row">
                <div class="cash-row-main">
                  <strong>${escapeHtml(handover.trainerName || "Trener")}</strong>
                  <span>Predano: ${money(handover.expectedAmount)} · ${prettyDate(handover.createdAt)}</span>
                </div>
                ${isAdmin || state.profile.role === "cashier" ? `<div class="toolbar-buttons">
                  <button class="primary" data-action="confirm-handover" data-id="${escapeHtml(handover.id)}">Prebroji i potvrdi</button>
                  <button class="secondary" data-action="reject-handover" data-id="${escapeHtml(handover.id)}">Odbij</button>
                  ${isAdmin ? `<button class="text-button danger-text" data-action="delete-handover" data-id="${escapeHtml(handover.id)}">Obriši</button>` : ""}
                </div>` : ""}
              </article>
            `).join("") || `<p class="empty-cell">Nema predaja koje čekaju potvrdu.</p>`}
          </div>
        </section>
        <section class="panel">
          <div class="panel-heading"><div><h2>Razlike za razjašnjenje</h2><p class="muted">Pozitivan iznos označava manjak, negativan višak.</p></div></div>
          <div class="cash-list">
            ${state.cashDiscrepancies.map((item) => `
              <article class="cash-row">
                <div class="cash-row-main">
                  <strong>${escapeHtml(item.trainerName || "Trener")} · ${item.direction === "shortage" ? "Manjak" : "Višak"} ${money(Math.abs(Number(item.differenceAmount || 0)))}</strong>
                  <span>Očekivano ${money(item.expectedAmount)} · primljeno ${money(item.receivedAmount)}</span>
                  ${item.direction === "shortage" ? `<span>Naknadno primljeno ${money(item.settledAmount)} · preostalo za predati ${money(item.remainingAmount)}</span>` : ""}
                  <span>Napomena: ${escapeHtml(item.note || "—")}</span>
                </div>
                <div class="toolbar-buttons">
                  ${item.direction === "shortage"
                    ? `<button class="primary" data-action="settle-discrepancy" data-id="${escapeHtml(item.id)}">Evidentiraj predaju ostatka</button>
                      ${isAdmin ? `<button class="secondary" data-action="resolve-discrepancy" data-id="${escapeHtml(item.id)}">Otpiši manjak</button>` : ""}`
                    : `<button class="secondary" data-action="resolve-discrepancy" data-id="${escapeHtml(item.id)}">Razriješi višak</button>`}
                  ${isAdmin ? `<button class="text-button danger-text" data-action="delete-discrepancy" data-id="${escapeHtml(item.id)}">Obriši zapis</button>` : ""}
                </div>
              </article>
            `).join("") || `<p class="empty-cell">Nema otvorenih razlika.</p>`}
          </div>
        </section>
        ${isAdmin || isCashier ? `<section class="panel">
          <div class="panel-heading">
            <div><h2>Arhiva gotovinskih zapisa</h2><p class="muted">Dnevnik gotovine se čuva. Arhivu učitavamo samo kada je zatražena.</p></div>
            <button class="secondary" data-action="load-cash-history">${state.cashHistoryLoaded ? "Osvježi arhivu" : "Učitaj arhivu"}</button>
          </div>
          ${state.cashHistoryLoaded ? `<div class="cash-list">
            ${state.cashHistoryDisbursements.map((item) => `
              <article class="cash-row">
                <div class="cash-row-main">
                  <strong>${item.destinationType === "bank_deposit" ? "Polaganje na račun" : "Gotovinska isplata"} · ${money(Math.abs(Number(item.deltaCents || 0)) / 100)}</strong>
                  <span>${escapeHtml(item.recipient || "")} · ${escapeHtml(item.note || "")}</span>
                  <span>${prettyDate(item.createdAt)} · izvršio/la ${escapeHtml(state.users.find((user) => user.id === item.actorUid)?.name || item.actorUid || "—")}</span>
                </div>
              </article>`).join("")}
            ${state.cashHistoryHandovers.filter((item) => item.status !== "pending").map((item) => `
              <article class="cash-row">
                <div class="cash-row-main">
                  <strong>${escapeHtml(item.trainerName || "Trener")} · Predaja ${escapeHtml(item.status || "")}</strong>
                  <span>Očekivano ${money(Number(item.expectedCents || 0) / 100)} · primljeno ${money(Number(item.receivedCents || 0) / 100)}</span>
                  <span>${prettyDate(item.createdAt)} · ${escapeHtml(item.note || "Bez napomene")}</span>
                </div>
                ${isAdmin ? `<button class="text-button danger-text" data-action="delete-handover" data-id="${escapeHtml(item.id)}">Obriši zapis</button>` : ""}
              </article>`).join("")}
            ${state.cashHistoryDiscrepancies.filter((item) => item.status !== "open").map((item) => `
              <article class="cash-row">
                <div class="cash-row-main">
                  <strong>${escapeHtml(item.trainerName || "Trener")} · Razlika ${escapeHtml(item.status || "")}</strong>
                  <span>${item.direction === "shortage" ? "Manjak" : "Višak"} ${money(Math.abs(Number(item.differenceCents || 0) / 100))}</span>
                  <span>${escapeHtml(item.note || "Bez napomene")}</span>
                </div>
                ${isAdmin ? `<button class="text-button danger-text" data-action="delete-discrepancy" data-id="${escapeHtml(item.id)}">Obriši zapis</button>` : ""}
              </article>`).join("")}
            ${!state.cashHistoryHandovers.some((item) => item.status !== "pending") &&
              !state.cashHistoryDiscrepancies.some((item) => item.status !== "open") &&
              !state.cashHistoryDisbursements.length
              ? `<p class="empty-cell">Nema arhiviranih zapisa.</p>` : ""}
          </div>` : `<p class="muted">Učitavanje arhive preuzima dodatne Firestore dokumente.</p>`}
        </section>` : ""}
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
          <div class="check-list">${state.users.filter((user) => user.role !== "admin" && user.role !== "cashier").map((user) => `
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
      <small class="muted">Unesite 0 ako se ovoj osobi ne naplaćuje članarina.</small>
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
      <div class="modal-heading"><div><p class="eyebrow">POSTOJEĆI AUTH NALOG</p><h2>Dodaj korisnika</h2></div><button class="icon-button" data-action="close-modal">×</button></div>
      <p class="muted">Kreirajte korisnika u Firebase konzoli pod Authentication → Users, zatim kopirajte njegov UID. Lozinku ne unosite ovdje.</p>
      <form data-form="user" class="stack"><label>Firebase Auth UID</label><input name="uid" required maxlength="128" />
      <label>Ime i prezime</label><input name="name" required />
      <label>E-mail</label><input name="email" type="email" required />
      <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit">Dodaj profil</button></div></form>
    </section></div>`;
  }
  if (modal.type === "access") {
    const user = state.users.find((item) => item.id === modal.id);
    return `<div class="overlay"><section class="modal-card wide-modal" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">PRAVA PRISTUPA</p><h2>${escapeHtml(user?.name || "")}</h2><p class="muted">${escapeHtml(user?.email || "")}</p></div><button class="icon-button" data-action="close-modal">×</button></div>
      ${modal.loading ? `<div class="loading"><span class="spinner"></span></div>` : `
        <form data-form="access" class="stack">
          <label for="user-role">Uloga</label>
          <select id="user-role" name="role">
            <option value="member" ${user?.role !== "cashier" ? "selected" : ""}>Korisnik</option>
            <option value="cashier" ${user?.role === "cashier" ? "selected" : ""}>Blagajna</option>
          </select>
          <small class="muted">Blagajna mora imati sve grupe dodijeljene samo za pregled.</small>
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
  if (modal.type === "confirm-handover") {
    const handover = state.cashHandovers.find((item) => item.id === modal.id);
    return `<div class="overlay"><section class="modal-card" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">POTVRDA PREDAJE</p><h2>${escapeHtml(handover?.trainerName || "Trener")}</h2><p class="muted">Očekivano: ${money(handover?.expectedAmount)}</p></div><button class="icon-button" data-action="close-modal">×</button></div>
      <form data-form="confirm-handover" class="stack">
        <label>Stvarno primljeno (KM)</label><input name="receivedAmount" type="number" min="0" max="100000000" step="0.01" required value="${Number(handover?.expectedAmount || 0)}" />
        <label>Napomena (obavezna ako iznos odstupa)</label><textarea name="note" rows="3" maxlength="1000"></textarea>
        <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit">Potvrdi prijem</button></div>
      </form>
    </section></div>`;
  }
  if (modal.type === "reject-handover") {
    const handover = state.cashHandovers.find((item) => item.id === modal.id);
    return `<div class="overlay"><section class="modal-card" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">ODBIJANJE PREDAJE</p><h2>${escapeHtml(handover?.trainerName || "Trener")}</h2><p class="muted">Očekivano: ${money(handover?.expectedAmount)}</p></div><button class="icon-button" data-action="close-modal">×</button></div>
      <form data-form="reject-handover" class="stack">
        <label>Razlog odbijanja</label><textarea name="note" rows="3" maxlength="1000" required></textarea>
        <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit">Odbij predaju</button></div>
      </form>
    </section></div>`;
  }
  if (modal.type === "resolve-discrepancy") {
    const discrepancy = state.cashDiscrepancies.find((item) => item.id === modal.id);
    return `<div class="overlay"><section class="modal-card" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">RAZLIKA GOTOVINE</p><h2>${discrepancy?.direction === "surplus" ? "Razriješi višak" : "Otpiši manjak"}</h2></div><button class="icon-button" data-action="close-modal">×</button></div>
      <form data-form="resolve-discrepancy" class="stack">
        <label>Napomena o razrješenju</label><textarea name="resolutionNote" rows="3" maxlength="1000" required></textarea>
        <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit">${discrepancy?.direction === "surplus" ? "Razriješi višak" : "Otpiši manjak"}</button></div>
      </form>
    </section></div>`;
  }
  if (modal.type === "settle-discrepancy") {
    const discrepancy = state.cashDiscrepancies.find((item) => item.id === modal.id);
    return `<div class="overlay"><section class="modal-card" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">NAKNADNA PREDAJA</p><h2>${escapeHtml(discrepancy?.trainerName || "Trener")}</h2><p class="muted">Preostali manjak: ${money(discrepancy?.remainingAmount)}</p></div><button class="icon-button" data-action="close-modal">×</button></div>
      <form data-form="settle-discrepancy" class="stack">
        <label>Primljeno naknadno (KM)</label><input name="amount" type="number" min="0.01" max="${Number(discrepancy?.remainingAmount || 0).toFixed(2)}" step="0.01" required value="${Number(discrepancy?.remainingAmount || 0).toFixed(2)}" />
        <label>Napomena</label><textarea name="note" rows="3" maxlength="1000" required></textarea>
        <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit">Evidentiraj prijem</button></div>
      </form>
    </section></div>`;
  }
  if (modal.type === "opening-balance") {
    const user = state.users.find((item) => item.id === modal.id);
    return `<div class="overlay"><section class="modal-card" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">POČETNO STANJE</p><h2>${escapeHtml(user?.name || "Trener")}</h2><p class="muted">Unesite gotovinu koju trener trenutno drži prije početka novog sistema.</p></div><button class="icon-button" data-action="close-modal">×</button></div>
      <form data-form="opening-balance" class="stack">
        <label>Početni iznos (KM)</label><input name="amount" type="number" min="0" max="100000000" step="0.01" required value="0" />
        <label>Napomena / datum popisa</label><textarea name="note" rows="3" maxlength="1000" required></textarea>
        <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit">Sačuvaj početno stanje</button></div>
      </form>
    </section></div>`;
  }
  if (modal.type === "cash-disbursement") {
    const accounts = cashDisbursementAccounts();
    const isAdmin = state.profile.role === "admin";
    return `<div class="overlay"><section class="modal-card" role="dialog" aria-modal="true">
      <div class="modal-heading"><div><p class="eyebrow">IZLAZ GOTOVINE</p><h2>Isplata ili polaganje</h2></div><button class="icon-button" data-action="close-modal">×</button></div>
      <form data-form="cash-disbursement" class="stack">
        <label>Vrsta transakcije</label>
        <select name="destinationType" required>
          <option value="cash_payout">Isplata u gotovini</option>
          <option value="bank_deposit">Polaganje na račun</option>
        </select>
        ${isAdmin ? `<label>Račun blagajne</label>
          <select name="accountUid" required>
            ${accounts.map((account) => `<option value="${escapeHtml(account.id)}">${escapeHtml(account.name)} · ${money(account.amount)}</option>`).join("")}
          </select>` : `<input type="hidden" name="accountUid" value="${escapeHtml(state.user.uid)}" />
          <small class="muted">Stanje blagajne: ${money(accounts[0]?.amount || 0)}</small>`}
        <label>Banka / račun ili primalac</label><input name="recipient" required maxlength="200" />
        <label>Svrha / napomena</label><textarea name="note" rows="3" maxlength="1000" required></textarea>
        <label>Iznos (KM)</label><input name="amount" type="number" min="0.01" max="100000000" step="0.01" required />
        <div class="modal-actions"><button class="secondary" type="button" data-action="close-modal">Odustani</button><button class="primary" type="submit" ${accounts.length ? "" : "disabled"}>Sačuvaj isplatu</button></div>
      </form>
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
  if (state.page === "cash") await loadCashData();
}

async function loadCashierData() {
  const assignments = await getDocs(collection(state.db, "users", state.user.uid, "assignments"));
  const groupSnapshots = await Promise.all(assignments.docs.map((assignment) =>
    getDoc(doc(state.db, "groups", assignment.id))
  ));
  state.groups = groupSnapshots
    .filter((snapshot) => snapshot.exists())
    .map((snapshot) => ({
      id: snapshot.id,
      name: snapshot.get("name") || "",
      coachIds: Array.isArray(snapshot.get("coachIds")) ? snapshot.get("coachIds") : [],
    }))
    .sort((a, b) => a.name.localeCompare(b.name));
  state.users = [];
  if (!state.groups.some((group) => group.id === state.selectedGroupId)) {
    state.selectedGroupId = state.groups[0]?.id || null;
  }
  const tasks = [loadCashData()];
  if (state.selectedGroupId) tasks.push(loadGroupData());
  await Promise.all(tasks);
}

async function loadCashData() {
  const [accounts, handovers, discrepancies] = await Promise.all([
    getDocs(collection(state.db, "cashAccounts")),
    getDocs(query(collection(state.db, "cashHandovers"), where("status", "==", "pending"))),
    getDocs(query(collection(state.db, "cashDiscrepancies"), where("status", "==", "open"))),
  ]);
  state.cashAccounts = accounts.docs.map((snapshot) => ({ id: snapshot.id, ...snapshot.data() }));
  state.cashHandovers = handovers.docs.map((snapshot) => {
    const data = snapshot.data();
    return { id: snapshot.id, ...data, expectedAmount: Number(data.expectedCents || 0) / 100 };
  });
  state.cashDiscrepancies = discrepancies.docs.map((snapshot) => {
    const data = snapshot.data();
    const differenceCents = Number(data.differenceCents || 0);
    const settledCents = Number(data.settledCents || 0);
    const direction = data.direction || (differenceCents >= 0 ? "shortage" : "surplus");
    return {
      id: snapshot.id,
      ...data,
      expectedAmount: Number(data.expectedCents || 0) / 100,
      receivedAmount: Number(data.receivedCents || 0) / 100,
      differenceAmount: differenceCents / 100,
      direction,
      settledAmount: settledCents / 100,
      remainingAmount: Number(
        data.remainingCents ?? (direction === "shortage" ? Math.max(differenceCents - settledCents, 0) : 0),
      ) / 100,
    };
  });
}

async function loadCashHistory() {
  if (!["admin", "cashier"].includes(state.profile.role)) {
    throw new Error("Samo blagajna ili administrator mogu pregledati arhivu.");
  }
  const [handovers, discrepancies, disbursements] = await Promise.all([
    getDocs(collection(state.db, "cashHandovers")),
    getDocs(collection(state.db, "cashDiscrepancies")),
    getDocs(query(collection(state.db, "cashLedger"), where("type", "==", "cash_disbursement"))),
  ]);
  state.cashHistoryHandovers = handovers.docs.map((snapshot) => ({
    id: snapshot.id,
    ...snapshot.data(),
  }));
  state.cashHistoryDiscrepancies = discrepancies.docs.map((snapshot) => ({
    id: snapshot.id,
    ...snapshot.data(),
  }));
  state.cashHistoryDisbursements = disbursements.docs.map((snapshot) => ({
    id: snapshot.id,
    ...snapshot.data(),
  })).sort((a, b) => (b.createdAt?.toMillis?.() || 0) - (a.createdAt?.toMillis?.() || 0));
  state.cashHistoryLoaded = true;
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
    state.started = true;
    render();
    onAuthStateChanged(state.auth, async (user) => {
      state.user = user;
      state.profile = null;
      if (!user) {
        state.busy = false;
        state.page = "groups";
        state.cashHistoryHandovers = [];
        state.cashHistoryDiscrepancies = [];
        state.cashHistoryLoaded = false;
        render();
        return;
      }
      state.notice = "";
      state.busy = true;
      render();
      try {
        const profileSnapshot = await getDoc(doc(state.db, "users", user.uid));
        const role = profileSnapshot.get("role");
        if (!profileSnapshot.exists() || !["admin", "cashier"].includes(role)) {
          await signOut(state.auth);
          state.notice = "Ovaj nalog nema administratorska ili blagajnički pristup.";
          return;
        }
        state.profile = {
          name: profileSnapshot.get("name") || user.displayName || user.email || "Administrator",
          role,
        };
        if (role === "admin") await loadAdminData();
        else await loadCashierData();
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
  if (coachIds.some((userId) => state.users.find((user) => user.id === userId)?.role === "cashier")) {
    throw new Error("Blagajna ne može biti trener.");
  }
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
    state.users.filter((user) => user.role === "cashier").forEach((user) => {
      batch.set(assignmentRef(user.id, newGroupRef.id), {
        groupName: name,
        canRecord: false,
        canReport: false,
      });
    });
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
  await recordCashPayment(state.db, {
    uid: state.user.uid,
    groupId: group.id,
    personId,
    month: state.month,
    amount,
    note,
  });
  state.modal = null;
  await loadGroupData();
}

async function saveUser(form) {
  const name = form.get("name").trim();
  const email = form.get("email").trim();
  const uid = form.get("uid").trim();
  if (!name || !email.includes("@") || !uid || uid.length > 128 || uid.includes("/")) {
    throw new Error("Provjerite ime, e-mail i UID postojećeg Firebase Auth naloga.");
  }
  await setDoc(doc(state.db, "users", uid), {
    name,
    email,
    role: "member",
    createdAt: serverTimestamp(),
  });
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
  const requestedRole = String(form.get("role") || "member");
  if (!["member", "cashier"].includes(requestedRole)) {
    throw new Error("Izaberite ispravnu korisničku ulogu.");
  }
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
  if (requestedRole === "cashier" &&
      (assignments.length !== state.groups.length || assignments.some((assignment) => assignment.canRecord))) {
    throw new Error("Blagajni dodijelite sve grupe i postavite svaku na „Samo pregled“.");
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
  const currentUser = state.users.find((user) => user.id === userId);
  if (currentUser && currentUser.role !== requestedRole) {
    batch.update(doc(state.db, "users", userId), {
      role: requestedRole,
      roleUpdatedBy: state.user.uid,
      roleUpdatedAt: serverTimestamp(),
    });
  }
  await batch.commit();
  state.modal = null;
  await loadAdminData();
}

async function confirmHandover(form) {
  const receivedAmount = Number(form.get("receivedAmount"));
  const note = form.get("note").trim();
  const handover = state.cashHandovers.find((item) => item.id === state.modal.id);
  if (!handover || !Number.isFinite(receivedAmount) || receivedAmount < 0) {
    throw new Error("Provjerite iznos koji je stvarno primljen.");
  }
  if (Math.round(receivedAmount * 100) !== Math.round(Number(handover.expectedAmount) * 100) && !note) {
    throw new Error("Za razliku u iznosu obavezno unesite napomenu.");
  }
  await confirmHandoverTransaction(state.db, {
    uid: state.user.uid,
    role: state.profile.role,
    handoverId: handover.id,
    receivedAmount,
    note,
  });
  state.modal = null;
  await loadCashData();
}

async function rejectHandover(form) {
  const note = form.get("note").trim();
  if (!note) throw new Error("Unesite razlog odbijanja.");
  await rejectHandoverTransaction(state.db, {
    uid: state.user.uid,
    handoverId: state.modal.id,
    note,
  });
  state.modal = null;
  await loadCashData();
}

async function resolveDiscrepancy(form) {
  const resolutionNote = form.get("resolutionNote").trim();
  if (!resolutionNote) throw new Error("Unesite napomenu o razrješenju.");
  await resolveDiscrepancyTransaction(state.db, {
    uid: state.user.uid,
    handoverId: state.modal.id,
    resolutionNote,
  });
  state.modal = null;
  await loadCashData();
}

async function settleDiscrepancy(form) {
  const amount = Number(form.get("amount"));
  const note = form.get("note").trim();
  if (!Number.isFinite(amount) || amount <= 0 || !note) {
    throw new Error("Unesite primljeni iznos i napomenu.");
  }
  const result = await settleCashDiscrepancy(state.db, {
    uid: state.user.uid,
    handoverId: state.modal.id,
    amount,
    note,
  });
  state.modal = null;
  await loadCashData();
  state.notice = result.fullySettled
    ? "Manjak je u cijelosti predan i razriješen."
    : `Predaja je evidentirana. Preostalo: ${money(result.remainingAmount)}.`;
}

async function setOpeningBalance(form) {
  const amount = Number(form.get("amount"));
  const note = form.get("note").trim();
  if (!Number.isFinite(amount) || amount < 0 || !note) {
    throw new Error("Unesite ispravan početni iznos i napomenu.");
  }
  await setOpeningBalanceTransaction(state.db, {
    actorUid: state.user.uid,
    userId: state.modal.id,
    amount,
    note,
  });
  state.modal = null;
  await loadCashData();
}

async function saveCashDisbursement(form) {
  if (!["admin", "cashier"].includes(state.profile.role)) {
    throw new Error("Samo blagajna ili administrator mogu evidentirati izlaz gotovine.");
  }
  const result = await recordDisbursementTransaction(state.db, {
    actorUid: state.user.uid,
    accountUid: state.profile.role === "admin" ? form.get("accountUid") : state.user.uid,
    destinationType: form.get("destinationType"),
    amount: Number(form.get("amount")),
    recipient: form.get("recipient"),
    note: form.get("note"),
  });
  state.modal = null;
  await loadCashData();
  if (state.cashHistoryLoaded) await loadCashHistory();
  state.notice = `Isplata je evidentirana. Preostalo u blagajni: ${money(result.availableAmount)}.`;
}

async function resetCashAccount(userId) {
  if (state.profile.role !== "admin") throw new Error("Samo administrator može korigovati stanje gotovine.");
  const account = state.cashAccounts.find((item) => item.id === userId);
  if (!account) throw new Error("Gotovinski račun nije pronađen.");
  const user = state.users.find((item) => item.id === userId);
  const amount = accountAmount(account, "availableCents");
  if (amount === 0) return;
  const note = window.prompt(
    `Razlog za postavljanje stanja korisnika ${user?.name || userId} na nulu:`,
    "Reset testnog stanja",
  );
  if (note === null) return;
  if (!note.trim()) throw new Error("Unesite razlog korekcije stanja.");
  if (!window.confirm(`Postaviti stanje ${money(amount)} kod korisnika ${user?.name || userId} na 0 KM? Korekcija će ostati u dnevniku.`)) return;
  await resetCashAccountToZero(state.db, {
    actorUid: state.user.uid,
    userId,
    note,
  });
  await loadCashData();
}

async function deletePerson(personId) {
  const group = currentGroup();
  if (!group) return;
  if (!window.confirm("Obrisati dijete i sve njegove uplate? Evidentirana gotovina biće umanjena kod trenera ili blagajne; korekcije ostaju u dnevniku.")) return;
  let stage = "učitavanju starih uplata";
  try {
    const personRef = doc(state.db, "groups", group.id, "people", personId);
    const refs = new Map([[personRef.path, personRef]]);
    const legacy = await getDocs(collection(state.db, "groups", group.id, "people", personId, "payments"));
    const paymentDocs = new Map(legacy.docs.map((item) => [item.ref.path, item]));
    stage = "traženju mjesečnih uplata";
    const payments = await getDocs(query(collectionGroup(state.db, "payments"), where("personId", "==", personId)));
    payments.docs
      .filter((item) => item.ref.path.startsWith(`groups/${group.id}/monthlyPayments/`))
      .forEach((item) => paymentDocs.set(item.ref.path, item));
    stage = "ispravljanju gotovinskih stanja";
    await deletePaymentSnapshots([...paymentDocs.values()], { groupId: group.id, personId });
    stage = "brisanju djeteta i uplata";
    await deleteRefs([...refs.values()]);
    stage = "osvježavanju grupe";
    await Promise.all([loadGroupData(), loadCashData()]);
  } catch (error) {
    const detail = error instanceof Error ? error.message : String(error);
    throw new Error(`Greška pri ${stage}: ${detail}`);
  }
}

async function deletePayment(personId) {
  const group = currentGroup();
  if (!group || !state.payments.has(personId)) return;
  if (!window.confirm(`Obrisati uplatu za ${state.month}? Gotovina će biti umanjena kod trenera ili blagajne, a korekcija će ostati u dnevniku.`)) return;
  const paymentRef = doc(state.db, "groups", group.id, "monthlyPayments", state.month, "payments", personId);
  await deleteCashPayment(state.db, {
    uid: state.user.uid,
    paymentRef,
    cashierUid: state.users.find((user) => user.role === "cashier")?.id || null,
    groupId: group.id,
    month: state.month,
    personId,
  });
  await Promise.all([loadGroupData(), loadCashData()]);
}

async function deleteGroup(groupId) {
  const group = state.groups.find((item) => item.id === groupId);
  if (!group || !window.confirm(`Obrisati grupu „${group.name}“, djecu i sve mjesečne uplate? Evidentirana gotovina biće umanjena kod trenera ili blagajne; korekcije ostaju u dnevniku.`)) return;
  const base = doc(state.db, "groups", groupId);
  const refs = new Map([[base.path, base]]);
  const paymentDocs = new Map();
  const people = await getDocs(collection(state.db, "groups", groupId, "people"));
  people.docs.forEach((person) => refs.set(person.ref.path, person.ref));
  for (const person of people.docs) {
    const legacy = await getDocs(collection(state.db, "groups", groupId, "people", person.id, "payments"));
    legacy.docs.forEach((payment) => paymentDocs.set(payment.ref.path, payment));
  }
  const allPayments = await getDocs(query(collectionGroup(state.db, "payments"), where("groupId", "==", groupId)));
  allPayments.docs
    .filter((payment) => payment.ref.path.startsWith(`groups/${groupId}/monthlyPayments/`))
    .forEach((payment) => paymentDocs.set(payment.ref.path, payment));
  const months = await getDocs(collection(state.db, "groups", groupId, "monthlyPayments"));
  for (const month of months.docs) {
    refs.set(month.ref.path, month.ref);
    const payments = await getDocs(collection(state.db, "groups", groupId, "monthlyPayments", month.id, "payments"));
    payments.docs.forEach((payment) => paymentDocs.set(payment.ref.path, payment));
  }
  for (const user of state.users) {
    const assignment = assignmentRef(user.id, groupId);
    if ((await getDoc(assignment)).exists()) refs.set(assignment.path, assignment);
  }
  await deletePaymentSnapshots([...paymentDocs.values()], { groupId });
  await deleteRefs([...refs.values()]);
  state.selectedGroupId = null;
  await loadAdminData();
}

async function deletePaymentSnapshots(payments, { groupId, personId: defaultPersonId = null }) {
  const cashierUid = state.users.find((user) => user.role === "cashier")?.id || null;
  for (const payment of payments) {
    const segments = payment.ref.path.split("/");
    const isMonthlyPayment = segments[2] === "monthlyPayments";
    await deleteCashPayment(state.db, {
      uid: state.user.uid,
      paymentRef: payment.ref,
      cashierUid,
      groupId: payment.get("groupId") || groupId,
      month: payment.get("month") || (isMonthlyPayment ? segments[3] : segments[5]),
      personId: payment.get("personId") || defaultPersonId || (isMonthlyPayment ? segments[5] : segments[3]),
    });
  }
}

async function deleteUserProfile(userId) {
  const user = state.users.find((item) => item.id === userId);
  if (!user || user.role === "admin") return;
  if (!window.confirm(`Obrisati Firestore profil korisnika ${user.name} i sve dodjele grupa? Firebase Authentication nalog neće biti obrisan.`)) return;
  const account = await getDoc(doc(state.db, "cashAccounts", userId));
  const availableCents = account.get("availableCents") ??
    Math.round(Number(account.get("availableAmount") || 0) * 100);
  const pendingCents = account.get("pendingCents") ??
    Math.round(Number(account.get("pendingAmount") || 0) * 100);
  if (account.exists() && (Number(availableCents) !== 0 || Number(pendingCents) !== 0)) {
    throw new Error("Prvo razriješite gotovinsko stanje i sve predaje ovog korisnika.");
  }
  const coachedGroups = state.groups.filter((group) => group.coachIds.includes(userId));
  const groupsWithoutCoach = coachedGroups.filter((group) =>
    !group.coachIds.some((coachId) => coachId !== userId &&
      state.users.some((candidate) => candidate.id === coachId && candidate.role === "member"))
  );
  if (groupsWithoutCoach.length) {
    throw new Error(`Prvo dodijelite drugog trenera grupi „${groupsWithoutCoach[0].name}”.`);
  }
  const assignments = await getDocs(collection(state.db, "users", userId, "assignments"));
  const writes = assignments.size + coachedGroups.length + 1;
  if (writes > 500) throw new Error("Korisnik ima previše dodjela za sigurno brisanje odjednom.");
  const batch = writeBatch(state.db);
  assignments.docs.forEach((assignment) => batch.delete(assignment.ref));
  coachedGroups.forEach((group) => batch.update(doc(state.db, "groups", group.id), {
    coachIds: arrayRemove(userId),
  }));
  batch.delete(doc(state.db, "users", userId));
  await batch.commit();
  await loadAdminData();
}

async function deleteHandover(handoverId) {
  if (state.profile.role !== "admin") return;
  const handover = state.cashHandovers.find((item) => item.id === handoverId) ||
    state.cashHistoryHandovers.find((item) => item.id === handoverId);
  if (!handover) return;
  if (!window.confirm("Obrisati zapis predaje i povezanu razliku? Gotovinski dnevnik ostaje sačuvan. Predaja na čekanju prvo će biti odbijena radi oslobađanja rezervisane gotovine.")) return;
  if (handover.status === "pending") {
    await rejectHandoverTransaction(state.db, {
      uid: state.user.uid,
      handoverId,
      note: "Predaja uklonjena od administratora.",
    });
  }
  const discrepancyRef = doc(state.db, "cashDiscrepancies", handoverId);
  const discrepancy = await getDoc(discrepancyRef);
  const batch = writeBatch(state.db);
  batch.delete(doc(state.db, "cashHandovers", handoverId));
  if (discrepancy.exists()) batch.delete(discrepancyRef);
  await batch.commit();
  await loadCashData();
  if (state.cashHistoryLoaded) await loadCashHistory();
}

async function deleteDiscrepancy(handoverId) {
  if (state.profile.role !== "admin") return;
  if (!window.confirm("Ukloniti zapis razlike iz aplikacije? Ako je otvoren, više se neće prikazivati kao obaveza. Gotovinski dnevnik i stanja blagajne ostaju sačuvani.")) return;
  await deleteDoc(doc(state.db, "cashDiscrepancies", handoverId));
  await loadCashData();
  if (state.cashHistoryLoaded) await loadCashHistory();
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
      Number(person.monthlyAmount) <= 0 && !payment
        ? "Bez naplate"
        : payment ? (Number(payment.amount) < Number(person.monthlyAmount) ? "Djelimično" : "Uplaćeno") : "Nije evidentirano",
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
      if (state.profile.role !== "admin") break;
      state.page = "users";
      if (state.userGroupNames) render();
      else await withBusy(loadUserGroupNames);
      break;
    case "go-cash":
      state.page = "cash";
      await withBusy(loadCashData);
      break;
    case "load-cash-history":
      await withBusy(loadCashHistory);
      break;
    case "new-cash-disbursement":
      if (!["admin", "cashier"].includes(state.profile.role) || !cashDisbursementAccounts().length) break;
      state.modal = { type: "cash-disbursement" };
      render();
      break;
    case "reset-cash-account":
      await withBusy(() => resetCashAccount(id));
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
    case "delete-payment":
      await withBusy(() => deletePayment(id));
      break;
    case "edit-payment":
      state.modal = { type: "payment", id };
      break;
    case "delete-user-profile":
      await withBusy(() => deleteUserProfile(id));
      break;
    case "delete-handover":
      await withBusy(() => deleteHandover(id));
      break;
    case "delete-discrepancy":
      await withBusy(() => deleteDiscrepancy(id));
      render();
      break;
    case "new-user":
      state.modal = { type: "user" };
      render();
      break;
    case "edit-access":
      if (state.profile.role !== "admin") break;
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
    case "confirm-handover":
      state.modal = { type: "confirm-handover", id };
      render();
      break;
    case "reject-handover":
      state.modal = { type: "reject-handover", id };
      render();
      break;
    case "resolve-discrepancy":
      {
        const discrepancy = state.cashDiscrepancies.find((item) => item.id === id);
        if (!discrepancy || (state.profile.role !== "admin" &&
            !(state.profile.role === "cashier" && discrepancy.direction === "surplus"))) break;
      }
      state.modal = { type: "resolve-discrepancy", id };
      render();
      break;
    case "settle-discrepancy":
      if (!["admin", "cashier"].includes(state.profile.role) ||
          !state.cashDiscrepancies.some((item) => item.id === id && item.direction === "shortage")) break;
      state.modal = { type: "settle-discrepancy", id };
      render();
      break;
    case "set-opening-balance":
      if (state.profile.role !== "admin") break;
      state.modal = { type: "opening-balance", id };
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
    if (operation === "confirm-handover") await confirmHandover(data);
    if (operation === "reject-handover") await rejectHandover(data);
    if (operation === "resolve-discrepancy") await resolveDiscrepancy(data);
    if (operation === "settle-discrepancy") await settleDiscrepancy(data);
    if (operation === "opening-balance") await setOpeningBalance(data);
    if (operation === "cash-disbursement") await saveCashDisbursement(data);
  });
});

if (state.config) startFirebase(state.config);
else renderSetup();
