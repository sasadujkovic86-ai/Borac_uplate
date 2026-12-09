import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { after, before, beforeEach, test } from "node:test";
import {
  assertFails,
  assertSucceeds,
  initializeTestEnvironment,
} from "@firebase/rules-unit-testing";
import {
  arrayRemove,
  collection,
  collectionGroup as firestoreCollectionGroup,
  deleteDoc,
  doc,
  getDoc,
  getDocs,
  query,
  setDoc,
  serverTimestamp,
  updateDoc,
  where,
  writeBatch,
} from "firebase/firestore";
import {
  confirmCashHandover,
  recordCashPayment,
  resolveCashDiscrepancy,
  rejectCashHandover,
  requestCashHandover,
  settleCashDiscrepancy,
  setCashOpeningBalance,
} from "../src/cash-ledger.js";

const projectId = "demo-borac-spark";
let testEnv;

before(async () => {
  testEnv = await initializeTestEnvironment({
    projectId,
    firestore: {
      rules: await readFile(new URL("../../firestore.rules", import.meta.url), "utf8"),
    },
  });
});

after(async () => {
  await testEnv.cleanup();
});

beforeEach(async () => {
  await testEnv.clearFirestore();
  await testEnv.withSecurityRulesDisabled(async (context) => {
    const db = context.firestore();
    await Promise.all([
      setDoc(doc(db, "users/admin"), { name: "Admin", email: "admin@example.com", role: "admin" }),
      setDoc(doc(db, "users/coach"), { name: "Coach", email: "coach@example.com", role: "member" }),
      setDoc(doc(db, "users/cashier"), { name: "Cashier", email: "cashier@example.com", role: "cashier" }),
      setDoc(doc(db, "groups/g1"), { name: "Group", coachIds: ["coach", "coach2"] }),
      setDoc(doc(db, "users/coach/assignments/g1"), {
        groupName: "Group", canRecord: true, canReport: false,
      }),
      setDoc(doc(db, "users/coach2"), { name: "Coach 2", email: "coach2@example.com", role: "member" }),
      setDoc(doc(db, "users/coach2/assignments/g1"), {
        groupName: "Group", canRecord: true, canReport: false,
      }),
      setDoc(doc(db, "users/cashier/assignments/g1"), {
        groupName: "Group", canRecord: false, canReport: false,
      }),
      setDoc(doc(db, "groups/g1/people/p1"), {
        name: "Member", monthlyAmount: 20, active: true,
      }),
      setDoc(doc(db, "groups/g1/people/p2"), {
        name: "Second Member", monthlyAmount: 20, active: true,
      }),
    ]);
  });
});

test("admin can delete a child and all monthly payments", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    const db = context.firestore();
    await Promise.all([
      setDoc(doc(db, "groups/g1/people/p1/payments/2026-11"), { amount: 10 }),
      setDoc(doc(db, "groups/g1/monthlyPayments/2026-12/payments/p1"), {
        personId: "p1", amount: 20,
      }),
    ]);
  });

  const db = testEnv.authenticatedContext("admin").firestore();
  const monthlyPayments = await getDocs(query(
    firestoreCollectionGroup(db, "payments"),
    where("personId", "==", "p1"),
  ));
  assert.equal(monthlyPayments.size, 1);
  const legacyPayments = await getDocs(collection(db, "groups/g1/people/p1/payments"));
  const batch = writeBatch(db);
  batch.delete(doc(db, "groups/g1/people/p1"));
  legacyPayments.docs.forEach((payment) => batch.delete(payment.ref));
  monthlyPayments.docs.forEach((payment) => batch.delete(payment.ref));
  await assertSucceeds(batch.commit());

  assert.equal((await getDoc(doc(db, "groups/g1/people/p1"))).exists(), false);
  assert.equal((await getDoc(doc(db, "groups/g1/monthlyPayments/2026-12/payments/p1"))).exists(), false);
});

