# Borac — evidencija uplata

Android aplikacija za mjesečnu evidenciju uplata uz korisničke naloge, grupe i prava pristupa.

## Funkcionalnosti

- Administrator kreira grupe i pri kreiranju dodjeljuje najmanje jednog trenera.
- Administrator može promijeniti naziv grupe, upravljati trenerima i obrisati grupu, uključujući njenu djecu i evidencije uplata.
- Treneri mogu evidentirati uplate i dodavati djecu, ali ne mogu brisati postojeću djecu.
- Administrator može brisati pojedinačne mjesečne uplate, djecu sa svim njihovim uplatama, grupe sa sadržajem, korisničke Firestore profile i gotovinske zapise.
- Brisanje korisničkog profila ne briše Firebase Authentication nalog. Gotovinski dnevnik i stanja blagajne ostaju sačuvani radi revizije; predaja na čekanju se prvo odbija da bi se oslobodila rezervisana gotovina.
- Treneri mogu mijenjati ime i mjesečnu cijenu djeteta, ali ne mogu brisati djecu ili uplate.
- Blagajna ima pristup svim grupama samo za pregled i može se prijaviti u Android aplikaciju i web portal.
- Trener vidi gotovinu evidentiranu kod sebe i može zatražiti predaju cjelokupnog raspoloživog iznosa blagajni.
- Blagajna potvrđuje predaju prema stvarno primljenom iznosu; primljeni novac odmah se knjiži, a manjak ili višak se bilježi uz napomenu.
- Trener u Android aplikaciji vidi otvoreni manjak ili višak ispod gotovine kod sebe. Blagajna može evidentirati djelimične naknadne predaje manjka; svaki primljeni dio ulazi u blagajnu, a manjak se zatvara kada je u cijelosti izmiren. Višak blagajna može razriješiti uz napomenu.
- Web portal omogućava administratoru upravljanje grupama, korisnicima, pravima, početnim gotovinskim stanjima i predajama; blagajna može potvrđivati predaje i razriješiti višak, uz pregled grupa samo za čitanje.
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

6. Prvo pripremite i provjerite ažurirani APK i web portal, ali sačekajte s njihovim puštanjem korisnicima. U dogovorenom terminu privremeno zaustavite evidentiranje uplata, ažurirajte sve Android uređaje, objavite web portal, pa kao posljednji korak postavite nova pravila:

   ```powershell
   firebase deploy --only firestore:rules
   ```

   **Redoslijed je važan:** stare verzije ne mogu evidentirati uplate nakon promjene pravila, a nove verzije zahtijevaju nova pravila. Nemojte evidentirati uplate između instalacije ažurirane aplikacije i objave pravila; nastavite tek kada se pravila uspješno objave na Firebase.

Firebase Android konfiguracija je javna klijentska konfiguracija, a ne administratorski ključ. Nikad ne stavljajte service-account JSON u aplikaciju ili APK.

Za grupe koje su postojale prije uvođenja trenera, administrator treba otvoriti **Uredi** i izabrati najmanje jednog trenera. Nove grupe se ne mogu sačuvati bez dodijeljenog trenera. Nakon izmjene postavite ažurirana Firestore pravila naredbom `firebase deploy --only firestore:rules`.

### Dodavanje korisničkih naloga bez Cloud Functions

1. U Firebase konzoli otvorite **Authentication → Users → Add user** i napravite e-mail/lozinka nalog.
2. Kopirajte njegov **UID**.
3. U Android aplikaciji ili web portalu kao administratoru izaberite **Dodaj Auth nalog**, pa unesite UID, ime i e-mail. Aplikacija kreira samo Firestore profil; lozinka se ne unosi u nju.
4. Dodijelite korisniku grupe i prava. Korisnički nalog i profil moraju imati isti UID.

Reset lozinke i dalje ide kroz Firebase Authentication e-mail. Ova postavka ne koristi Cloud Functions niti zahtijeva Blaze plan; Firestore i Authentication potrošnja ostaje pod Spark kvotama.

## Web portal administratora

1. U istom Firebase projektu dodajte **Web app** u Project settings i sačuvajte prikazani Firebase config JSON.
2. Iz korijena projekta instalirajte zavisnosti i napravite portal:

   ```powershell
   npm --prefix admin-web install
   npm --prefix admin-web run build
   ```

3. Pripremite hosting izgradnju, ali nemojte je još objaviti. Tokom dogovorenog prekida rada ažurirajte sve Android uređaje, objavite portal i odmah zatim nova Firestore pravila:

   ```powershell
   npm --prefix admin-web run build
   firebase deploy --only hosting
   firebase deploy --only firestore:rules
   ```

4. Otvorite Hosting URL, zalijepite Web config JSON i prijavite se administratorskim ili blagajničkim nalogom.

