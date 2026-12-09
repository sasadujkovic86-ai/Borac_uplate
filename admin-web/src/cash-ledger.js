import { collection, doc, runTransaction, serverTimestamp } from "firebase/firestore";

const maximumCents = 10000000000;

export function toCents(value, { allowZero = false } = {}) {
  const amount = Number(value);
  const cents = Math.round(amount * 100);
  if (!Number.isFinite(amount) || !Number.isSafeInteger(cents) ||
      cents > maximumCents || (allowZero ? cents < 0 : cents <= 0) ||
      Math.abs(amount * 100 - cents) > 0.000001) {
    throw new Error("Unesite ispravan iznos u KM.");
  }
  return cents;
}

export function accountAmount(account, field) {
  const legacyField = field === "openingBalanceCents" ? "openingBalance" : "availableAmount";
  const value = account?.[field] ?? Number(account?.[legacyField] || 0) * 100;
  return Number(value) / 100;
}

function normalizedAccount(account, changes = {}) {
  const pendingCents = Number(account.pendingCents ?? Number(account.pendingAmount || 0) * 100);
  return {
    availableCents: Number(account.availableCents ?? Number(account.availableAmount || 0) * 100),
    pendingCents,
    pendingHandoverId: account.pendingHandoverId || null,
    openingBalanceCents: Number(account.openingBalanceCents ?? Number(account.openingBalance || 0) * 100),
    openingBalanceSet: account.openingBalanceSet === true,
    activityCount: Number(account.activityCount ?? account.cashActivityCount ?? 0),
    lastEventId: account.lastEventId || "",
    updatedAt: serverTimestamp(),
    ...changes,
  };
}

export async function recordCashPayment(db, {
  uid, groupId, personId, month, amount, note = "",
}) {
  if (!/^\d{4}-(0[1-9]|1[0-2])$/.test(month) || typeof note !== "string" || note.length > 500) {
    throw new Error("Podaci o uplati nisu ispravni.");
  }
  const amountCents = toCents(amount);
  const paymentRef = doc(db, "groups", groupId, "monthlyPayments", month, "payments", personId);
  const eventRef = doc(collection(db, "cashLedger"));

  return runTransaction(db, async (transaction) => {
    const previousPayment = await transaction.get(paymentRef);
    const previous = previousPayment.exists() ? previousPayment.data() : null;
    const collectorUid = previous
      ? previous.cashCollectorUid || previous.updatedBy || previous.recordedBy || uid
      : uid;
    const accountRef = doc(db, "cashAccounts", collectorUid);
    const accountSnapshot = await transaction.get(accountRef);
    const account = accountSnapshot.exists() ? accountSnapshot.data() : {};

    if (previous && account.pendingHandoverId) {
      throw new Error("Ne možete mijenjati postojeću uplatu dok predaja čeka potvrdu blagajne.");
    }

    const previousCents = previous
      ? Number.isInteger(previous.cashTrackedCents)
        ? previous.cashTrackedCents
        : Math.round(Number(previous.amount || 0) * 100)
      : 0;
    const deltaCents = amountCents - previousCents;
    const balanceAfterCents = normalizedAccount(account).availableCents + deltaCents;
    const eventId = eventRef.id;

    transaction.set(paymentRef, {
      month,
      groupId,
      personId,
      amount: amountCents / 100,
      amountCents,
      cashTrackedCents: amountCents,
      cashCollectorUid: collectorUid,
      recordedBy: previous?.recordedBy || previous?.updatedBy || uid,
      paidAt: serverTimestamp(),
      note: note.trim(),
      updatedBy: uid,
      updatedAt: serverTimestamp(),
      cashEventId: eventId,
      ...(!previous ? { createdAt: serverTimestamp() } : {}),
    }, { merge: true });

    transaction.set(accountRef, normalizedAccount(account, {
      availableCents: balanceAfterCents,
      activityCount: Number(account.activityCount ?? account.cashActivityCount ?? 0) + 1,
      lastEventId: eventId,
    }));
    transaction.set(eventRef, {
      type: previous ? "payment_adjustment" : "payment_collection",
      uid: collectorUid,
      actorUid: uid,
      deltaCents,
      balanceAfterCents,
      groupId,
      personId,
      month,
      note: note.trim(),
      createdAt: serverTimestamp(),
    });

    return { amount: amountCents / 100, availableAmount: balanceAfterCents / 100 };
  });
}