test("admin can delete a user profile and assignments but not an admin profile", async () => {
  const db = testEnv.authenticatedContext("admin").firestore();
  const batch = writeBatch(db);
  batch.delete(doc(db, "users/coach/assignments/g1"));
  batch.delete(doc(db, "users/coach"));
  await assertSucceeds(batch.commit());
  await assertFails(deleteDoc(doc(db, "users/admin")));
});

test("authorized payment atomically updates the account and append-only ledger", async () => {
  const db = testEnv.authenticatedContext("coach").firestore();
  await assertSucceeds(recordCashPayment(db, {
    uid: "coach", groupId: "g1", personId: "p1", month: "2026-12", amount: 20, note: "",
  }));
  await assertSucceeds(recordCashPayment(db, {
    uid: "coach", groupId: "g1", personId: "p1", month: "2026-12", amount: 25, note: "Correction",
  }));

  const account = await getDoc(doc(db, "cashAccounts/coach"));
  const payment = await getDoc(doc(db, "groups/g1/monthlyPayments/2026-12/payments/p1"));
  const ledger = await getDocs(query(collection(db, "cashLedger"), where("uid", "==", "coach")));
  assert.equal(account.get("availableCents"), 2500);
  assert.equal(payment.get("cashTrackedCents"), 2500);
  assert.equal(payment.get("amount"), 25);
  assert.equal(ledger.size, 2);

  const adminDb = testEnv.authenticatedContext("admin").firestore();
  await assertSucceeds(deleteDoc(doc(adminDb, "groups/g1/monthlyPayments/2026-12/payments/p1")));
  assert.equal((await getDoc(doc(adminDb, "cashAccounts/coach"))).get("availableCents"), 2500);
  assert.equal((await getDocs(query(collection(adminDb, "cashLedger"), where("uid", "==", "coach")))).size, 2);
});

test("editing a legacy payment records only the difference in the cash ledger", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await setDoc(doc(context.firestore(), "groups/g1/monthlyPayments/2026-12/payments/p1"), {
      month: "2026-12",
      groupId: "g1",
      personId: "p1",
      amount: 20,
      updatedBy: "coach",
    });
  });

  const coachDb = testEnv.authenticatedContext("coach").firestore();
  await assertSucceeds(recordCashPayment(coachDb, {
    uid: "coach", groupId: "g1", personId: "p1", month: "2026-12", amount: 25, note: "Korekcija",
  }));
  const account = await getDoc(doc(coachDb, "cashAccounts/coach"));
  const ledger = await getDocs(query(collection(coachDb, "cashLedger"), where("uid", "==", "coach")));
  assert.equal(account.get("availableCents"), 500);
  assert.equal(ledger.docs[0].get("deltaCents"), 500);
});

test("cashier cannot record payments and a user cannot write an arbitrary balance", async () => {
  const cashierDb = testEnv.authenticatedContext("cashier").firestore();
  await assertFails(recordCashPayment(cashierDb, {
    uid: "cashier", groupId: "g1", personId: "p1", month: "2026-12", amount: 20, note: "",
  }));

  const coachDb = testEnv.authenticatedContext("coach").firestore();
  await assertFails(setDoc(doc(coachDb, "cashAccounts/coach"), {
    availableCents: 50000,
    pendingCents: 0,
    pendingHandoverId: null,
    openingBalanceCents: 0,
    openingBalanceSet: false,
    activityCount: 0,
    lastEventId: "forged",
  }));
});

