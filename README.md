# Borac — evidencija uplata

Android aplikacija za mjesečnu evidenciju uplata uz korisničke naloge, grupe i prava pristupa.

## Funkcionalnosti

- Administrator kreira grupe i pri kreiranju dodjeljuje najmanje jednog trenera.
- Administrator može promijeniti naziv grupe, upravljati trenerima i obrisati grupu, uključujući njenu djecu i evidencije uplata.
- Treneri mogu evidentirati uplate i dodavati djecu, ali ne mogu brisati postojeću djecu.
- Treneri mogu mijenjati ime i mjesečnu cijenu djeteta, ali ne mogu brisati djecu.
- Samo administrator može brisati djecu.
- Web administratorski portal omogućava upravljanje grupama, trenerima, korisničkim pravima, djecom i mjesečnim uplatama.
- Osobe se vode unutar grupe i imaju podesiv mjesečni iznos.
- Korisniku se za svaku grupu zasebno dodjeljuju prava **Samo pregled**, **Unos uplata** i/ili **PDF izvještaj**.
- Uplata se vodi za izabrani mjesec, uz datum, iznos i napomenu; ovlašteni korisnik može ispraviti evidenciju.
- Korisnik s pravom izvještaja može sačuvati PDF spisak osoba bez evidentirane uplate za izabranu grupu i mjesec.
- Korisnik može zatražiti reset lozinke na e-mail.
- Firestore pravila provode prava pristupa na serveru, ne samo u interfejsu aplikacije.
- Podaci grupa, osoba i mjeseci keširaju se tokom sesije; ručno osvježavanje preuzima samo trenutno otvorenu grupu i mjesec.
- Demo režim prikazuje probne podatke i omogućava isprobavanje ekrana i unosa bez čitanja ili pisanja u Firebase.

## Demo režim

Na početnom ekranu izaberite **Isprobaj demo bez Firebase-a**. Otvoriće se lokalni primjer s grupama, osobama, postojećim uplatama i administratorskim opcijama. Promjene u demo režimu ostaju samo u memoriji aplikacije i nestaju nakon zatvaranja aplikacije; one se nikad ne šalju u Firestore.

## Firebase postavljanje

1. Napravite Firebase projekat i dodajte Android aplikaciju s package name-om `ba.borac.uplate`.
2. Preuzmite `google-services.json`; APK ima početni ekran za uvoz ove datoteke nakon instalacije, tako da konfiguracija nije ugrađena u APK.
3. U Firebase Authentication uključite prijavu putem e-maila i lozinke.
4. Kreirajte Cloud Firestore bazu.
5. Nakon povezivanja aplikacije, napravite početnog administratora u Authentication konzoli. Zatim u Firestore konzoli napravite dokument `users/{UID}` (UID kopirajte iz Authentication) s poljima:

   ```json
   {
     "name": "Administrator",
     "email": "admin@example.com",
     "role": "admin"
   }
   ```

6. Instalirajte Firebase CLI, prijavite se i iz korijena projekta postavite funkciju i pravila:

   ```powershell
   firebase deploy --only functions,firestore:rules
   ```

   Cloud Function `createUser` kreira dodatne naloge; nikad ne stavljajte Firebase Admin credentials u Android aplikaciju.

7. Instalirajte APK, uvezite `google-services.json` i prijavite se administratorskim nalogom.

Firebase Android konfiguracija je javna klijentska konfiguracija, a ne administratorski ključ. Nikad ne stavljajte service-account JSON u aplikaciju ili APK.

Za grupe koje su postojale prije uvođenja trenera, administrator treba otvoriti **Uredi** i izabrati najmanje jednog trenera. Nove grupe se ne mogu sačuvati bez dodijeljenog trenera. Nakon izmjene postavite ažurirana Firestore pravila naredbom `firebase deploy --only firestore:rules`.

## Web portal administratora

1. U istom Firebase projektu dodajte **Web app** u Project settings i sačuvajte prikazani Firebase config JSON.
2. Iz korijena projekta instalirajte zavisnosti i napravite portal:

   ```powershell
   npm --prefix admin-web install
   npm --prefix admin-web run build
   ```

3. Iz korijena projekta povežite Firebase CLI s projektom (`firebase use --add`) i postavite hosting, funkciju i pravila:

   ```powershell
   firebase deploy --only hosting,functions,firestore:rules
   ```

4. Otvorite Hosting URL, zalijepite Web config JSON i prijavite se administratorskim nalogom.

Portal odbija naloge koji nemaju `role: "admin"`; pristup podacima dodatno ograničavaju Firestore pravila. Kreiranje korisnika u portalu koristi Cloud Function `createUser`.

### Objavljivanje portala putem GitHub Pages

1. Napravite GitHub repozitorij i postavite ovaj projekat na granu `main`.
2. U GitHub repozitoriju otvorite **Settings → Pages** i kao izvor izaberite **GitHub Actions**.
3. Workflow `.github/workflows/deploy-admin-web.yml` automatski izgradi i objavi portal na svaki push na `main`. URL će biti oblika `https://korisnik.github.io/naziv-repozitorija/`.
4. U Firebase Authentication postavkama dodajte `korisnik.github.io` u **Authorized domains**. Na objavljenoj stranici jednom zalijepite Firebase Web config i prijavite se administratorskim nalogom.
5. Firestore pravila i Cloud Function nisu hostovani na GitHubu; postavite ih iz lokalnog projekta:

   ```powershell
   firebase deploy --only functions,firestore:rules
   ```

GitHub Pages hostuje samo javni klijentski portal. Firebase Web config nije tajna i čuva se u pregledniku; nikad ne stavljajte service-account JSON ili administratorske ključeve u repozitorij. Podaci ostaju u Firebase-u, a Firestore pravila provjeravaju administratorska prava.

## Struktura podataka

- `users/{uid}`: korisnički profil i uloga.
- `users/{uid}/assignments/{groupId}`: naziv dodijeljene grupe i prava `canRecord` / `canReport`.
- `groups/{groupId}`: grupa, naziv i lista ID-jeva trenera (`coachIds`).
- `groups/{groupId}/people/{personId}`: osoba i trenutni mjesečni iznos.
- `groups/{groupId}/monthlyPayments/{YYYY-MM}/payments/{personId}`: mjesečna uplata; aplikacija učitava uplate za mjesec jednim upitom, umjesto pojedinačnim čitanjem svakog člana.

Ako su uplate već upisane u staru putanju `groups/{groupId}/people/{personId}/payments/{YYYY-MM}`, potrebno ih je jednokratno migrirati u novu strukturu prije korištenja ove verzije.

PDF se pravi na uređaju od trenutno učitanih podataka i korisnik bira gdje da ga sačuva. Prije izvoza osvježite grupu ako su drugi korisnici nedavno unosili uplate. Izvoz sam po sebi ne čita dodatne podatke iz Firestore-a.

Početna lozinka se unosi prilikom kreiranja naloga. Korisnik je može promijeniti preko opcije „Zaboravljena lozinka?“ na ekranu prijave.