Portal omogućava administratoru upravljanje podacima i korisnicima; blagajna ima pregled grupa i može potvrđivati predaje, djelimično izmirivati manjak i razriješiti višak uz napomenu. Pristup i transakcije provjeravaju Firestore pravila. Kreiranje profila se radi za prethodno kreiran Auth nalog.

### Uvođenje blagajne

1. U portalu dodijelite korisniku pristup svim grupama samo za pregled i postavite mu ulogu **Blagajna**.
2. Prije prvog evidentiranja novog gotovinskog prometa, administrator jednom unosi fizički iznos koji svaki trener već drži kao početno stanje. Početno stanje se poslije ne može mijenjati.
3. Trener šalje predaju iz Android aplikacije. Blagajna potvrđuje stvarno primljeni iznos, a za manjak ili višak obavezno unosi napomenu.
4. Ako trener naknadno donese dio manjka, blagajna evidentira taj dio kroz otvorenu razliku. Primljeni iznos se odmah knjiži u blagajnu, a preostali dug ostaje otvoren za narednu predaju. Blagajna razrješava višak unosom napomene.
5. Nove grupe automatski dobijaju blagajnički pristup samo za pregled.

Uplate i predaje se izvršavaju atomskim Firestore transakcijama, a Firestore pravila provjeravaju svaku promjenu. Projekat ne koristi Cloud Functions i ne zahtijeva Blaze plan.

Za lokalnu provjeru pravila i transakcija pokrenite:

```powershell
npm --prefix admin-web install
npm --prefix admin-web run test:rules
```

Testovi koriste lokalni Firestore Emulator i ne povezuju se sa stvarnim projektom.

### Objavljivanje portala putem GitHub Pages

1. Napravite GitHub repozitorij i postavite ovaj projekat na granu `main`.
2. U GitHub repozitoriju otvorite **Settings → Pages** i kao izvor izaberite **GitHub Actions**.
3. Workflow `.github/workflows/deploy-admin-web.yml` automatski izgradi i objavi portal na svaki push na `main`. URL će biti oblika `https://korisnik.github.io/naziv-repozitorija/`.
4. U Firebase Authentication postavkama dodajte `korisnik.github.io` u **Authorized domains**. Na objavljenoj stranici jednom zalijepite Firebase Web config i prijavite se administratorskim nalogom.
5. Tokom dogovorenog prekida rada ažurirajte sve Android uređaje. Zatim push-ujte portal; kada ga GitHub Actions objavi, odmah postavite Firestore pravila iz lokalnog projekta. Uplate se mogu nastaviti nakon uspješnog objavljivanja pravila:

   ```powershell
   firebase deploy --only firestore:rules
   ```

GitHub Pages hostuje samo javni klijentski portal. Firebase Web config nije tajna i čuva se u pregledniku; nikad ne stavljajte service-account JSON ili administratorske ključeve u repozitorij. Podaci ostaju u Firebase-u, a Firestore pravila provjeravaju administratorska prava.

## Struktura podataka

- `users/{uid}`: korisnički profil i uloga.
- `users/{uid}/assignments/{groupId}`: naziv dodijeljene grupe i prava `canRecord` / `canReport`.
- `groups/{groupId}`: grupa, naziv i lista ID-jeva trenera (`coachIds`).
- `groups/{groupId}/people/{personId}`: osoba i trenutni mjesečni iznos.
- `groups/{groupId}/monthlyPayments/{YYYY-MM}/payments/{personId}`: mjesečna uplata; aplikacija učitava uplate za mjesec jednim upitom, umjesto pojedinačnim čitanjem svakog člana.
- `cashAccounts/{uid}`: sažetak gotovine u centima kod trenera ili blagajne.
- `cashHandovers/{handoverId}`: zahtjevi za predaju i njihova potvrda ili odbijanje.
- `cashDiscrepancies/{handoverId}`: otvorene i razriješene razlike u centima između očekivanog i primljenog iznosa.
- `cashLedger/{entryId}`: nepromjenjivi zapisi uplata, korekcija i predaja; iznosi se vode u centima.

Ako su uplate već upisane u staru putanju `groups/{groupId}/people/{personId}/payments/{YYYY-MM}`, potrebno ih je jednokratno migrirati u novu strukturu prije korištenja ove verzije.

PDF se pravi na uređaju od trenutno učitanih podataka i korisnik bira gdje da ga sačuva. Prije izvoza osvježite grupu ako su drugi korisnici nedavno unosili uplate. Izvoz sam po sebi ne čita dodatne podatke iz Firestore-a.

Početna lozinka se unosi prilikom kreiranja naloga. Korisnik je može promijeniti preko opcije „Zaboravljena lozinka?“ na ekranu prijave.