export async function requestCashHandover(db, { uid }) {
  const accountRef = doc(db, "cashAccounts", uid);
  const profileRef = doc(db, "users", uid);
  const handoverRef = doc(collection(db, "cashHandovers"));
  const eventRef = doc(collection(db, "cashLedger"));

  return runTransaction(db, async (transaction) => {
    const [accountSnapshot, profileSnapshot] = await Promise.all([
      transaction.get(accountRef),
      transaction.get(profileRef),
    ]);
    const account = accountSnapshot.exists() ? accountSnapshot.data() : {};
    if (!profileSnapshot.exists() || profileSnapshot.get("role") === "cashier") {
      throw new Error("Ovaj nalog ne može predati trenersku gotovinu.");
    }
    if (account.pendingHandoverId || normalizedAccount(account).pendingCents !== 0) {
      throw new Error("Već postoji predaja koja čeka potvrdu blagajne.");
    }
    const expectedCents = normalizedAccount(account).availableCents;
    if (!Number.isInteger(expectedCents) || expectedCents <= 0) {
      throw new Error("Nema raspoloživog pozitivnog iznosa za predaju.");
    }
    const eventId = eventRef.id;

    transaction.set(handoverRef, {
      trainerUid: uid,
      trainerName: profileSnapshot.get("name") || profileSnapshot.get("email") || "Trener",
      expectedCents,
      receivedCents: null,
      status: "pending",
      note: "",
      requestEventId: eventId,
      createdAt: serverTimestamp(),
    });
    transaction.set(accountRef, normalizedAccount(account, {
      pendingCents: expectedCents,
      pendingHandoverId: handoverRef.id,
      lastEventId: eventId,
    }));
    transaction.set(eventRef, {
      type: "handover_requested",
      uid,
      actorUid: uid,
      deltaCents: 0,
      balanceAfterCents: expectedCents,
      handoverId: handoverRef.id,
      reservedCents: expectedCents,
      createdAt: serverTimestamp(),
    });
    return handoverRef.id;
  });
}

export async function confirmCashHandover(db, {
  uid, role, handoverId, receivedAmount, note = "",
}) {
  const receivedCents = toCents(receivedAmount, { allowZero: true });
  if (typeof note !== "string" || note.length > 1000) throw new Error("Napomena nije ispravna.");
  const handoverRef = doc(db, "cashHandovers", handoverId);
  const discrepancyRef = doc(db, "cashDiscrepancies", handoverId);
  const cashierAccountRef = doc(db, "cashAccounts", uid);
  const cashierEventRef = doc(collection(db, "cashLedger"));
  const trainerEventRef = doc(collection(db, "cashLedger"));

  return runTransaction(db, async (transaction) => {
    const handoverSnapshot = await transaction.get(handoverRef);
    if (!handoverSnapshot.exists() || handoverSnapshot.get("status") !== "pending") {
      throw new Error("Predaja ne postoji ili je već obrađena.");
    }
    const handover = handoverSnapshot.data();
    if (handover.trainerUid === uid) throw new Error("Ne možete potvrditi vlastitu predaju.");
    const trainerAccountRef = doc(db, "cashAccounts", handover.trainerUid);
    const [trainerSnapshot, cashierSnapshot, discrepancySnapshot] = await Promise.all([
      transaction.get(trainerAccountRef),
      transaction.get(cashierAccountRef),
      transaction.get(discrepancyRef),
    ]);
    const trainer = trainerSnapshot.exists() ? trainerSnapshot.data() : {};
    const cashier = cashierSnapshot.exists() ? cashierSnapshot.data() : {};
    const expectedCents = Number(handover.expectedCents ?? Number(handover.expectedAmount || 0) * 100);
    const differenceCents = expectedCents - receivedCents;
    if (differenceCents !== 0 && !note.trim()) {
      throw new Error("Za razliku u iznosu obavezno unesite napomenu.");
    }
    if (discrepancySnapshot.exists() || trainer.pendingHandoverId !== handoverId ||
        normalizedAccount(trainer).pendingCents !== expectedCents ||
        normalizedAccount(trainer).availableCents < expectedCents) {
      throw new Error("Stanje predaje nije ispravno ili je već razriješeno.");
    }

    const trainerBalance = normalizedAccount(trainer).availableCents - expectedCents;
    const cashierBalance = normalizedAccount(cashier).availableCents + receivedCents;
    const trainerEventId = trainerEventRef.id;
    const cashierEventId = cashierEventRef.id;
    transaction.update(handoverRef, {
      status: "confirmed",
      receivedCents,
      discrepancyCents: differenceCents,
      note: note.trim(),
      confirmedBy: uid,
      confirmedRole: role,
      confirmedAt: serverTimestamp(),
      trainerEventId,
      cashierEventId,
    });
    transaction.set(trainerAccountRef, normalizedAccount(trainer, {
      availableCents: trainerBalance,
      pendingCents: 0,
      pendingHandoverId: null,
      activityCount: Number(trainer.activityCount ?? trainer.cashActivityCount ?? 0) + 1,
      lastEventId: trainerEventId,
    }));
    transaction.set(cashierAccountRef, normalizedAccount(cashier, {
      availableCents: cashierBalance,
      activityCount: Number(cashier.activityCount ?? cashier.cashActivityCount ?? 0) + 1,
      lastEventId: cashierEventId,
    }));
    transaction.set(trainerEventRef, {
      type: "handover_confirmed_out",
      uid: handover.trainerUid,
      actorUid: uid,
      deltaCents: -expectedCents,
      balanceAfterCents: trainerBalance,
      handoverId,
      createdAt: serverTimestamp(),
    });
    transaction.set(cashierEventRef, {
      type: "handover_confirmed_in",
      uid,
      actorUid: uid,
      deltaCents: receivedCents,
      balanceAfterCents: cashierBalance,
      handoverId,
      createdAt: serverTimestamp(),
    });
    if (differenceCents !== 0) {
      transaction.set(discrepancyRef, {
        handoverId,
        trainerUid: handover.trainerUid,
        trainerName: handover.trainerName,
        expectedCents,
        receivedCents,
        differenceCents,
        direction: differenceCents > 0 ? "shortage" : "surplus",
        settledCents: 0,
        remainingCents: Math.max(differenceCents, 0),
        note: note.trim(),
        status: "open",
        createdAt: serverTimestamp(),
      });
    }
    return { receivedAmount: receivedCents / 100, cashierBalance: cashierBalance / 100 };
  });
}