test("handover confirmation transfers the counted amount and records a discrepancy", async () => {
  const coachDb = testEnv.authenticatedContext("coach").firestore();
  await recordCashPayment(coachDb, {
    uid: "coach", groupId: "g1", personId: "p1", month: "2026-12", amount: 20, note: "",
  });
  const handoverId = await requestCashHandover(coachDb, { uid: "coach" });
  await assert.rejects(recordCashPayment(coachDb, {
    uid: "coach", groupId: "g1", personId: "p1", month: "2026-12", amount: 21, note: "",
  }), /predaja čeka potvrdu/);
  await assertSucceeds(recordCashPayment(coachDb, {
    uid: "coach", groupId: "g1", personId: "p2", month: "2026-12", amount: 20, note: "",
  }));

  const cashierDb = testEnv.authenticatedContext("cashier").firestore();
  await assertSucceeds(confirmCashHandover(cashierDb, {
    uid: "cashier",
    role: "cashier",
    handoverId,
    receivedAmount: 18,
    note: "Manjak prebrojavanja",
  }));

  const trainerAccount = await getDoc(doc(cashierDb, "cashAccounts/coach"));
  const cashierAccount = await getDoc(doc(cashierDb, "cashAccounts/cashier"));
  const discrepancy = await getDoc(doc(cashierDb, `cashDiscrepancies/${handoverId}`));
  assert.equal(trainerAccount.get("availableCents"), 2000);
  assert.equal(cashierAccount.get("availableCents"), 1800);
  assert.equal(discrepancy.get("status"), "open");
  assert.equal(discrepancy.get("differenceCents"), 200);
  assert.equal(discrepancy.get("remainingCents"), 200);

  const coachDiscrepancies = await getDocs(query(
    collection(coachDb, "cashDiscrepancies"),
    where("trainerUid", "==", "coach"),
    where("status", "==", "open"),
  ));
  assert.equal(coachDiscrepancies.size, 1);
  await assertFails(updateDoc(doc(cashierDb, `cashDiscrepancies/${handoverId}`), {
    status: "resolved",
    resolutionNote: "Bez predaje novca.",
    resolvedBy: "cashier",
    resolvedAt: serverTimestamp(),
  }));
  await assertSucceeds(settleCashDiscrepancy(cashierDb, {
    uid: "cashier", handoverId, amount: 1, note: "Dio manjka predan.",
  }));
  const partial = await getDoc(doc(cashierDb, `cashDiscrepancies/${handoverId}`));
  assert.equal(partial.get("status"), "open");
  assert.equal(partial.get("settledCents"), 100);
  assert.equal(partial.get("remainingCents"), 100);
  assert.equal((await getDoc(doc(cashierDb, "cashAccounts/cashier"))).get("availableCents"), 1900);

  await assertSucceeds(settleCashDiscrepancy(cashierDb, {
    uid: "cashier", handoverId, amount: 1, note: "Ostatak predan.",
  }));
  const resolvedShortage = await getDoc(doc(cashierDb, `cashDiscrepancies/${handoverId}`));
  assert.equal(resolvedShortage.get("status"), "resolved");
  assert.equal(resolvedShortage.get("remainingCents"), 0);
  assert.equal((await getDoc(doc(cashierDb, "cashAccounts/cashier"))).get("availableCents"), 2000);

  const adminDb = testEnv.authenticatedContext("admin").firestore();
  const ledger = await getDocs(query(
    collection(cashierDb, "cashLedger"),
    where("uid", "==", "cashier"),
    where("type", "==", "discrepancy_settlement"),
  ));
  assert.equal(ledger.size, 2);

  const surplusHandoverId = await requestCashHandover(coachDb, { uid: "coach" });
  await assertSucceeds(confirmCashHandover(cashierDb, {
    uid: "cashier",
    role: "cashier",
    handoverId: surplusHandoverId,
    receivedAmount: 21,
    note: "Višak prebrojavanja.",
  }));
  const surplus = await getDoc(doc(cashierDb, `cashDiscrepancies/${surplusHandoverId}`));
  assert.equal(surplus.get("direction"), "surplus");
  await assertSucceeds(resolveCashDiscrepancy(cashierDb, {
    uid: "cashier", handoverId: surplusHandoverId, resolutionNote: "Višak provjeren.",
  }));
  const resolvedSurplus = await getDoc(doc(adminDb, `cashDiscrepancies/${surplusHandoverId}`));
  assert.equal(resolvedSurplus.get("status"), "resolved");

  const deletion = writeBatch(adminDb);
  deletion.delete(doc(adminDb, `cashDiscrepancies/${surplusHandoverId}`));
  deletion.delete(doc(adminDb, `cashHandovers/${surplusHandoverId}`));
  await assertSucceeds(deletion.commit());
});

