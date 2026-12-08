const {onCall, HttpsError} = require("firebase-functions/v2/https");
const {initializeApp} = require("firebase-admin/app");
const {getAuth} = require("firebase-admin/auth");
const {getFirestore, FieldValue} = require("firebase-admin/firestore");

initializeApp();

exports.createUser = onCall({region: "europe-west1"}, async (request) => {
  if (!request.auth) {
    throw new HttpsError("unauthenticated", "Prijavite se kao administrator.");
  }

  const caller = await getFirestore().collection("users").doc(request.auth.uid).get();
  if (caller.get("role") !== "admin") {
    throw new HttpsError("permission-denied", "Samo administrator može kreirati korisnike.");
  }

  const name = typeof request.data.name === "string" ? request.data.name.trim() : "";
  const email = typeof request.data.email === "string" ? request.data.email.trim().toLowerCase() : "";
  const password = typeof request.data.password === "string" ? request.data.password : "";
  if (!name || !email.includes("@") || password.length < 6) {
    throw new HttpsError("invalid-argument", "Unesite ime, ispravan e-mail i lozinku od najmanje 6 znakova.");
  }

  let created;
  try {
    created = await getAuth().createUser({displayName: name, email, password});
    await getFirestore().collection("users").doc(created.uid).set({
      name,
      email,
      role: "member",
      createdAt: FieldValue.serverTimestamp(),
    });
    return {uid: created.uid};
  } catch (error) {
    if (created) await getAuth().deleteUser(created.uid);
    if (error instanceof HttpsError) throw error;
    if (error.code === "auth/email-already-exists") {
      throw new HttpsError("already-exists", "Korisnik s ovom e-mail adresom već postoji.");
    }
    if (error.code === "auth/invalid-email") {
      throw new HttpsError("invalid-argument", "E-mail adresa nije ispravna.");
    }
    throw new HttpsError("internal", "Korisnički nalog nije kreiran.");
  }
});