export async function rejectCashHandover(db, { uid, handoverId, note }) {
  if (typeof note !== "string" || !note.trim() || note.length > 1000) {
    throw new Error("Unesite razlog odbijanja.");
  }
  const handoverRef = doc(db, "cashHandovers", handoverId);
  const eventRef = doc(collection(db, "cashLedger"));

  return runTransaction(db, async (transaction) => {
    const handoverSnapshot = await transaction.get(handoverRef);
    if (!handoverSnapshot.exists() || handoverSnapshot.get("status") !== "pending") {
      throw new Error("Predaja ne postoji ili je već obrađena.");
    }
    const handover = handoverSnapshot.data();
    const accountRef = doc(db, "cashAccounts", handover.trainerUid);
    const accountSnapshot = await transaction.get(accountRef);
    const account = accountSnapshot.exists() ? accountSnapshot.data() : {};
    if (account.pendingHandoverId !== handoverId) throw new Error("Stanje predaje nije ispravno.");
    const eventId = eventRef.id;
    transaction.update(handoverRef, {
      status: "rejected",
      note: note.trim(),
      rejectedBy: uid,
      rejectedAt: serverTimestamp(),
      decisionEventId: eventId,
    });
    transaction.set(accountRef, normalizedAccount(account, {
      pendingCents: 0,
      pendingHandoverId: null,
      lastEventId: eventId,
    }));
    transaction.set(eventRef, {
      type: "handover_rejected",
      uid: handover.trainerUid,
      actorUid: uid,
      deltaCents: 0,
      balanceAfterCents: normalizedAccount(account).availableCents,
      handoverId,
      note: note.trim(),
      createdAt: serverTimestamp(),
    });
  });
}