test("rejection releases the reserved amount without transferring it", async () => {
  const coachDb = testEnv.authenticatedContext("coach").firestore();
  await recordCashPayment(coachDb, {
    uid: "coach", groupId: "g1", personId: "p1", month: "2026-12", amount: 20, note: "",
  });
  const handoverId = await requestCashHandover(coachDb, { uid: "coach" });
  const cashierDb = testEnv.authenticatedContext("cashier").firestore();
  await assertSucceeds(rejectCashHandover(cashierDb, {
    uid: "cashier", handoverId, note: "Predaja nije uručena.",
  }));
  const account = await getDoc(doc(coachDb, "cashAccounts/coach"));
  const handover = await getDoc(doc(cashierDb, `cashHandovers/${handoverId}`));
  assert.equal(account.get("availableCents"), 2000);
  assert.equal(account.get("pendingCents"), 0);
  assert.equal(handover.get("status"), "rejected");
});

test("admin must reject a pending handover before deleting it and ledger remains", async () => {
  const coachDb = testEnv.authenticatedContext("coach").firestore();
  await recordCashPayment(coachDb, {
    uid: "coach", groupId: "g1", personId: "p1", month: "2026-12", amount: 20, note: "",
  });
  const handoverId = await requestCashHandover(coachDb, { uid: "coach" });
  const adminDb = testEnv.authenticatedContext("admin").firestore();
  await assertFails(deleteDoc(doc(adminDb, `cashHandovers/${handoverId}`)));
  await assertSucceeds(rejectCashHandover(adminDb, {
    uid: "admin", handoverId, note: "Predaja uklonjena od administratora.",
  }));
  await assertSucceeds(deleteDoc(doc(adminDb, `cashHandovers/${handoverId}`)));
  const events = await getDocs(query(
    collection(adminDb, "cashLedger"),
    where("handoverId", "==", handoverId),
    where("type", "==", "handover_rejected"),
  ));
  assert.equal(events.size, 1);
  await assertFails(deleteDoc(events.docs[0].ref));
  await assertFails(deleteDoc(doc(adminDb, "cashAccounts/coach")));
});

test("admin can set one opening balance and cannot let a user promote themself", async () => {
  const adminDb = testEnv.authenticatedContext("admin").firestore();
  await assertSucceeds(setCashOpeningBalance(adminDb, {
    actorUid: "admin", userId: "coach", amount: 12.5, note: "Popis",
  }));
  await assert.rejects(setCashOpeningBalance(adminDb, {
    actorUid: "admin", userId: "coach", amount: 12.5, note: "Ponovni pokušaj",
  }), /Početno stanje/);

  const coachDb = testEnv.authenticatedContext("coach").firestore();
  await assertFails(updateDoc(doc(coachDb, "users/coach"), { role: "cashier" }));
});

test("admin can add an Auth profile and atomically convert a coach to read-only cashier", async () => {
  const adminDb = testEnv.authenticatedContext("admin").firestore();
  await assertSucceeds(setDoc(doc(adminDb, "users/new-auth-uid"), {
    name: "New User",
    email: "new@example.com",
    role: "member",
    createdAt: serverTimestamp(),
  }));
  const batch = writeBatch(adminDb);
  batch.set(doc(adminDb, "users/coach/assignments/g1"), {
    groupName: "Group",
    canRecord: false,
    canReport: false,
  });
  batch.update(doc(adminDb, "groups/g1"), { coachIds: arrayRemove("coach") });
  batch.update(doc(adminDb, "users/coach"), {
    role: "cashier",
    roleUpdatedBy: "admin",
    roleUpdatedAt: serverTimestamp(),
  });
  await assertSucceeds(batch.commit());

  const cashierDb = testEnv.authenticatedContext("coach").firestore();
  await assertFails(recordCashPayment(cashierDb, {
    uid: "coach", groupId: "g1", personId: "p1", month: "2026-12", amount: 20, note: "",
  }));
});