export async function settleCashDiscrepancy(db, {
  uid, handoverId, amount, note = "",
}) {
  const amountCents = toCents(amount);
  if (typeof note !== "string" || !note.trim() || note.length > 1000) {
    throw new Error("Unesite napomenu za naknadnu predaju.");
  }
  const discrepancyRef = doc(db, "cashDiscrepancies", handoverId);
  const accountRef = doc(db, "cashAccounts", uid);
  const eventRef = doc(collection(db, "cashLedger"));

  return runTransaction(db, async (transaction) => {
    const [discrepancySnapshot, accountSnapshot] = await Promise.all([
      transaction.get(discrepancyRef),
      transaction.get(accountRef),
    ]);
    if (!discrepancySnapshot.exists() || discrepancySnapshot.get("status") !== "open" ||
        discrepancySnapshot.get("direction") !== "shortage") {
      throw new Error("Otvoren manjak nije pronađen.");
    }

    const discrepancy = discrepancySnapshot.data();
    const settledCents = Number(discrepancy.settledCents || 0);
    const remainingCents = Number(
      discrepancy.remainingCents ?? Math.max(Number(discrepancy.differenceCents || 0) - settledCents, 0),
    );
    if (!Number.isInteger(remainingCents) || remainingCents <= 0 || amountCents > remainingCents) {
      throw new Error("Iznos je veći od preostalog manjka.");
    }

    const account = accountSnapshot.exists() ? accountSnapshot.data() : {};
    const balanceAfterCents = normalizedAccount(account).availableCents + amountCents;
    const newSettledCents = settledCents + amountCents;
    const newRemainingCents = remainingCents - amountCents;
    const eventId = eventRef.id;
    const fullySettled = newRemainingCents === 0;

    transaction.update(discrepancyRef, {
      settledCents: newSettledCents,
      remainingCents: newRemainingCents,
      lastSettlementEventId: eventId,
      lastSettlementBy: uid,
      lastSettlementAt: serverTimestamp(),
      lastSettlementNote: note.trim(),
      ...(fullySettled ? {
        status: "resolved",
        resolutionNote: note.trim(),
        resolvedBy: uid,
        resolvedAt: serverTimestamp(),
      } : {}),
    });
    transaction.set(accountRef, normalizedAccount(account, {
      availableCents: balanceAfterCents,
      activityCount: Number(account.activityCount ?? account.cashActivityCount ?? 0) + 1,
      lastEventId: eventId,
    }));
    transaction.set(eventRef, {
      type: "discrepancy_settlement",
      uid,
      actorUid: uid,
      deltaCents: amountCents,
      balanceAfterCents,
      discrepancyId: handoverId,
      note: note.trim(),
      createdAt: serverTimestamp(),
    });
    return { remainingAmount: newRemainingCents / 100, fullySettled };
  });
}

export async function resolveCashDiscrepancy(db, { uid, handoverId, resolutionNote }) {
  if (typeof resolutionNote !== "string" || !resolutionNote.trim() || resolutionNote.length > 1000) {
    throw new Error("Unesite napomenu o razrješenju razlike.");
  }
  await runTransaction(db, async (transaction) => {
    const discrepancyRef = doc(db, "cashDiscrepancies", handoverId);
    const discrepancySnapshot = await transaction.get(discrepancyRef);
    const profileSnapshot = await transaction.get(doc(db, "users", uid));
    if (!discrepancySnapshot.exists() || discrepancySnapshot.get("status") !== "open") {
      throw new Error("Otvorena razlika nije pronađena.");
    }
    const role = profileSnapshot.get("role");
    if (role !== "admin" &&
        !(role === "cashier" && discrepancySnapshot.get("direction") === "surplus")) {
      throw new Error("Blagajna može razriješiti višak; manjak se zatvara nakon predaje ostatka.");
    }
    transaction.update(discrepancyRef, {
      status: "resolved",
      resolutionNote: resolutionNote.trim(),
      resolvedBy: uid,
      resolvedAt: serverTimestamp(),
    });
  });
}

export async function setCashOpeningBalance(db, { actorUid, userId, amount, note }) {
  const amountCents = toCents(amount, { allowZero: true });
  if (typeof note !== "string" || !note.trim() || note.length > 1000) {
    throw new Error("Unesite napomenu za početno stanje.");
  }
  const accountRef = doc(db, "cashAccounts", userId);
  const eventRef = doc(collection(db, "cashLedger"));

  return runTransaction(db, async (transaction) => {
    const accountSnapshot = await transaction.get(accountRef);
    const account = accountSnapshot.exists() ? accountSnapshot.data() : {};
    if (account.openingBalanceSet === true || Number(account.activityCount ?? account.cashActivityCount ?? 0) > 0 ||
        account.pendingHandoverId) {
      throw new Error("Početno stanje je već postavljeno ili je gotovinsko knjiženje počelo.");
    }
    const eventId = eventRef.id;
    transaction.set(accountRef, {
      availableCents: amountCents,
      pendingCents: 0,
      pendingHandoverId: null,
      openingBalanceCents: amountCents,
      openingBalanceSet: true,
      activityCount: 0,
      lastEventId: eventId,
      updatedAt: serverTimestamp(),
    });
    transaction.set(eventRef, {
      type: "opening_balance",
      uid: userId,
      actorUid,
      deltaCents: amountCents,
      balanceAfterCents: amountCents,
      note: note.trim(),
      createdAt: serverTimestamp(),
    });
    return amountCents / 100;
  });
}
