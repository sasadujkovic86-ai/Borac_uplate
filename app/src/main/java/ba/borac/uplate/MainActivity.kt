package ba.borac.uplate

import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.DocumentSnapshot
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.time.YearMonth
import org.json.JSONObject

private const val ANDROID_PACKAGE_NAME = "ba.borac.uplate"
private val MonthLabelFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", Locale("bs", "BA"))

private val BoracColorScheme = lightColorScheme(
    primary = Color(0xFF124B8A),
    onPrimary = Color.White,
    secondary = Color(0xFFC62828),
    onSecondary = Color.White,
    background = Color(0xFFF5F7FA),
    onBackground = Color(0xFF172033),
    surface = Color.White,
    onSurface = Color(0xFF172033),
    surfaceVariant = Color(0xFFEAF0F6),
    onSurfaceVariant = Color(0xFF4D596B),
    error = Color(0xFFB3261E),
    onError = Color.White,
    outline = Color(0xFFB8C2D0)
)

data class AppUser(val id: String, val name: String, val email: String, val role: String)
data class Group(val id: String, val name: String, val coachIds: Set<String> = emptySet())
data class Person(val id: String, val name: String, val monthlyAmount: Double, val active: Boolean)
data class Payment(val amount: Double, val paidAt: Long, val note: String)
data class Assignment(val groupId: String, val groupName: String, val canRecord: Boolean, val canReport: Boolean)
data class CashAccount(
    val availableAmount: Double = 0.0,
    val pendingAmount: Double = 0.0,
    val pendingHandoverId: String? = null
) {
    val availableToHandOver: Double get() = (availableAmount - pendingAmount).coerceAtLeast(0.0)
}
data class CashHandover(
    val id: String,
    val trainerUid: String,
    val trainerName: String,
    val expectedAmount: Double,
    val createdAt: Long,
    val note: String
)
data class CashDiscrepancy(
    val id: String,
    val trainerName: String,
    val expectedAmount: Double,
    val receivedAmount: Double,
    val differenceAmount: Double,
    val note: String,
    val direction: String,
    val settledAmount: Double,
    val remainingAmount: Double
)
data class CashPaymentResult(val payment: Payment, val availableAmount: Double)
data class FirebaseConfig(
    val apiKey: String,
    val firebaseAppId: String,
    val projectId: String,
    val senderId: String,
    val storageBucket: String
)
data class GroupAccess(
    val groups: List<Group>,
    val writableGroups: Set<String>,
    val reportableGroups: Set<String>
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = BoracColorScheme) { BoracApp() } }
    }
}

@Composable
private fun BoracLogo(modifier: Modifier = Modifier) {
    Image(
        painter = painterResource(R.drawable.borac_logo),
        contentDescription = "RK Borac",
        contentScale = ContentScale.Fit,
        modifier = modifier
    )
}

private object Data {
    private lateinit var db: FirebaseFirestore
    private lateinit var auth: FirebaseAuth

    fun connect(app: FirebaseApp) {
        db = FirebaseFirestore.getInstance(app)
        auth = FirebaseAuth.getInstance(app)
    }

    suspend fun profile(uid: String): AppUser {
        val snapshot = db.collection("users").document(uid).get().await()
        return AppUser(
            uid,
            snapshot.getString("name").orEmpty(),
            snapshot.getString("email").orEmpty(),
            snapshot.getString("role").orEmpty()
        )
    }

    suspend fun groupAccess(user: AppUser): GroupAccess {
        if (user.role == "admin") {
            val groups = db.collection("groups").get().await().documents
                .map {
                    Group(
                        it.id,
                        it.getString("name").orEmpty(),
                        it.get("coachIds").asStringSet()
                    )
                }
                .sortedBy { it.name.lowercase() }
            val groupIds = groups.map { it.id }.toSet()
            return GroupAccess(groups, groupIds, groupIds)
        }

        val assignments = db.collection("users").document(user.id).collection("assignments")
            .get().await().documents
        val legacyGroupNames = if (assignments.any { it.getString("groupName").isNullOrBlank() }) {
            db.collection("groups").get().await().documents.associate { it.id to it.getString("name").orEmpty() }
        } else {
            emptyMap()
        }
        val groups = assignments.mapNotNull { assignment ->
            val name = assignment.getString("groupName")?.takeIf { it.isNotBlank() }
                ?: legacyGroupNames[assignment.id]
            name?.let {
                Group(
                    assignment.id,
                    it,
                    if (assignment.getBoolean("canRecord") == true) setOf(user.id) else emptySet()
                )
            }
        }.sortedBy { it.name.lowercase() }
        val writableGroups = assignments.filter { it.getBoolean("canRecord") == true }.map { it.id }.toSet()
        val reportableGroups = assignments.filter { it.getBoolean("canReport") == true }.map { it.id }.toSet()
        return GroupAccess(groups, writableGroups, reportableGroups)
    }

    suspend fun people(groupId: String): List<Person> =
        db.collection("groups").document(groupId).collection("people").get().await()
            .documents.map {
                Person(
                    it.id,
                    it.getString("name").orEmpty(),
                    it.getDouble("monthlyAmount") ?: 0.0,
                    it.getBoolean("active") ?: true
                )
            }.filter { it.active }.sortedBy { it.name.lowercase() }

    suspend fun payments(groupId: String, month: String): Map<String, Payment> =
        db.collection("groups").document(groupId).collection("monthlyPayments").document(month)
            .collection("payments").get().await().documents.associate { doc ->
                doc.id to Payment(
                    doc.getDouble("amount") ?: 0.0,
                    doc.getTimestamp("paidAt")?.toDate()?.time ?: 0L,
                    doc.getString("note").orEmpty()
                )
            }

    suspend fun savePayment(
        groupId: String,
        personId: String,
        month: String,
        amount: Double,
        note: String
    ): CashPaymentResult {
        val amountCents = amount.toCents()
        require(amountCents > 0 && note.length <= 500) { "Podaci o uplati nisu ispravni." }
        require(Regex("^\\d{4}-(0[1-9]|1[0-2])$").matches(month)) { "Izabrani mjesec nije ispravan." }
        val uid = auth.currentUser?.uid ?: throw IllegalStateException("Korisnik nije prijavljen.")
        val paymentRef = db.collection("groups").document(groupId)
            .collection("monthlyPayments").document(month).collection("payments").document(personId)
        val eventRef = db.collection("cashLedger").document()
        return db.runTransaction { transaction ->
            val previousSnapshot = transaction.get(paymentRef)
            val previous = previousSnapshot.takeIf { it.exists() }
            val collectorUid = previous?.getString("cashCollectorUid")
                ?: previous?.getString("updatedBy")
                ?: previous?.getString("recordedBy")
                ?: uid
            val accountRef = db.collection("cashAccounts").document(collectorUid)
            val accountSnapshot = transaction.get(accountRef)
            if (previous != null && accountSnapshot.getString("pendingHandoverId") != null) {
                throw IllegalStateException("Ne možete mijenjati postojeću uplatu dok predaja čeka potvrdu blagajne.")
            }
            val previousCents = if (previous == null) 0L else {
                (previous.get("cashTrackedCents") as? Number)?.toLong()
                    ?: ((previous.getDouble("amount") ?: 0.0) * 100).toLong()
            }
            val deltaCents = amountCents - previousCents
            val availableCents = accountSnapshot.longField("availableCents") + deltaCents
            val accountData = accountData(accountSnapshot).toMutableMap().apply {
                put("availableCents", availableCents)
                put("pendingCents", accountSnapshot.longField("pendingCents"))
                put("pendingHandoverId", accountSnapshot.getString("pendingHandoverId"))
                put("openingBalanceCents", accountSnapshot.longField("openingBalanceCents"))
                put("openingBalanceSet", accountSnapshot.getBoolean("openingBalanceSet") == true)
                put("activityCount", accountSnapshot.longField("activityCount") + 1)
                put("lastEventId", eventRef.id)
                put("updatedAt", FieldValue.serverTimestamp())
            }
            val paymentData = mutableMapOf<String, Any>(
                "month" to month,
                "groupId" to groupId,
                "personId" to personId,
                "amount" to amountCents / 100.0,
                "amountCents" to amountCents,
                "cashTrackedCents" to amountCents,
                "cashCollectorUid" to collectorUid,
                "recordedBy" to (previous?.getString("recordedBy") ?: previous?.getString("updatedBy") ?: uid),
                "paidAt" to FieldValue.serverTimestamp(),
                "note" to note.trim(),
                "updatedBy" to uid,
                "updatedAt" to FieldValue.serverTimestamp(),
                "cashEventId" to eventRef.id
            )
            if (previous == null) paymentData["createdAt"] = FieldValue.serverTimestamp()
            transaction.set(paymentRef, paymentData, SetOptions.merge())
            transaction.set(accountRef, accountData)
            transaction.set(eventRef, mapOf(
                "type" to if (previous == null) "payment_collection" else "payment_adjustment",
                "uid" to collectorUid,
                "actorUid" to uid,
                "deltaCents" to deltaCents,
                "balanceAfterCents" to availableCents,
                "groupId" to groupId,
                "personId" to personId,
                "month" to month,
                "note" to note.trim(),
                "createdAt" to FieldValue.serverTimestamp()
            ))
            CashPaymentResult(Payment(amountCents / 100.0, System.currentTimeMillis(), note), availableCents / 100.0)
        }.await()
    }

    suspend fun cashAccount(uid: String): CashAccount {
        val snapshot = db.collection("cashAccounts").document(uid).get().await()
        return CashAccount(
            availableAmount = snapshot.longField("availableCents") / 100.0,
            pendingAmount = snapshot.longField("pendingCents") / 100.0,
            pendingHandoverId = snapshot.getString("pendingHandoverId")
        )
    }

    suspend fun cashHandovers(): List<CashHandover> =
        db.collection("cashHandovers").whereEqualTo("status", "pending").get().await().documents.map {
            CashHandover(
                id = it.id,
                trainerUid = it.getString("trainerUid").orEmpty(),
                trainerName = it.getString("trainerName").orEmpty(),
                expectedAmount = it.longField("expectedCents") / 100.0,
                createdAt = it.getTimestamp("createdAt")?.toDate()?.time ?: 0L,
                note = it.getString("note").orEmpty()
            )
        }.sortedBy { it.createdAt }

    suspend fun cashDiscrepancies(trainerUid: String? = null): List<CashDiscrepancy> {
        val discrepancies = db.collection("cashDiscrepancies")
            .whereEqualTo("status", "open")
            .let { query -> if (trainerUid == null) query else query.whereEqualTo("trainerUid", trainerUid) }
            .get().await().documents
        return discrepancies.map {
            val differenceCents = it.longField("differenceCents")
            val settledCents = it.longField("settledCents")
            val direction = it.getString("direction") ?: if (differenceCents >= 0) "shortage" else "surplus"
            CashDiscrepancy(
                id = it.id,
                trainerName = it.getString("trainerName").orEmpty(),
                expectedAmount = it.longField("expectedCents") / 100.0,
                receivedAmount = it.longField("receivedCents") / 100.0,
                differenceAmount = differenceCents / 100.0,
                note = it.getString("note").orEmpty(),
                direction = direction,
                settledAmount = settledCents / 100.0,
                remainingAmount = (if (it.contains("remainingCents")) {
                    it.longField("remainingCents")
                } else if (direction == "shortage") {
                    differenceCents - settledCents
                } else 0L).coerceAtLeast(0) / 100.0
            )
        }
    }

    suspend fun requestCashHandover(): String {
        val uid = auth.currentUser?.uid ?: throw IllegalStateException("Korisnik nije prijavljen.")
        val profileRef = db.collection("users").document(uid)
        val accountRef = db.collection("cashAccounts").document(uid)
        val handoverRef = db.collection("cashHandovers").document()
        val eventRef = db.collection("cashLedger").document()
        return db.runTransaction { transaction ->
            val profile = transaction.get(profileRef)
            val account = transaction.get(accountRef)
            if (!profile.exists() || profile.getString("role") != "member") {
                throw IllegalStateException("Ovaj nalog ne može predati trenersku gotovinu.")
            }
            if (account.getString("pendingHandoverId") != null || account.longField("pendingCents") != 0L) {
                throw IllegalStateException("Već postoji predaja koja čeka potvrdu blagajne.")
            }
            val expectedCents = account.longField("availableCents")
            require(expectedCents > 0) { "Nema raspoloživog pozitivnog iznosa za predaju." }
            transaction.set(handoverRef, mapOf(
                "trainerUid" to uid,
                "trainerName" to (profile.getString("name") ?: profile.getString("email") ?: "Trener"),
                "expectedCents" to expectedCents,
                "receivedCents" to null,
                "status" to "pending",
                "note" to "",
                "requestEventId" to eventRef.id,
                "createdAt" to FieldValue.serverTimestamp()
            ))
            val accountData = accountData(account).toMutableMap().apply {
                put("pendingCents", expectedCents)
                put("pendingHandoverId", handoverRef.id)
                put("lastEventId", eventRef.id)
                put("updatedAt", FieldValue.serverTimestamp())
            }
            transaction.set(accountRef, accountData)
            transaction.set(eventRef, mapOf(
                "type" to "handover_requested",
                "uid" to uid,
                "actorUid" to uid,
                "deltaCents" to 0L,
                "balanceAfterCents" to expectedCents,
                "handoverId" to handoverRef.id,
                "reservedCents" to expectedCents,
                "createdAt" to FieldValue.serverTimestamp()
            ))
            handoverRef.id
        }.await()
    }

    suspend fun confirmCashHandover(handoverId: String, receivedAmount: Double, note: String) {
        val uid = auth.currentUser?.uid ?: throw IllegalStateException("Korisnik nije prijavljen.")
        val receivedCents = receivedAmount.toCents(allowZero = true)
        require(note.length <= 1000) { "Napomena je preduga." }
        val handoverRef = db.collection("cashHandovers").document(handoverId)
        val cashierRef = db.collection("cashAccounts").document(uid)
        val discrepancyRef = db.collection("cashDiscrepancies").document(handoverId)
        val cashierEventRef = db.collection("cashLedger").document()
        val trainerEventRef = db.collection("cashLedger").document()
        db.runTransaction { transaction ->
            val handover = transaction.get(handoverRef)
            val actorProfile = transaction.get(db.collection("users").document(uid))
            if (!handover.exists() || handover.getString("status") != "pending") {
                throw IllegalStateException("Predaja ne postoji ili je već obrađena.")
            }
            val role = actorProfile.getString("role")
            if (role != "admin" && role != "cashier") {
                throw IllegalStateException("Samo blagajna ili administrator može potvrditi predaju.")
            }
            val trainerUid = handover.getString("trainerUid")
                ?: throw IllegalStateException("Predaja nema trenera.")
            require(trainerUid != uid) { "Ne možete potvrditi vlastitu predaju." }
            val trainerRef = db.collection("cashAccounts").document(trainerUid)
            val trainer = transaction.get(trainerRef)
            val cashier = transaction.get(cashierRef)
            val discrepancy = transaction.get(discrepancyRef)
            val expectedCents = handover.longField("expectedCents")
            val differenceCents = expectedCents - receivedCents
            if (differenceCents != 0L && note.isBlank()) {
                throw IllegalArgumentException("Za razliku u iznosu obavezno unesite napomenu.")
            }
            if (discrepancy.exists() || trainer.getString("pendingHandoverId") != handoverId ||
                trainer.longField("pendingCents") != expectedCents ||
                trainer.longField("availableCents") < expectedCents) {
                throw IllegalStateException("Stanje predaje nije ispravno ili je već razriješeno.")
            }
            val trainerBalance = trainer.longField("availableCents") - expectedCents
            val cashierBalance = cashier.longField("availableCents") + receivedCents
            transaction.update(handoverRef, mapOf(
                "status" to "confirmed",
                "receivedCents" to receivedCents,
                "discrepancyCents" to differenceCents,
                "note" to note.trim(),
                "confirmedBy" to uid,
                "confirmedRole" to role,
                "confirmedAt" to FieldValue.serverTimestamp(),
                "trainerEventId" to trainerEventRef.id,
                "cashierEventId" to cashierEventRef.id
            ))
            transaction.set(trainerRef, trainerAccountData(trainer, trainerBalance, 0L, null, trainerEventRef.id))
            transaction.set(cashierRef, cashierAccountData(cashier, cashierBalance, cashierEventRef.id))
            transaction.set(trainerEventRef, mapOf(
                "type" to "handover_confirmed_out",
                "uid" to trainerUid,
                "actorUid" to uid,
                "deltaCents" to -expectedCents,
                "balanceAfterCents" to trainerBalance,
                "handoverId" to handoverId,
                "createdAt" to FieldValue.serverTimestamp()
            ))
            transaction.set(cashierEventRef, mapOf(
                "type" to "handover_confirmed_in",
                "uid" to uid,
                "actorUid" to uid,
                "deltaCents" to receivedCents,
                "balanceAfterCents" to cashierBalance,
                "handoverId" to handoverId,
                "createdAt" to FieldValue.serverTimestamp()
            ))
            if (differenceCents != 0L) {
                transaction.set(discrepancyRef, mapOf(
                    "handoverId" to handoverId,
                    "trainerUid" to trainerUid,
                    "trainerName" to (handover.getString("trainerName") ?: "Trener"),
                    "expectedCents" to expectedCents,
                    "receivedCents" to receivedCents,
                    "differenceCents" to differenceCents,
                    "direction" to if (differenceCents > 0) "shortage" else "surplus",
                    "note" to note.trim(),
                    "status" to "open",
                    "createdAt" to FieldValue.serverTimestamp()
                ))
            }
        }.await()
    }

    suspend fun rejectCashHandover(handoverId: String, note: String) {
        require(note.isNotBlank() && note.length <= 1000) { "Unesite razlog odbijanja." }
        val uid = auth.currentUser?.uid ?: throw IllegalStateException("Korisnik nije prijavljen.")
        val handoverRef = db.collection("cashHandovers").document(handoverId)
        val eventRef = db.collection("cashLedger").document()
        db.runTransaction { transaction ->
            val handover = transaction.get(handoverRef)
            val actorProfile = transaction.get(db.collection("users").document(uid))
            if (!handover.exists() || handover.getString("status") != "pending") {
                throw IllegalStateException("Predaja ne postoji ili je već obrađena.")
            }
            val role = actorProfile.getString("role")
            if (role != "admin" && role != "cashier") {
                throw IllegalStateException("Samo blagajna ili administrator može odbiti predaju.")
            }
            val trainerUid = handover.getString("trainerUid")
                ?: throw IllegalStateException("Predaja nema trenera.")
            val accountRef = db.collection("cashAccounts").document(trainerUid)
            val account = transaction.get(accountRef)
            if (account.getString("pendingHandoverId") != handoverId) {
                throw IllegalStateException("Stanje predaje nije ispravno.")
            }
            transaction.update(handoverRef, mapOf(
                "status" to "rejected",
                "note" to note.trim(),
                "rejectedBy" to uid,
                "rejectedAt" to FieldValue.serverTimestamp(),
                "decisionEventId" to eventRef.id
            ))
            transaction.set(accountRef, trainerAccountData(
                account, account.longField("availableCents"), 0L, null, eventRef.id
            ))
            transaction.set(eventRef, mapOf(
                "type" to "handover_rejected",
                "uid" to trainerUid,
                "actorUid" to uid,
                "deltaCents" to 0L,
                "balanceAfterCents" to account.longField("availableCents"),
                "handoverId" to handoverId,
                "note" to note.trim(),
                "createdAt" to FieldValue.serverTimestamp()
            ))
        }.await()
    }

    suspend fun settleCashDiscrepancy(handoverId: String, amount: Double, note: String): Boolean {
        val amountCents = amount.toCents()
        require(amountCents > 0 && note.isNotBlank() && note.length <= 1000) {
            "Unesite ispravan iznos i napomenu za naknadnu predaju."
        }
        val uid = auth.currentUser?.uid ?: throw IllegalStateException("Korisnik nije prijavljen.")
        val discrepancyRef = db.collection("cashDiscrepancies").document(handoverId)
        val accountRef = db.collection("cashAccounts").document(uid)
        val eventRef = db.collection("cashLedger").document()
        return db.runTransaction { transaction ->
            val discrepancy = transaction.get(discrepancyRef)
            val account = transaction.get(accountRef)
            if (!discrepancy.exists() || discrepancy.getString("status") != "open" ||
                discrepancy.getString("direction") != "shortage") {
                throw IllegalStateException("Otvoren manjak nije pronađen.")
            }
            val settledCents = discrepancy.longField("settledCents")
            val remainingCents = if (discrepancy.contains("remainingCents")) {
                discrepancy.longField("remainingCents")
            } else {
                (discrepancy.longField("differenceCents") - settledCents).coerceAtLeast(0)
            }
            require(remainingCents > 0 && amountCents <= remainingCents) {
                "Iznos je veći od preostalog manjka."
            }
            val newRemainingCents = remainingCents - amountCents
            val fullySettled = newRemainingCents == 0L
            val balanceAfterCents = account.longField("availableCents") + amountCents
            val accountData = accountData(account).toMutableMap().apply {
                put("availableCents", balanceAfterCents)
                put("activityCount", account.longField("activityCount") + 1)
                put("lastEventId", eventRef.id)
                put("updatedAt", FieldValue.serverTimestamp())
            }
            val discrepancyUpdate = mutableMapOf<String, Any>(
                "settledCents" to (settledCents + amountCents),
                "remainingCents" to newRemainingCents,
                "lastSettlementEventId" to eventRef.id,
                "lastSettlementBy" to uid,
                "lastSettlementAt" to FieldValue.serverTimestamp(),
                "lastSettlementNote" to note.trim()
            )
            if (fullySettled) {
                discrepancyUpdate.putAll(mapOf(
                    "status" to "resolved",
                    "resolutionNote" to note.trim(),
                    "resolvedBy" to uid,
                    "resolvedAt" to FieldValue.serverTimestamp()
                ))
            }
            transaction.update(discrepancyRef, discrepancyUpdate)
            transaction.set(accountRef, accountData)
            transaction.set(eventRef, mapOf(
                "type" to "discrepancy_settlement",
                "uid" to uid,
                "actorUid" to uid,
                "deltaCents" to amountCents,
                "balanceAfterCents" to balanceAfterCents,
                "discrepancyId" to handoverId,
                "note" to note.trim(),
                "createdAt" to FieldValue.serverTimestamp()
            ))
            fullySettled
        }.await()
    }

    suspend fun resolveCashDiscrepancy(handoverId: String, note: String) {
        require(note.isNotBlank() && note.length <= 1000) { "Unesite napomenu o razrješenju razlike." }
        val uid = auth.currentUser?.uid ?: throw IllegalStateException("Korisnik nije prijavljen.")
        val discrepancyRef = db.collection("cashDiscrepancies").document(handoverId)
        db.runTransaction { transaction ->
            val discrepancy = transaction.get(discrepancyRef)
            val profile = transaction.get(db.collection("users").document(uid))
            val role = profile.getString("role")
            if (!discrepancy.exists() || discrepancy.getString("status") != "open") {
                throw IllegalStateException("Otvorena razlika nije pronađena.")
            }
            if (role != "admin" &&
                !(role == "cashier" && discrepancy.getString("direction") == "surplus")) {
                throw IllegalStateException("Blagajna može razriješiti višak; manjak se zatvara nakon predaje ostatka.")
            }
            transaction.update(discrepancyRef, mapOf(
                "status" to "resolved",
                "resolutionNote" to note.trim(),
                "resolvedBy" to uid,
                "resolvedAt" to FieldValue.serverTimestamp()
            ))
        }.await()
    }

    suspend fun saveGroup(name: String, coachIds: Set<String>, allUsers: List<AppUser>): Group {
        require(coachIds.isNotEmpty()) { "Grupi morate dodijeliti najmanje jednog trenera." }
        require(allUsers.none { it.role == "cashier" && it.id in coachIds }) {
            "Blagajna ne može biti trener."
        }
        val cleanName = name.trim()
        val ref = db.collection("groups").document()
        val batch = db.batch()
        batch.set(ref, mapOf(
            "name" to cleanName,
            "coachIds" to coachIds.toList(),
            "createdAt" to FieldValue.serverTimestamp()
        ))
        coachIds.forEach { userId ->
            batch.set(db.collection("users").document(userId).collection("assignments").document(ref.id), mapOf(
                "groupName" to cleanName,
                "canRecord" to true,
                "canReport" to false
            ))
        }
        allUsers.filter { it.role == "cashier" }.forEach { cashier ->
            batch.set(db.collection("users").document(cashier.id).collection("assignments").document(ref.id), mapOf(
                "groupName" to cleanName,
                "canRecord" to false,
                "canReport" to false
            ))
        }
        batch.commit().await()
        return Group(ref.id, cleanName, coachIds)
    }

    suspend fun updateGroup(group: Group, name: String, coachIds: Set<String>, users: List<AppUser>): Group {
        require(coachIds.isNotEmpty()) { "Grupi morate dodijeliti najmanje jednog trenera." }
        require(users.none { it.role == "cashier" && it.id in coachIds }) {
            "Blagajna ne može biti trener."
        }
        val cleanName = name.trim()
        val userIds = (users.map { it.id } + group.coachIds + coachIds).toSet()
        val pendingReads = userIds.associateWith { userId ->
            db.collection("users").document(userId).collection("assignments").document(group.id).get()
        }
        val snapshots = pendingReads.mapValues { it.value.await() }
        val batch = db.batch()
        batch.update(db.collection("groups").document(group.id), mapOf(
            "name" to cleanName,
            "coachIds" to coachIds.toList()
        ))
        userIds.forEach { userId ->
            val existing = snapshots.getValue(userId)
            val assignment = db.collection("users").document(userId).collection("assignments").document(group.id)
            val canReport = existing.getBoolean("canReport") == true
            when {
                userId in coachIds -> batch.set(assignment, mapOf(
                    "groupName" to cleanName,
                    "canRecord" to true,
                    "canReport" to canReport
                ))
                userId in group.coachIds && !canReport && existing.exists() -> batch.delete(assignment)
                existing.exists() -> batch.set(assignment, mapOf(
                    "groupName" to cleanName,
                    "canRecord" to false,
                    "canReport" to canReport
                ))
            }
        }
        batch.commit().await()
        return Group(group.id, cleanName, coachIds)
    }

    suspend fun deleteGroup(groupId: String, users: List<AppUser>) {
        val groupRef = db.collection("groups").document(groupId)
        val refs = mutableListOf(groupRef)
        val people = groupRef.collection("people").get().await()
        refs.addAll(people.documents.map { it.reference })
        people.documents.forEach { person ->
            val legacyPayments = person.reference.collection("payments").get().await()
            refs.addAll(legacyPayments.documents.map { it.reference })
        }
        val monthlyPayments = db.collectionGroup("payments")
            .whereEqualTo("groupId", groupId)
            .get().await()
        refs.addAll(monthlyPayments.documents
            .filter { it.reference.path.startsWith("groups/$groupId/monthlyPayments/") }
            .map { it.reference })
        val months = groupRef.collection("monthlyPayments").get().await()
        months.documents.forEach { month ->
            refs.add(month.reference)
            val payments = month.reference.collection("payments").get().await()
            refs.addAll(payments.documents.map { it.reference })
        }
        users.forEach { user ->
            val assignment = db.collection("users").document(user.id).collection("assignments").document(groupId)
            if (assignment.get().await().exists()) refs.add(assignment)
        }
        refs.distinctBy { it.path }.chunked(450).forEach { chunk ->
            val batch = db.batch()
            chunk.forEach(batch::delete)
            batch.commit().await()
        }
    }

    suspend fun savePerson(groupId: String, name: String, amount: Double): Person {
        val cleanName = name.trim()
        val ref = db.collection("groups").document(groupId).collection("people").add(
            mapOf("name" to cleanName, "monthlyAmount" to amount, "active" to true)
        ).await()
        return Person(ref.id, cleanName, amount, true)
    }

    suspend fun updatePerson(groupId: String, personId: String, name: String, amount: Double): Person {
        db.collection("groups").document(groupId).collection("people").document(personId)
            .update(mapOf("name" to name.trim(), "monthlyAmount" to amount)).await()
        return Person(personId, name.trim(), amount, true)
    }

    suspend fun deletePerson(groupId: String, personId: String) {
        val groupRef = db.collection("groups").document(groupId)
        val refs = mutableListOf(groupRef.collection("people").document(personId))
        val legacyPayments = groupRef.collection("people").document(personId).collection("payments").get().await()
        refs.addAll(legacyPayments.documents.map { it.reference })
        val payments = db.collectionGroup("payments").whereEqualTo("personId", personId).get().await()
        refs.addAll(payments.documents
            .filter { it.reference.path.startsWith("groups/$groupId/monthlyPayments/") }
            .map { it.reference })
        refs.distinctBy { it.path }.chunked(450).forEach { chunk ->
            val batch = db.batch()
            chunk.forEach(batch::delete)
            batch.commit().await()
        }
    }

    suspend fun users(): List<AppUser> =
        db.collection("users").get().await().documents.map {
            AppUser(it.id, it.getString("name").orEmpty(), it.getString("email").orEmpty(), it.getString("role").orEmpty())
        }.sortedBy { it.name.lowercase() }

    suspend fun assignments(userId: String, groups: List<Group>): Set<Assignment> =
        db.collection("users").document(userId).collection("assignments").get().await()
            .documents.map { doc ->
                val groupName = doc.getString("groupName").orEmpty()
                    .ifBlank { groups.firstOrNull { it.id == doc.id }?.name.orEmpty() }
                Assignment(
                    doc.id,
                    groupName,
                    doc.getBoolean("canRecord") ?: false,
                    doc.getBoolean("canReport") ?: false
                )
            }.toSet()

    suspend fun replaceAssignments(userId: String, assignments: Set<Assignment>, groups: List<Group>) {
        val collection = db.collection("users").document(userId).collection("assignments")
        val existing = collection.get().await()
        val batch = db.batch()
        val assignmentsByGroup = assignments.associateBy { it.groupId }
        val existingGroupIds = existing.documents.map { it.id }.toSet()
        existing.documents.forEach { document ->
            val assignment = assignmentsByGroup[document.id]
            if (assignment == null) {
                batch.delete(document.reference)
            } else {
                batch.set(document.reference, mapOf(
                    "groupName" to assignment.groupName,
                    "canRecord" to assignment.canRecord,
                    "canReport" to assignment.canReport
                ))
            }
        }
        assignments.filterNot { it.groupId in existingGroupIds }.forEach { assignment ->
            batch.set(collection.document(assignment.groupId), mapOf(
                "groupName" to assignment.groupName,
                "canRecord" to assignment.canRecord,
                "canReport" to assignment.canReport
            ))
        }
        groups.forEach { group ->
            val shouldBeCoach = assignments.any { it.groupId == group.id && it.canRecord }
            val isCurrentCoach = userId in group.coachIds
            if (isCurrentCoach && !shouldBeCoach && group.coachIds.size == 1) {
                throw IllegalStateException("Dodijelite drugog trenera grupi prije uklanjanja ovog trenera.")
            }
            if (!shouldBeCoach && !isCurrentCoach) return@forEach
            val coachFieldUpdate = if (shouldBeCoach) {
                FieldValue.arrayUnion(userId)
            } else {
                FieldValue.arrayRemove(userId)
            }
            batch.update(db.collection("groups").document(group.id), "coachIds", coachFieldUpdate)
        }
        batch.commit().await()
    }

    suspend fun createUser(name: String, email: String, uid: String): AppUser {
        require(name.isNotBlank() && email.contains("@") && uid.isNotBlank() && uid.length <= 128 && '/' !in uid) {
            "Unesite ime, e-mail i UID postojećeg Firebase Auth naloga."
        }
        db.collection("users").document(uid).set(mapOf(
            "name" to name.trim(),
            "email" to email.trim(),
            "role" to "member",
            "createdAt" to FieldValue.serverTimestamp()
        )).await()
        return AppUser(uid, name.trim(), email.trim(), "member")
    }

    private fun accountData(snapshot: DocumentSnapshot): Map<String, Any?> = mapOf(
        "availableCents" to snapshot.longField("availableCents"),
        "pendingCents" to snapshot.longField("pendingCents"),
        "pendingHandoverId" to snapshot.getString("pendingHandoverId"),
        "openingBalanceCents" to snapshot.longField("openingBalanceCents"),
        "openingBalanceSet" to (snapshot.getBoolean("openingBalanceSet") == true),
        "activityCount" to snapshot.longField("activityCount"),
        "lastEventId" to snapshot.getString("lastEventId").orEmpty(),
        "updatedAt" to FieldValue.serverTimestamp()
    )

    private fun trainerAccountData(
        snapshot: DocumentSnapshot,
        availableCents: Long,
        pendingCents: Long,
        pendingHandoverId: String?,
        eventId: String,
        activityIncrement: Long = 0
    ): Map<String, Any?> = mapOf(
        "availableCents" to availableCents,
        "pendingCents" to pendingCents,
        "pendingHandoverId" to pendingHandoverId,
        "openingBalanceCents" to snapshot.longField("openingBalanceCents"),
        "openingBalanceSet" to (snapshot.getBoolean("openingBalanceSet") == true),
        "activityCount" to snapshot.longField("activityCount") + activityIncrement,
        "lastEventId" to eventId,
        "updatedAt" to FieldValue.serverTimestamp()
    )

    private fun cashierAccountData(
        snapshot: DocumentSnapshot,
        availableCents: Long,
        eventId: String
    ): Map<String, Any?> = mapOf(
        "availableCents" to availableCents,
        "pendingCents" to snapshot.longField("pendingCents"),
        "pendingHandoverId" to snapshot.getString("pendingHandoverId"),
        "openingBalanceCents" to snapshot.longField("openingBalanceCents"),
        "openingBalanceSet" to (snapshot.getBoolean("openingBalanceSet") == true),
        "activityCount" to snapshot.longField("activityCount") + 1,
        "lastEventId" to eventId,
        "updatedAt" to FieldValue.serverTimestamp()
    )

    fun signOut() = auth.signOut()
}

private fun DocumentSnapshot.longField(field: String): Long = (get(field) as? Number)?.toLong() ?: 0L

private fun Double.toCents(allowZero: Boolean = false): Long {
    require(isFinite() && this <= 100_000_000.0 && if (allowZero) this >= 0 else this > 0) {
        "Unesite ispravan iznos u KM."
    }
    val cents = Math.round(this * 100)
    require(kotlin.math.abs(this * 100 - cents) <= 0.000001) {
        "Iznos mora imati najviše dvije decimale."
    }
    return cents
}

private object DemoData {
    const val ADMIN_ID = "demo-admin"

    private var nextId = 0
    private val currentMonth = YearMonth.now().toString()
    private val groups = mutableListOf(
        Group("demo-banja-luka", "Banja Luka", setOf("demo-user-1")),
        Group("demo-prijedor", "Prijedor")
    )
    private val peopleByGroup = mutableMapOf(
        "demo-banja-luka" to mutableListOf(
            Person("demo-p1", "Marko Marković", 20.0, true),
            Person("demo-p2", "Jelena Jovanović", 20.0, true),
            Person("demo-p3", "Petar Petrović", 25.0, true),
            Person("demo-p4", "Milica Ilić", 20.0, true),
            Person("demo-p5", "Nikola Nikolić", 25.0, true)
        ),
        "demo-prijedor" to mutableListOf(
            Person("demo-p6", "Ana Kovačević", 20.0, true),
            Person("demo-p7", "Stefan Savić", 25.0, true),
            Person("demo-p8", "Ivana Popović", 20.0, true)
        )
    )
    private val paymentsByMonth = mutableMapOf<String, MutableMap<String, Payment>>()
    private val users = mutableListOf(
        AppUser(ADMIN_ID, "Demo administrator", "admin@demo.local", "admin"),
        AppUser("demo-user-1", "Demo korisnik", "korisnik@demo.local", "member")
    )
    private val assignmentsByUser = mutableMapOf(
        "demo-user-1" to mutableSetOf(
            Assignment("demo-banja-luka", "Banja Luka", true, true),
            Assignment("demo-prijedor", "Prijedor", false, false)
        )
    )

    init {
        paymentsByMonth[cacheKey("demo-banja-luka", currentMonth)] = mutableMapOf(
            "demo-p1" to Payment(20.0, System.currentTimeMillis(), "Primjer uplate"),
            "demo-p2" to Payment(20.0, System.currentTimeMillis(), ""),
            "demo-p3" to Payment(10.0, System.currentTimeMillis(), "Djelimična uplata")
        )
        paymentsByMonth[cacheKey("demo-prijedor", currentMonth)] = mutableMapOf(
            "demo-p6" to Payment(20.0, System.currentTimeMillis(), "")
        )
    }

    suspend fun profile(uid: String): AppUser =
        users.firstOrNull { it.id == uid } ?: users.first { it.id == ADMIN_ID }

    suspend fun groupAccess(user: AppUser): GroupAccess {
        if (user.role == "admin") {
            val groupIds = groups.map { it.id }.toSet()
            return GroupAccess(groups.toList(), groupIds, groupIds)
        }
        val assignments = assignmentsByUser[user.id].orEmpty()
        return GroupAccess(
            assignments.mapNotNull { assignment ->
                groups.firstOrNull { it.id == assignment.groupId }?.let { group ->
                    if (assignment.canRecord) group.copy(coachIds = group.coachIds + user.id) else group
                }
            },
            assignments.filter { it.canRecord }.map { it.groupId }.toSet(),
            assignments.filter { it.canReport }.map { it.groupId }.toSet()
        )
    }

    suspend fun people(groupId: String): List<Person> =
        peopleByGroup[groupId].orEmpty().filter { it.active }.sortedBy { it.name.lowercase() }

    suspend fun payments(groupId: String, month: String): Map<String, Payment> =
        paymentsByMonth[cacheKey(groupId, month)]?.toMap().orEmpty()

    suspend fun savePayment(
        groupId: String,
        personId: String,
        month: String,
        amount: Double,
        note: String,
        uid: String
    ): Payment {
        val payment = Payment(amount, System.currentTimeMillis(), note)
        paymentsByMonth.getOrPut(cacheKey(groupId, month)) { mutableMapOf() }[personId] = payment
        return payment
    }

    suspend fun saveGroup(name: String, coachIds: Set<String>): Group {
        require(coachIds.isNotEmpty()) { "Grupi morate dodijeliti najmanje jednog trenera." }
        val group = Group("demo-group-${++nextId}", name.trim(), coachIds)
        groups.add(group)
        peopleByGroup[group.id] = mutableListOf()
        coachIds.forEach { userId ->
            assignmentsByUser.getOrPut(userId) { mutableSetOf() }
                .add(Assignment(group.id, group.name, true, false))
        }
        return group
    }

    suspend fun updateGroup(group: Group, name: String, coachIds: Set<String>, allUsers: List<AppUser>): Group {
        require(coachIds.isNotEmpty()) { "Grupi morate dodijeliti najmanje jednog trenera." }
        val updated = group.copy(name = name.trim(), coachIds = coachIds)
        groups.replaceAll { if (it.id == group.id) updated else it }
        allUsers.forEach { user ->
            val assignments = assignmentsByUser.getOrPut(user.id) { mutableSetOf() }
            val current = assignments.firstOrNull { it.groupId == group.id }
            if (current != null || user.id in coachIds) {
                assignments.removeAll { it.groupId == group.id }
                val canReport = current?.canReport == true
                if (user.id in coachIds || (user.id !in group.coachIds && current != null) || canReport) {
                    assignments.add(Assignment(group.id, updated.name, user.id in coachIds, canReport))
                }
            }
        }
        return updated
    }

    suspend fun deleteGroup(groupId: String) {
        groups.removeAll { it.id == groupId }
        peopleByGroup.remove(groupId)
        paymentsByMonth.keys.removeAll { it.startsWith("$groupId|") }
        assignmentsByUser.values.forEach { assignments ->
            assignments.removeAll { it.groupId == groupId }
        }
    }

    suspend fun savePerson(groupId: String, name: String, amount: Double): Person {
        val person = Person("demo-person-${++nextId}", name.trim(), amount, true)
        peopleByGroup.getOrPut(groupId) { mutableListOf() }.add(person)
        return person
    }

    suspend fun updatePerson(groupId: String, personId: String, name: String, amount: Double): Person {
        val updated = Person(personId, name.trim(), amount, true)
        peopleByGroup[groupId]?.replaceAll { if (it.id == personId) updated else it }
        return updated
    }

    suspend fun deletePerson(groupId: String, personId: String) {
        peopleByGroup[groupId]?.removeAll { it.id == personId }
        paymentsByMonth.values.forEach { it.remove(personId) }
    }

    suspend fun users(): List<AppUser> = users.sortedBy { it.name.lowercase() }

    suspend fun assignments(userId: String, groups: List<Group>): Set<Assignment> =
        assignmentsByUser[userId].orEmpty().toSet()

    suspend fun replaceAssignments(userId: String, assignments: Set<Assignment>) {
        groups.forEach { group ->
            val shouldBeCoach = assignments.any { it.groupId == group.id && it.canRecord }
            if (userId in group.coachIds && !shouldBeCoach && group.coachIds.size == 1) {
                throw IllegalStateException("Dodijelite drugog trenera grupi prije uklanjanja ovog trenera.")
            }
        }
        assignmentsByUser[userId] = assignments.toMutableSet()
        groups.replaceAll { group ->
            if (assignments.any { it.groupId == group.id && it.canRecord }) {
                group.copy(coachIds = group.coachIds + userId)
            } else {
                group.copy(coachIds = group.coachIds - userId)
            }
        }
    }

    suspend fun createUser(name: String, email: String, password: String): AppUser {
        val user = AppUser("demo-user-${++nextId}", name.trim(), email.trim(), "member")
        users.add(user)
        return user
    }

    private fun cacheKey(groupId: String, month: String) = "$groupId|$month"
}

private object FirebaseConnection {
    private const val PREFERENCES = "firebase_connection"

    fun saved(context: android.content.Context): FirebaseConfig? {
        val preferences = context.getSharedPreferences(PREFERENCES, android.content.Context.MODE_PRIVATE)
        val apiKey = preferences.getString("apiKey", null) ?: return null
        val firebaseAppId = preferences.getString("firebaseAppId", null) ?: return null
        val projectId = preferences.getString("projectId", null) ?: return null
        val senderId = preferences.getString("senderId", null) ?: return null
        return FirebaseConfig(
            apiKey,
            firebaseAppId,
            projectId,
            senderId,
            preferences.getString("storageBucket", "").orEmpty()
        )
    }

    fun connect(context: android.content.Context, config: FirebaseConfig) {
        require(config.apiKey.isNotBlank() && config.firebaseAppId.isNotBlank() &&
            config.projectId.isNotBlank() && config.senderId.isNotBlank()) {
            "Popunite API key, Firebase App ID, Project ID i Sender ID."
        }

        val options = FirebaseOptions.Builder()
            .setApiKey(config.apiKey.trim())
            .setApplicationId(config.firebaseAppId.trim())
            .setProjectId(config.projectId.trim())
            .setGcmSenderId(config.senderId.trim())
            .apply {
                if (config.storageBucket.isNotBlank()) setStorageBucket(config.storageBucket.trim())
            }
            .build()
        val existing = FirebaseApp.getApps(context).firstOrNull { it.name == "[DEFAULT]" }
        val app = if (existing == null) {
            FirebaseApp.initializeApp(context, options)
        } else if (
            existing.options.apiKey == options.apiKey &&
            existing.options.applicationId == options.applicationId &&
            existing.options.projectId == options.projectId
        ) {
            existing
        } else {
            existing.delete()
            FirebaseApp.initializeApp(context, options)
        } ?: throw IllegalStateException("Firebase aplikacija se nije mogla inicijalizovati.")

        Data.connect(app)
        context.getSharedPreferences(PREFERENCES, android.content.Context.MODE_PRIVATE).edit()
            .putString("apiKey", config.apiKey.trim())
            .putString("firebaseAppId", config.firebaseAppId.trim())
            .putString("projectId", config.projectId.trim())
            .putString("senderId", config.senderId.trim())
            .putString("storageBucket", config.storageBucket.trim())
            .apply()
    }

    fun fromGoogleServicesJson(context: android.content.Context, uri: android.net.Uri): FirebaseConfig {
        val contents = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: throw IOException("Ne mogu pročitati izabranu Firebase konfiguraciju.")
        val root = JSONObject(contents)
        val project = root.getJSONObject("project_info")
        val clients = root.getJSONArray("client")
        val client = (0 until clients.length()).map { clients.getJSONObject(it) }.firstOrNull {
            it.optJSONObject("client_info")
                ?.optJSONObject("android_client_info")
                ?.optString("package_name") == ANDROID_PACKAGE_NAME
        } ?: throw IllegalArgumentException(
            "Konfiguracija ne sadrži Android aplikaciju $ANDROID_PACKAGE_NAME."
        )
        return FirebaseConfig(
            apiKey = client.getJSONArray("api_key").getJSONObject(0).getString("current_key"),
            firebaseAppId = client.getJSONObject("client_info").getString("mobilesdk_app_id"),
            projectId = project.getString("project_id"),
            senderId = project.getString("project_number"),
            storageBucket = project.optString("storage_bucket", "")
        )
    }

}

@Composable
private fun BoracApp() {
    val context = LocalContext.current
    var checkingConfiguration by remember { mutableStateOf(true) }
    var firebaseReady by remember { mutableStateOf(false) }
    var demoMode by remember { mutableStateOf(false) }
    var setupError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val saved = FirebaseConnection.saved(context)
        if (saved != null) {
            try {
                FirebaseConnection.connect(context, saved)
                firebaseReady = true
            } catch (e: Exception) {
                setupError = e.localizedMessage ?: "Firebase konfiguracija se ne može učitati."
            }
        }
        checkingConfiguration = false
    }

    if (checkingConfiguration) {
        Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
            CircularProgressIndicator()
        }
    } else if (demoMode) {
        MainScreen(DemoData.ADMIN_ID, demoMode = true, onExitDemo = { demoMode = false })
    } else if (!firebaseReady) {
        FirebaseSetupScreen(
            setupError = setupError,
            onDemo = { demoMode = true }
        ) { config ->
            try {
                FirebaseConnection.connect(context, config)
                setupError = null
                firebaseReady = true
            } catch (e: Exception) {
                setupError = e.localizedMessage ?: "Firebase konfiguracija nije ispravna."
            }
        }
    } else {
        ConnectedApp(onDemo = { demoMode = true })
    }
}

@Composable
private fun FirebaseSetupScreen(
    setupError: String?,
    onDemo: () -> Unit,
    onConnect: (FirebaseConfig) -> Unit
) {
    val context = LocalContext.current
    var apiKey by remember { mutableStateOf("") }
    var firebaseAppId by remember { mutableStateOf("") }
    var projectId by remember { mutableStateOf("") }
    var senderId by remember { mutableStateOf("") }
    var storageBucket by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(setupError) }
    LaunchedEffect(setupError) { if (setupError != null) error = setupError }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val config = FirebaseConnection.fromGoogleServicesJson(context, uri)
                apiKey = config.apiKey
                firebaseAppId = config.firebaseAppId
                projectId = config.projectId
                senderId = config.senderId
                storageBucket = config.storageBucket
                error = null
            } catch (e: Exception) {
                error = e.localizedMessage ?: "Firebase konfiguracija se ne može pročitati."
            }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BoracLogo(Modifier.size(52.dp))
            Spacer(Modifier.width(10.dp))
            Text("Poveži Firebase projekat", style = MaterialTheme.typography.headlineSmall)
        }
        Text("U Firebase konzoli dodaj Android aplikaciju s ovim package name-om:")
        Text(ANDROID_PACKAGE_NAME, style = MaterialTheme.typography.titleMedium)
        Text("Preuzmi google-services.json i uvezi ga ovdje.")
        OutlinedButton(onClick = { importLauncher.launch(arrayOf("application/json", "text/plain")) }) {
            Text("Uvezi google-services.json")
        }
        OutlinedTextField(apiKey, { apiKey = it }, label = { Text("API key") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            firebaseAppId,
            { firebaseAppId = it },
            label = { Text("Firebase App ID") },
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(projectId, { projectId = it }, label = { Text("Project ID") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            senderId,
            { senderId = it },
            label = { Text("Messaging Sender ID") },
            modifier = Modifier.fillMaxWidth()
        )
        if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error)
        Button(
            enabled = apiKey.isNotBlank() && firebaseAppId.isNotBlank() &&
                projectId.isNotBlank() && senderId.isNotBlank(),
            onClick = {
                onConnect(FirebaseConfig(apiKey, firebaseAppId, projectId, senderId, storageBucket))
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Poveži i sačuvaj")
        }
        OutlinedButton(onClick = onDemo, modifier = Modifier.fillMaxWidth()) {
            Text("Isprobaj demo bez Firebase-a")
        }
        Text(
            "Nakon povezivanja uključi Email/Password prijavu i Firestore. " +
                "Prvog administratora napravi u Firebase konzoli prema uputstvu projekta.",
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun ConnectedApp(onDemo: () -> Unit) {
    var firebaseUser by remember { mutableStateOf(FirebaseAuth.getInstance().currentUser) }
    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener { firebaseUser = it.currentUser }
        FirebaseAuth.getInstance().addAuthStateListener(listener)
        onDispose { FirebaseAuth.getInstance().removeAuthStateListener(listener) }
    }
    if (firebaseUser == null) LoginScreen(onDemo) else MainScreen(firebaseUser!!.uid)
}

@Composable
private fun LoginScreen(onDemo: () -> Unit) {
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BoracLogo(Modifier.size(64.dp))
            Spacer(Modifier.width(12.dp))
            Text("Borac — evidencija uplata", style = MaterialTheme.typography.headlineSmall)
        }
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(email, { email = it }, label = { Text("E-mail") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it }, label = { Text("Lozinka") }, modifier = Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy && email.isNotBlank() && password.isNotBlank(),
            onClick = {
                scope.launch {
                    busy = true
                    error = null
                    try {
                        FirebaseAuth.getInstance().signInWithEmailAndPassword(email.trim(), password).await()
                    } catch (e: Exception) {
                        error = e.localizedMessage ?: "Prijava nije uspjela."
                    } finally { busy = false }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text(if (busy) "Prijava..." else "Prijavi se") }
        TextButton(onClick = {
            if (email.isBlank()) error = "Unesite e-mail adresu za reset lozinke."
            else scope.launch {
                try {
                    FirebaseAuth.getInstance().sendPasswordResetEmail(email.trim()).await()
                    error = "Poslali smo link za promjenu lozinke."
                } catch (e: Exception) {
                    error = e.localizedMessage ?: "Slanje linka nije uspjelo."
                }
            }
        }) { Text("Zaboravljena lozinka?") }
        OutlinedButton(onClick = onDemo, modifier = Modifier.fillMaxWidth()) {
            Text("Isprobaj demo bez Firebase-a")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(
    uid: String,
    demoMode: Boolean = false,
    onExitDemo: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    var user by remember { mutableStateOf<AppUser?>(null) }
    var groups by remember { mutableStateOf<List<Group>>(emptyList()) }
    var selectedGroup by remember { mutableStateOf<Group?>(null) }
    var peopleByGroup by remember(uid) { mutableStateOf<Map<String, List<Person>>>(emptyMap()) }
    var paymentsByMonth by remember(uid) { mutableStateOf<Map<String, Map<String, Payment>>>(emptyMap()) }
    var month by remember { mutableStateOf(YearMonth.now()) }
    var users by remember { mutableStateOf<List<AppUser>>(emptyList()) }
    var writableGroups by remember { mutableStateOf<Set<String>>(emptySet()) }
    var reportableGroups by remember { mutableStateOf<Set<String>>(emptySet()) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var loadingPeople by remember { mutableStateOf(false) }
    var loadingPayments by remember { mutableStateOf(false) }
    var retryCount by remember { mutableIntStateOf(0) }
    var dialog by remember { mutableStateOf<DialogState?>(null) }
    var pendingReportBytes by remember { mutableStateOf<ByteArray?>(null) }
    var generatingAllGroupsReport by remember { mutableStateOf(false) }
    var cashDashboard by remember { mutableStateOf(false) }
    var cashAccount by remember { mutableStateOf(CashAccount()) }
    var cashHandovers by remember { mutableStateOf<List<CashHandover>>(emptyList()) }
    var cashDiscrepancies by remember { mutableStateOf<List<CashDiscrepancy>>(emptyList()) }
    var ownCashDiscrepancies by remember { mutableStateOf<List<CashDiscrepancy>>(emptyList()) }
    val context = LocalContext.current
    val pdfLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        val bytes = pendingReportBytes
        pendingReportBytes = null
        if (uri != null && bytes != null) {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val output = context.contentResolver.openOutputStream(uri)
                            ?: throw IOException("Ne mogu otvoriti izabranu lokaciju za PDF.")
                        output.use { it.write(bytes) }
                    }
                    message = "PDF izvještaj je sačuvan."
                } catch (e: Exception) {
                    message = e.localizedMessage ?: "PDF izvještaj nije sačuvan."
                }
            }
        }
    }

    val selectedPeople = selectedGroup?.let { peopleByGroup[it.id] }.orEmpty()
    val selectedPayments = selectedGroup?.let {
        paymentsByMonth[paymentCacheKey(it.id, month)]
    }.orEmpty()
    val reportDataLoaded = selectedGroup?.let {
        it.id in peopleByGroup && paymentCacheKey(it.id, month) in paymentsByMonth
    } == true

    suspend fun refreshCashData(currentUser: AppUser) {
        if (demoMode) {
            cashAccount = CashAccount()
            cashHandovers = emptyList()
            cashDiscrepancies = emptyList()
            ownCashDiscrepancies = emptyList()
            return
        }
        cashAccount = Data.cashAccount(currentUser.id)
        if (currentUser.role == "cashier" || currentUser.role == "admin") {
            cashHandovers = Data.cashHandovers()
            cashDiscrepancies = Data.cashDiscrepancies()
            ownCashDiscrepancies = emptyList()
        } else {
            ownCashDiscrepancies = Data.cashDiscrepancies(currentUser.id)
        }
    }

    fun loadAccount() {
        scope.launch {
            busy = true
            try {
                val current = if (demoMode) DemoData.profile(uid) else Data.profile(uid)
                val access = if (demoMode) DemoData.groupAccess(current) else Data.groupAccess(current)
                val managedUsers = if (current.role == "admin") {
                    if (demoMode) DemoData.users() else Data.users()
                } else emptyList()
                user = current
                groups = access.groups
                writableGroups = access.writableGroups
                reportableGroups = access.reportableGroups
                users = managedUsers
                refreshCashData(current)
                selectedGroup = if (current.role != "admin" && access.groups.size == 1) {
                    access.groups.single()
                } else {
                    null
                }
                message = null
            } catch (e: Exception) {
                message = e.localizedMessage ?: "Podaci se ne mogu učitati."
            } finally { busy = false }
        }
    }

    suspend fun <T> runOperation(block: suspend () -> T, onSuccess: (T) -> Unit) {
        try {
            onSuccess(block())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            message = e.localizedMessage ?: "Operacija nije uspjela."
        }
    }

    fun requestCashHandover() {
        val current = user ?: return
        scope.launch {
            runOperation({
                if (demoMode) throw IllegalStateException("Predaja gotovine nije dostupna u demo režimu.")
                val handoverId = Data.requestCashHandover()
                refreshCashData(current)
                handoverId
            }) {
                message = "Predaja je poslana blagajni na potvrdu."
            }
        }
    }

    fun refreshCashDashboard() {
        val current = user ?: return
        scope.launch {
            runOperation({
                refreshCashData(current)
            }) {
                message = null
            }
        }
    }

    fun refreshSelectedGroup() {
        val group = selectedGroup ?: return
        val selectedMonth = month
        scope.launch {
            loadingPeople = true
            loadingPayments = true
            try {
                val freshPeople = if (demoMode) DemoData.people(group.id) else Data.people(group.id)
                val freshPayments = if (demoMode) {
                    DemoData.payments(group.id, selectedMonth.toString())
                } else Data.payments(group.id, selectedMonth.toString())
                if (!demoMode) user?.let {
                    cashAccount = Data.cashAccount(it.id)
                    ownCashDiscrepancies = Data.cashDiscrepancies(it.id)
                }
                peopleByGroup = peopleByGroup + (group.id to freshPeople)
                paymentsByMonth = paymentsByMonth + (paymentCacheKey(group.id, selectedMonth) to freshPayments)
                message = null
            } catch (e: Exception) {
                message = e.localizedMessage ?: "Podaci se ne mogu osvježiti."
            } finally {
                loadingPeople = false
                loadingPayments = false
            }
        }
    }

    fun exportUnpaidReport(group: Group) {
        try {
            val unpaidPeople = selectedPeople.filter {
                it.monthlyAmount > 0.0 && selectedPayments[it.id] == null
            }
            pendingReportBytes = createUnpaidPaymentsPdf(group.name, month.toString(), unpaidPeople)
            val safeGroupName = group.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            pdfLauncher.launch("neplacene_uplate_${safeGroupName}_${month}.pdf")
        } catch (e: Exception) {
            message = e.localizedMessage ?: "PDF izvještaj nije moguće napraviti."
        }
    }

    fun exportAssignedGroupsReport() {
        val reportGroups = groups.toList()
        val reportMonth = month
        if (reportGroups.isEmpty() || reportGroups.any { it.id !in reportableGroups }) {
            message = "Za izvještaj svih grupa potrebno je PDF pravo za svaku dodijeljenu grupu."
            return
        }

        scope.launch {
            generatingAllGroupsReport = true
            try {
                var loadedPeopleByGroup = peopleByGroup
                var loadedPaymentsByMonth = paymentsByMonth
                val reportSections = mutableListOf<GroupPaymentsSection>()
                for (group in reportGroups) {
                    val people = loadedPeopleByGroup[group.id]
                        ?: if (demoMode) DemoData.people(group.id) else Data.people(group.id)
                    loadedPeopleByGroup = loadedPeopleByGroup + (group.id to people)

                    val key = paymentCacheKey(group.id, reportMonth)
                    val payments = loadedPaymentsByMonth[key]
                        ?: if (demoMode) DemoData.payments(group.id, reportMonth.toString())
                        else Data.payments(group.id, reportMonth.toString())
                    loadedPaymentsByMonth = loadedPaymentsByMonth + (key to payments)

                    reportSections.add(GroupPaymentsSection(group.name, people, payments))
                }
                peopleByGroup = loadedPeopleByGroup
                paymentsByMonth = loadedPaymentsByMonth
                pendingReportBytes = createAssignedGroupsPaymentsPdf(reportSections, reportMonth.toString())
                pdfLauncher.launch("izvjestaj_sve_grupe_${reportMonth}.pdf")
                message = null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.localizedMessage ?: "Zajednički PDF izvještaj nije moguće napraviti."
            } finally {
                generatingAllGroupsReport = false
            }
        }
    }

    LaunchedEffect(uid, retryCount) { loadAccount() }

    LaunchedEffect(selectedGroup?.id) {
        val group = selectedGroup ?: return@LaunchedEffect
        if (group.id in peopleByGroup) return@LaunchedEffect
        loadingPeople = true
        try {
            val loadedPeople = if (demoMode) DemoData.people(group.id) else Data.people(group.id)
            peopleByGroup = peopleByGroup + (group.id to loadedPeople)
            message = null
        } catch (e: Exception) {
            message = e.localizedMessage ?: "Osobe se ne mogu učitati."
        } finally {
            loadingPeople = false
        }
    }

    LaunchedEffect(selectedGroup?.id, month) {
        val group = selectedGroup ?: return@LaunchedEffect
        val key = paymentCacheKey(group.id, month)
        if (key in paymentsByMonth) return@LaunchedEffect
        loadingPayments = true
        try {
            val loadedPayments = if (demoMode) {
                DemoData.payments(group.id, month.toString())
            } else Data.payments(group.id, month.toString())
            paymentsByMonth = paymentsByMonth + (key to loadedPayments)
            message = null
        } catch (e: Exception) {
            message = e.localizedMessage ?: "Mjesečne uplate se ne mogu učitati."
        } finally {
            loadingPayments = false
        }
    }

    val currentUser = user
    val canReportAllGroups = groups.isNotEmpty() && groups.all { it.id in reportableGroups }

    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = {
        TopAppBar(
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BoracLogo(Modifier.size(38.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (cashDashboard) "Blagajna" else selectedGroup?.name ?: "Borac — uplate")
                }
            },
            navigationIcon = {
                if (cashDashboard) {
                    TextButton(onClick = { cashDashboard = false }) { Text("← Nazad") }
                } else if (selectedGroup != null && (currentUser?.role == "admin" || groups.size > 1)) {
                    TextButton(onClick = { selectedGroup = null }) { Text("← Nazad") }
                }
            },
            actions = {
                if (currentUser?.role == "cashier" || currentUser?.role == "admin") {
                    TextButton(
                        onClick = {
                            cashDashboard = !cashDashboard
                            if (cashDashboard) refreshCashDashboard()
                        }
                    ) { Text(if (cashDashboard) "Grupe" else "Blagajna") }
                }
                if (demoMode) {
                    TextButton(onClick = onExitDemo) { Text("Izađi iz demo") }
                } else {
                    TextButton(onClick = { Data.signOut() }) { Text("Odjava") }
                }
            }
        )
    }) { padding ->
        if (currentUser == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = androidx.compose.ui.Alignment.Center) {
                Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                    if (busy) CircularProgressIndicator()
                    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (!busy && message != null) {
                        TextButton(onClick = { retryCount++ }) { Text("Pokušaj ponovo") }
                    }
                }
            }
        } else if (cashDashboard) {
            CashDashboardScreen(
                modifier = Modifier.padding(padding),
                account = cashAccount,
                handovers = cashHandovers,
                discrepancies = cashDiscrepancies,
                isAdmin = currentUser.role == "admin",
                isCashier = currentUser.role == "cashier",
                isLoading = busy,
                message = message,
                onRefresh = { refreshCashDashboard() },
                onConfirm = { handover -> dialog = DialogState.ConfirmCashHandover(handover) },
                onReject = { handover -> dialog = DialogState.RejectCashHandover(handover) },
                onSettle = { discrepancy -> dialog = DialogState.SettleCashDiscrepancy(discrepancy) },
                onResolve = { discrepancy -> dialog = DialogState.ResolveCashDiscrepancy(discrepancy) }
            )
        } else if (selectedGroup != null) {
            GroupScreen(
                modifier = Modifier.padding(padding),
                group = selectedGroup!!,
                people = selectedPeople,
                payments = selectedPayments,
                month = month,
                isAdmin = currentUser.role == "admin",
                canRecord = selectedGroup!!.id in writableGroups,
                canReport = selectedGroup!!.id in reportableGroups,
                canReportAllGroups = canReportAllGroups,
                isGeneratingAllGroupsReport = generatingAllGroupsReport,
                reportDataLoaded = reportDataLoaded,
                cashAccount = cashAccount,
                cashDiscrepancies = ownCashDiscrepancies,
                message = message,
                isLoading = loadingPeople || loadingPayments,
                onMonthChange = {
                    loadingPayments = paymentCacheKey(selectedGroup!!.id, it) !in paymentsByMonth
                    month = it
                },
                onRefresh = { refreshSelectedGroup() },
                onExportReport = { exportUnpaidReport(selectedGroup!!) },
                onExportAllGroupsReport = { exportAssignedGroupsReport() },
                onRequestCashHandover = { requestCashHandover() },
                onRecord = { person ->
                    dialog = DialogState.PaymentEntry(person, selectedPayments[person.id])
                },
                onEditPerson = { person -> dialog = DialogState.PersonEntry(selectedGroup!!, person) },
                onAddPerson = { dialog = DialogState.PersonEntry(selectedGroup!!, null) },
                onDeletePerson = { person -> dialog = DialogState.DeletePerson(person) }
            )
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("Dobro došao/la, ${currentUser.name}", style = MaterialTheme.typography.titleLarge)
                    Text(
                        when {
                            currentUser.role == "admin" -> "Administrator"
                            writableGroups.isNotEmpty() -> "Trener / evidencija uplata"
                            else -> "Pregled uplata"
                        }
                    )
                    if (canReportAllGroups) {
                        Button(
                            onClick = { exportAssignedGroupsReport() },
                            enabled = !busy && !generatingAllGroupsReport,
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                if (generatingAllGroupsReport) "Pripremam izvještaj..." else "Izvještaj svih grupa · PDF"
                            )
                        }
                    }
                    if (demoMode) {
                        Text(
                            "DEMO — probni podaci su privremeni i ne šalju se u Firebase.",
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                items(groups, key = { it.id }) { group ->
                    Card(onClick = {
                        loadingPeople = group.id !in peopleByGroup
                        loadingPayments = paymentCacheKey(group.id, month) !in paymentsByMonth
                        selectedGroup = group
                    }) {
                        Row(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(group.name, style = MaterialTheme.typography.titleMedium)
                                if (currentUser.role == "admin") {
                                    val coaches = users.filter { it.id in group.coachIds }.joinToString { it.name }
                                    Text(
                                        if (coaches.isBlank()) "Treneri nisu dodijeljeni" else "Treneri: $coaches",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                            if (currentUser.role == "admin") {
                                TextButton(onClick = { dialog = DialogState.GroupEntry(group) }) { Text("Uredi") }
                                TextButton(onClick = { dialog = DialogState.DeleteGroup(group) }) { Text("Obriši") }
                            } else {
                                Text("Otvori")
                            }
                        }
                    }
                }
                if (currentUser.role == "admin") {
                    item {
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                        Text("Upravljanje", style = MaterialTheme.typography.titleLarge)
                        Button(onClick = { dialog = DialogState.UserEntry }, modifier = Modifier.fillMaxWidth()) {
                            Text("Kreiraj korisnika / trenera")
                        }
                        Button(
                            onClick = { dialog = DialogState.GroupEntry() },
                            enabled = users.any { it.role != "admin" },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Kreiraj grupu")
                        }
                        Text("Korisnici", style = MaterialTheme.typography.titleMedium)
                    }
                    items(users.filter { it.role != "admin" }, key = { it.id }) { managedUser ->
                        Card(onClick = { dialog = DialogState.AssignmentEntry(managedUser, groups) }) {
                            Column(Modifier.fillMaxWidth().padding(14.dp)) {
                                Text(managedUser.name)
                                Text("${managedUser.email} · Dodijeli grupe i prava")
                            }
                        }
                    }
                }
            }
        }
    }

    when (val currentDialog = dialog) {
        is DialogState.GroupEntry -> GroupDialog(
            group = currentDialog.group,
            users = users,
            onDismiss = { dialog = null },
            onSave = { name, coachIds ->
                scope.launch {
                    runOperation({
                        val existing = currentDialog.group
                        when {
                            demoMode && existing == null -> DemoData.saveGroup(name, coachIds)
                            demoMode -> DemoData.updateGroup(existing!!, name, coachIds, users)
                            existing == null -> Data.saveGroup(name, coachIds, users)
                            else -> Data.updateGroup(existing, name, coachIds, users)
                        }
                    }) { savedGroup ->
                        groups = if (currentDialog.group == null) {
                            (groups + savedGroup).sortedBy { it.name.lowercase() }
                        } else {
                            groups.map { if (it.id == savedGroup.id) savedGroup else it }
                        }
                        if (currentDialog.group == null) {
                            writableGroups = writableGroups + savedGroup.id
                            reportableGroups = reportableGroups + savedGroup.id
                        }
                        dialog = null
                        message = null
                    }
                }
            }
        )
        is DialogState.DeleteGroup -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Obrisati grupu?") },
            text = { Text("Biće obrisana grupa „${currentDialog.group.name}“, djeca i njene evidencije uplata.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        runOperation({
                            if (demoMode) DemoData.deleteGroup(currentDialog.group.id)
                            else Data.deleteGroup(currentDialog.group.id, users)
                        }) {
                            val groupId = currentDialog.group.id
                            groups = groups.filterNot { it.id == groupId }
                            peopleByGroup = peopleByGroup - groupId
                            paymentsByMonth = paymentsByMonth.filterKeys { !it.startsWith("$groupId|") }
                            writableGroups = writableGroups - groupId
                            reportableGroups = reportableGroups - groupId
                            selectedGroup = null
                            dialog = null
                        }
                    }
                }) { Text("Obriši") }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Odustani") } }
        )
        is DialogState.DeletePerson -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Obrisati dijete?") },
            text = { Text("Biće obrisana osoba „${currentDialog.person.name}“ i njene evidencije uplata.") },
            confirmButton = {
                TextButton(onClick = {
                    val groupId = selectedGroup!!.id
                    scope.launch {
                        runOperation({
                            if (demoMode) DemoData.deletePerson(groupId, currentDialog.person.id)
                            else Data.deletePerson(groupId, currentDialog.person.id)
                        }) {
                            peopleByGroup = peopleByGroup + (
                                groupId to peopleByGroup[groupId].orEmpty().filterNot { it.id == currentDialog.person.id }
                            )
                            val prefix = "$groupId|"
                            paymentsByMonth = paymentsByMonth.mapValues { (key, payments) ->
                                if (key.startsWith(prefix)) payments - currentDialog.person.id else payments
                            }
                            dialog = null
                        }
                    }
                }) { Text("Obriši") }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Odustani") } }
        )
        is DialogState.UserEntry -> UserDialog(
            demoMode = demoMode,
            onDismiss = { dialog = null },
            onSave = { name, email, uid ->
                scope.launch {
                    runOperation({
                        if (demoMode) DemoData.createUser(name, email, uid)
                        else Data.createUser(name, email, uid)
                    }) { newUser ->
                        users = (users + newUser).sortedBy { it.name.lowercase() }
                        dialog = null
                        message = null
                    }
                }
            }
        )
        is DialogState.PersonEntry -> PersonDialog(
            group = currentDialog.group,
            person = currentDialog.person,
            onDismiss = { dialog = null },
            onSave = { name, amount ->
                scope.launch {
                    runOperation({
                        if (currentDialog.person == null) {
                            if (demoMode) DemoData.savePerson(currentDialog.group.id, name, amount)
                            else Data.savePerson(currentDialog.group.id, name, amount)
                        }
                        else if (demoMode) {
                            DemoData.updatePerson(currentDialog.group.id, currentDialog.person.id, name, amount)
                        } else Data.updatePerson(currentDialog.group.id, currentDialog.person.id, name, amount)
                    }) { savedPerson ->
                        val existing = peopleByGroup[currentDialog.group.id].orEmpty()
                        val updated = if (currentDialog.person == null) existing + savedPerson
                        else existing.map { if (it.id == savedPerson.id) savedPerson else it }
                        peopleByGroup = peopleByGroup + (currentDialog.group.id to updated)
                        dialog = null
                        message = null
                    }
                }
            }
        )
        is DialogState.PaymentEntry -> PaymentDialog(
            month = month,
            person = currentDialog.person,
            existing = currentDialog.payment,
            onDismiss = { dialog = null },
            onSave = { amount, note ->
                scope.launch {
                    val groupId = selectedGroup!!.id
                    val key = paymentCacheKey(groupId, month)
                    runOperation({
                        if (demoMode) {
                            val payment = DemoData.savePayment(groupId, currentDialog.person.id, month.toString(), amount, note, uid)
                            CashPaymentResult(
                                payment,
                                cashAccount.availableAmount + amount - (currentDialog.payment?.amount ?: 0.0)
                            )
                        } else {
                            Data.savePayment(groupId, currentDialog.person.id, month.toString(), amount, note)
                        }
                    }) { result ->
                        val savedPayment = result.payment
                        val updated = paymentsByMonth[key].orEmpty() + (currentDialog.person.id to savedPayment)
                        paymentsByMonth = paymentsByMonth + (key to updated)
                        cashAccount = cashAccount.copy(availableAmount = result.availableAmount)
                        dialog = null
                        message = null
                    }
                }
            }
        )
        is DialogState.AssignmentEntry -> AssignmentDialog(
            user = currentDialog.user,
            groups = currentDialog.groups,
            demoMode = demoMode,
            onDismiss = { dialog = null },
            onSave = { assignments ->
                scope.launch {
                    runOperation({
                        if (currentDialog.user.role == "cashier" &&
                            (assignments.size != groups.size || assignments.any { it.canRecord })) {
                            throw IllegalArgumentException("Blagajna mora imati sve grupe samo za pregled.")
                        }
                        if (demoMode) DemoData.replaceAssignments(currentDialog.user.id, assignments)
                        else Data.replaceAssignments(currentDialog.user.id, assignments, groups)
                    }) {
                        groups = groups.map { group ->
                            if (assignments.any { it.groupId == group.id && it.canRecord }) {
                                group.copy(coachIds = group.coachIds + currentDialog.user.id)
                            } else {
                                group.copy(coachIds = group.coachIds - currentDialog.user.id)
                            }
                        }
                        dialog = null
                        message = null
                    }
                }
            }
        )
        is DialogState.ConfirmCashHandover -> CashConfirmDialog(
            handover = currentDialog.handover,
            onDismiss = { dialog = null },
            onConfirm = { receivedAmount, note ->
                scope.launch {
                    runOperation({
                        Data.confirmCashHandover(currentDialog.handover.id, receivedAmount, note)
                        refreshCashData(currentUser ?: throw IllegalStateException("Korisnik nije prijavljen."))
                    }) {
                        dialog = null
                        message = "Predaja je potvrđena."
                    }
                }
            }
        )
        is DialogState.RejectCashHandover -> CashNoteDialog(
            title = "Odbiti predaju?",
            detail = "${currentDialog.handover.trainerName} · ${currentDialog.handover.expectedAmount.money()} KM",
            label = "Razlog odbijanja",
            confirmLabel = "Odbij",
            onDismiss = { dialog = null },
            onConfirm = { note ->
                scope.launch {
                    runOperation({
                        Data.rejectCashHandover(currentDialog.handover.id, note)
                        refreshCashData(currentUser ?: throw IllegalStateException("Korisnik nije prijavljen."))
                    }) {
                        dialog = null
                        message = "Predaja je odbijena; iznos je vraćen u stanje trenera."
                    }
                }
            }
        )
        is DialogState.ResolveCashDiscrepancy -> CashNoteDialog(
            title = if (currentDialog.discrepancy.direction == "surplus") "Razriješiti višak?" else "Otpisati manjak?",
            detail = "${currentDialog.discrepancy.trainerName} · ${currentDialog.discrepancy.differenceAmount.money()} KM",
            label = "Napomena o razrješenju",
            confirmLabel = if (currentDialog.discrepancy.direction == "surplus") "Razriješi višak" else "Otpiši manjak",
            onDismiss = { dialog = null },
            onConfirm = { note ->
                scope.launch {
                    runOperation({
                        Data.resolveCashDiscrepancy(currentDialog.discrepancy.id, note)
                        refreshCashData(currentUser ?: throw IllegalStateException("Korisnik nije prijavljen."))
                    }) {
                        dialog = null
                        message = "Razlika je označena kao razriješena."
                    }
                }
            }
        )
        is DialogState.SettleCashDiscrepancy -> CashSettleDialog(
            discrepancy = currentDialog.discrepancy,
            onDismiss = { dialog = null },
            onConfirm = { amount, note ->
                scope.launch {
                    runOperation({
                        val fullySettled = Data.settleCashDiscrepancy(
                            currentDialog.discrepancy.id,
                            amount,
                            note
                        )
                        refreshCashData(currentUser ?: throw IllegalStateException("Korisnik nije prijavljen."))
                        fullySettled
                    }) { fullySettled ->
                        dialog = null
                        message = if (fullySettled) {
                            "Manjak je u cijelosti predan i razriješen."
                        } else {
                            "Predaja ostatka je evidentirana."
                        }
                    }
                }
            }
        )
        null -> Unit
    }

    message?.let { text ->
        LaunchedEffect(text) {
            kotlinx.coroutines.delay(5000)
            if (message == text) message = null
        }
    }
}

private fun Any?.asStringSet(): Set<String> =
    (this as? List<*>)?.filterIsInstance<String>()?.toSet().orEmpty()

private fun paymentCacheKey(groupId: String, month: YearMonth): String = "$groupId|$month"

@Composable
private fun GroupScreen(
    modifier: Modifier,
    group: Group,
    people: List<Person>,
    payments: Map<String, Payment>,
    month: YearMonth,
    isAdmin: Boolean,
    canRecord: Boolean,
    canReport: Boolean,
    canReportAllGroups: Boolean,
    isGeneratingAllGroupsReport: Boolean,
    reportDataLoaded: Boolean,
    cashAccount: CashAccount,
    cashDiscrepancies: List<CashDiscrepancy>,
    message: String?,
    isLoading: Boolean,
    onMonthChange: (YearMonth) -> Unit,
    onRefresh: () -> Unit,
    onExportReport: () -> Unit,
    onExportAllGroupsReport: () -> Unit,
    onRequestCashHandover: () -> Unit,
    onRecord: (Person) -> Unit,
    onEditPerson: (Person) -> Unit,
    onAddPerson: () -> Unit,
    onDeletePerson: (Person) -> Unit
) {
    Box(modifier.fillMaxSize()) {
        Image(
            painter = painterResource(R.drawable.borac_logo),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 36.dp).alpha(0.14f)
        )
        Column(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp)) {
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            if (canRecord) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Gotovina kod vas", style = MaterialTheme.typography.labelMedium)
                                Text(
                                    "${(cashAccount.availableAmount - cashAccount.pendingAmount).money()} KM",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (cashAccount.availableAmount - cashAccount.pendingAmount < 0) {
                                        MaterialTheme.colorScheme.error
                                    } else MaterialTheme.colorScheme.primary
                                )
                                if (cashAccount.availableAmount - cashAccount.pendingAmount < 0) {
                                    Text("Saldo za poravnanje nakon korekcije.", style = MaterialTheme.typography.bodySmall)
                                }
                                if (cashAccount.pendingHandoverId != null) {
                                    Text(
                                        "Predaja čeka potvrdu: ${cashAccount.pendingAmount.money()} KM",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                            if (cashAccount.pendingHandoverId == null && cashAccount.availableToHandOver > 0) {
                                Button(
                                    onClick = onRequestCashHandover,
                                    enabled = !isLoading,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)
                                ) { Text("Predaj blagajni", style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                        if (cashDiscrepancies.isNotEmpty()) {
                            HorizontalDivider()
                            Text("Razlike za razjašnjenje", style = MaterialTheme.typography.labelMedium)
                            cashDiscrepancies.forEach { discrepancy ->
                                val isShortage = discrepancy.direction == "shortage"
                                Text(
                                    if (isShortage) {
                                        "Manjak: ${discrepancy.remainingAmount.money()} KM za predati"
                                    } else {
                                        "Višak: ${kotlin.math.abs(discrepancy.differenceAmount).money()} KM"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isShortage) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                )
                                Text("Napomena: ${discrepancy.note}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            Box(Modifier.fillMaxWidth().heightIn(min = 40.dp)) {
                Row(
                    Modifier.align(Alignment.Center),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = { onMonthChange(month.minusMonths(1)) },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) { Text("‹") }
                    Text(
                        month.format(MonthLabelFormatter).replaceFirstChar { it.titlecase(Locale("bs", "BA")) },
                        style = MaterialTheme.typography.titleMedium
                    )
                    TextButton(
                        onClick = { onMonthChange(month.plusMonths(1)) },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) { Text("›") }
                }
                TextButton(
                    onClick = onRefresh,
                    enabled = !isLoading,
                    modifier = Modifier.align(Alignment.CenterEnd),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                ) { Text("Osvježi", style = MaterialTheme.typography.labelMedium) }
            }
            if (isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
            val canAddPerson = isAdmin || canRecord
            val hasReportAction = canReport || canReportAllGroups
            if (hasReportAction || canAddPerson) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (canReportAllGroups) {
                        Button(
                            onClick = onExportAllGroupsReport,
                            enabled = !isLoading && !isGeneratingAllGroupsReport,
                            modifier = if (canAddPerson) Modifier.weight(1f).heightIn(min = 34.dp) else Modifier.heightIn(min = 34.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(
                                if (isGeneratingAllGroupsReport) "Pripremam..." else "Sve grupe · PDF",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    } else if (canReport) {
                        Button(
                            onClick = onExportReport,
                            enabled = !isLoading && reportDataLoaded,
                            modifier = if (canAddPerson) Modifier.weight(1f).heightIn(min = 34.dp) else Modifier.heightIn(min = 34.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Izvještaj · PDF", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    if (canAddPerson) TextButton(
                        onClick = onAddPerson,
                        modifier = if (hasReportAction) Modifier.weight(1f).heightIn(min = 34.dp) else Modifier.heightIn(min = 34.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text("+ Dodaj dijete", color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            if (people.isEmpty() && !isLoading) {
                Text("Nema evidentiranih osoba u ovoj grupi.", style = MaterialTheme.typography.bodySmall)
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(people, key = { it.id }) { person ->
                    val payment = payments[person.id]
                    val paidOn = payment?.let {
                        if (it.paidAt > 0) {
                            SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(it.paidAt))
                        } else {
                            "datum nije dostupan"
                        }
                    }
                    val isExempt = person.monthlyAmount <= 0.0
                    val isPartialPayment = payment != null && payment.amount < person.monthlyAmount
                    val paymentStatus = when {
                        isExempt && payment == null -> "Bez naplate"
                        payment == null -> "Nije evidentirano"
                        isPartialPayment -> "Djelimično"
                        else -> "Uplaćeno"
                    }
                    val statusBackground = when {
                        isExempt && payment == null -> MaterialTheme.colorScheme.surfaceVariant
                        payment == null -> Color(0xFFFFE8E6)
                        isPartialPayment -> Color(0xFFFFF2D6)
                        else -> Color(0xFFE8F2FC)
                    }
                    val statusForeground = when {
                        isExempt && payment == null -> MaterialTheme.colorScheme.onSurfaceVariant
                        payment == null -> MaterialTheme.colorScheme.secondary
                        isPartialPayment -> Color(0xFF855D0B)
                        else -> MaterialTheme.colorScheme.primary
                    }
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.68f)
                        )
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    person.name,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "${person.monthlyAmount.money()} KM",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = statusBackground,
                                    contentColor = statusForeground
                                ) {
                                    Text(
                                        paymentStatus,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1
                                    )
                                }
                                if (payment != null) {
                                    Text(
                                        "${payment.amount.money()} KM · $paidOn",
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (payment?.note?.isNotBlank() == true) {
                                Text(
                                    "Napomena: ${payment.note}",
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (canRecord && (!isExempt || payment != null)) Button(
                                    onClick = { onRecord(person) },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        if (payment == null) "Evidentiraj" else "Izmijeni",
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                                if (isAdmin || canRecord) {
                                    TextButton(
                                        onClick = { onEditPerson(person) },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                    ) { Text("Uredi", style = MaterialTheme.typography.labelMedium) }
                                }
                                if (isAdmin) TextButton(
                                    onClick = { onDeletePerson(person) },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.secondary)
                                ) {
                                    Text("Obriši", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CashDashboardScreen(
    modifier: Modifier,
    account: CashAccount,
    handovers: List<CashHandover>,
    discrepancies: List<CashDiscrepancy>,
    isAdmin: Boolean,
    isCashier: Boolean,
    isLoading: Boolean,
    message: String?,
    onRefresh: () -> Unit,
    onConfirm: (CashHandover) -> Unit,
    onReject: (CashHandover) -> Unit,
    onSettle: (CashDiscrepancy) -> Unit,
    onResolve: (CashDiscrepancy) -> Unit
) {
    LazyColumn(
        modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(if (isAdmin) "Upravljanje gotovinom" else "Stanje blagajne", style = MaterialTheme.typography.titleLarge)
                    if (!isAdmin) Text("${account.availableAmount.money()} KM potvrđeno", style = MaterialTheme.typography.titleMedium)
                }
                TextButton(onClick = onRefresh, enabled = !isLoading) { Text("Osvježi") }
            }
            message?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("Predaje na potvrdi", style = MaterialTheme.typography.titleMedium)
        }
        if (handovers.isEmpty()) {
            item { Text("Nema predaja koje čekaju potvrdu.", style = MaterialTheme.typography.bodySmall) }
        }
        items(handovers, key = { it.id }) { handover ->
            Card {
                Column(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(handover.trainerName, style = MaterialTheme.typography.titleSmall)
                    Text("Očekivano: ${handover.expectedAmount.money()} KM", style = MaterialTheme.typography.bodyMedium)
                    if (handover.createdAt > 0) {
                        Text(
                            SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(handover.createdAt)),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onConfirm(handover) }, enabled = !isLoading) {
                            Text("Prebroji i potvrdi")
                        }
                        TextButton(onClick = { onReject(handover) }, enabled = !isLoading) {
                            Text("Odbij")
                        }
                    }
                }
            }
        }
        item {
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("Otvorene razlike", style = MaterialTheme.typography.titleMedium)
        }
        if (discrepancies.isEmpty()) {
            item { Text("Nema otvorenih razlika.", style = MaterialTheme.typography.bodySmall) }
        }
        items(discrepancies, key = { it.id }) { discrepancy ->
            Card {
                Column(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val kind = if (discrepancy.differenceAmount > 0) "Manjak" else "Višak"
                    Text("${discrepancy.trainerName} · $kind ${kotlin.math.abs(discrepancy.differenceAmount).money()} KM")
                    Text(
                        "Očekivano ${discrepancy.expectedAmount.money()} KM · primljeno ${discrepancy.receivedAmount.money()} KM",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (discrepancy.direction == "shortage") {
                        Text(
                            "Naknadno primljeno ${discrepancy.settledAmount.money()} KM · preostalo ${discrepancy.remainingAmount.money()} KM",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Text("Napomena: ${discrepancy.note}", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (discrepancy.direction == "shortage") {
                            Button(onClick = { onSettle(discrepancy) }, enabled = !isLoading) {
                                Text("Evidentiraj ostatak")
                            }
                            if (isAdmin) {
                                TextButton(onClick = { onResolve(discrepancy) }, enabled = !isLoading) {
                                    Text("Otpiši manjak")
                                }
                            }
                        } else if (isAdmin || isCashier) {
                            TextButton(onClick = { onResolve(discrepancy) }, enabled = !isLoading) {
                                Text("Razriješi višak")
                            }
                        }
                    }
                }
            }
        }
    }
}

private sealed interface DialogState {
    data class GroupEntry(val group: Group? = null) : DialogState
    data class DeleteGroup(val group: Group) : DialogState
    data class DeletePerson(val person: Person) : DialogState
    data class ConfirmCashHandover(val handover: CashHandover) : DialogState
    data class RejectCashHandover(val handover: CashHandover) : DialogState
    data class SettleCashDiscrepancy(val discrepancy: CashDiscrepancy) : DialogState
    data class ResolveCashDiscrepancy(val discrepancy: CashDiscrepancy) : DialogState
    data object UserEntry : DialogState
    data class PersonEntry(val group: Group, val person: Person?) : DialogState
    data class PaymentEntry(val person: Person, val payment: Payment?) : DialogState
    data class AssignmentEntry(val user: AppUser, val groups: List<Group>) : DialogState
}

@Composable
private fun GroupDialog(
    group: Group?,
    users: List<AppUser>,
    onDismiss: () -> Unit,
    onSave: (String, Set<String>) -> Unit
) {
    var name by remember(group?.id) { mutableStateOf(group?.name.orEmpty()) }
    var selectedCoachIds by remember(group?.id) { mutableStateOf(group?.coachIds.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (group == null) "Nova grupa" else "Uredi grupu") },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(name, { name = it }, label = { Text("Naziv grupe") })
                Text("Treneri — odaberite najmanje jednog")
                users.filter { it.role != "admin" && it.role != "cashier" }.forEach { user ->
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(
                            checked = user.id in selectedCoachIds,
                            onCheckedChange = { checked ->
                                selectedCoachIds = if (checked) selectedCoachIds + user.id
                                else selectedCoachIds - user.id
                            }
                        )
                        Column {
                            Text(user.name)
                            Text(user.email, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (users.none { it.role != "admin" && it.role != "cashier" }) {
                    Text("Prvo kreirajte barem jedan korisnički nalog za trenera.")
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && selectedCoachIds.isNotEmpty(),
                onClick = { onSave(name, selectedCoachIds) }
            ) { Text("Sačuvaj") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Odustani") } })
}

@Composable
private fun UserDialog(
    demoMode: Boolean,
    onDismiss: () -> Unit,
    onSave: (String, String, String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var uid by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Novi korisnik") },
        text = { Column {
            if (!demoMode) Text(
                "Prvo kreirajte nalog u Firebase Authentication, pa ovdje unesite njegov UID. Lozinku ne unosite u aplikaciju.",
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedTextField(name, { name = it }, label = { Text("Ime i prezime") })
            OutlinedTextField(email, { email = it }, label = { Text("E-mail") })
            if (!demoMode) OutlinedTextField(uid, { uid = it }, label = { Text("Firebase Auth UID") })
        } },
        confirmButton = { TextButton(
            enabled = name.isNotBlank() && email.contains("@") && (demoMode || uid.isNotBlank()),
            onClick = { onSave(name, email, uid) }
        ) { Text(if (demoMode) "Kreiraj" else "Dodaj profil") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Odustani") } })
}

@Composable
private fun PersonDialog(group: Group, person: Person?, onDismiss: () -> Unit, onSave: (String, Double) -> Unit) {
    var name by remember { mutableStateOf(person?.name.orEmpty()) }
    var amount by remember { mutableStateOf(person?.monthlyAmount?.toString().orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (person == null) "Dodaj osobu · ${group.name}" else "Uredi osobu") },
        text = { Column {
            OutlinedTextField(name, { name = it }, label = { Text("Ime i prezime") })
            OutlinedTextField(amount, { amount = it }, label = { Text("Mjesečni iznos (KM)") })
            Text("Unesite 0 ako se ovoj osobi ne naplaćuje članarina.", style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(onClick = {
            val parsed = amount.replace(',', '.').toDoubleOrNull()
            if (name.isBlank() || parsed == null || parsed < 0) error = "Unesite ispravno ime i iznos."
            else onSave(name, parsed)
        }) { Text("Sačuvaj") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Odustani") } })
}

@Composable
private fun PaymentDialog(
    month: YearMonth,
    person: Person,
    existing: Payment?,
    onDismiss: () -> Unit,
    onSave: (Double, String) -> Unit
) {
    var amount by remember { mutableStateOf((existing?.amount ?: person.monthlyAmount).toString()) }
    var note by remember { mutableStateOf(existing?.note.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Uplata za $month") },
        text = { Column {
            Text(person.name)
            OutlinedTextField(amount, { amount = it }, label = { Text("Iznos (KM)") })
            OutlinedTextField(note, { note = it }, label = { Text("Napomena") })
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(onClick = {
            val parsed = amount.replace(',', '.').toDoubleOrNull()
            if (parsed == null || parsed <= 0) error = "Iznos mora biti veći od nule."
            else onSave(parsed, note)
        }) { Text("Sačuvaj uplatu") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Odustani") } })
}

@Composable
private fun CashConfirmDialog(
    handover: CashHandover,
    onDismiss: () -> Unit,
    onConfirm: (Double, String) -> Unit
) {
    var receivedAmount by remember(handover.id) { mutableStateOf(handover.expectedAmount.toString()) }
    var note by remember(handover.id) { mutableStateOf("") }
    var error by remember(handover.id) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Potvrda predaje") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${handover.trainerName} · očekivano ${handover.expectedAmount.money()} KM")
                OutlinedTextField(
                    receivedAmount,
                    { receivedAmount = it },
                    label = { Text("Stvarno primljeno (KM)") },
                    singleLine = true
                )
                OutlinedTextField(
                    note,
                    { note = it },
                    label = { Text("Napomena za razliku") },
                    minLines = 2
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsed = receivedAmount.replace(',', '.').toDoubleOrNull()
                if (parsed == null || parsed < 0 || !parsed.isFinite()) {
                    error = "Unesite ispravan primljeni iznos."
                } else if (kotlin.math.abs(parsed - handover.expectedAmount) >= 0.005 && note.isBlank()) {
                    error = "Za razliku u iznosu obavezno unesite napomenu."
                } else {
                    onConfirm(parsed, note.trim())
                }
            }) { Text("Potvrdi") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Odustani") } }
    )
}

@Composable
private fun CashSettleDialog(
    discrepancy: CashDiscrepancy,
    onDismiss: () -> Unit,
    onConfirm: (Double, String) -> Unit
) {
    var amount by remember(discrepancy.id) { mutableStateOf(discrepancy.remainingAmount.toString()) }
    var note by remember(discrepancy.id) { mutableStateOf("") }
    var error by remember(discrepancy.id) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Naknadna predaja manjka") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${discrepancy.trainerName} · preostalo ${discrepancy.remainingAmount.money()} KM")
                OutlinedTextField(
                    amount,
                    { amount = it },
                    label = { Text("Stvarno primljeno (KM)") },
                    singleLine = true
                )
                OutlinedTextField(
                    note,
                    { note = it },
                    label = { Text("Napomena") },
                    minLines = 2
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsed = amount.replace(',', '.').toDoubleOrNull()
                if (parsed == null || !parsed.isFinite() || parsed <= 0) {
                    error = "Unesite ispravan primljeni iznos."
                } else if (parsed - discrepancy.remainingAmount > 0.000001) {
                    error = "Iznos ne može biti veći od preostalog manjka."
                } else if (note.isBlank()) {
                    error = "Unesite napomenu za naknadnu predaju."
                } else {
                    onConfirm(parsed, note.trim())
                }
            }) { Text("Evidentiraj") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Odustani") } }
    )
}

@Composable
private fun CashNoteDialog(
    title: String,
    detail: String,
    label: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var note by remember(title, detail) { mutableStateOf("") }
    var error by remember(title, detail) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(detail)
                OutlinedTextField(note, { note = it }, label = { Text(label) }, minLines = 2)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (note.isBlank()) error = "Ova napomena je obavezna."
                else onConfirm(note.trim())
            }) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Odustani") } }
    )
}

@Composable
private fun AssignmentDialog(
    user: AppUser,
    groups: List<Group>,
    demoMode: Boolean,
    onDismiss: () -> Unit,
    onSave: (Set<Assignment>) -> Unit
) {
    var selected by remember { mutableStateOf<Set<Assignment>>(emptySet()) }
    var loaded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(user.id) {
        try {
            selected = if (demoMode) DemoData.assignments(user.id, groups) else Data.assignments(user.id, groups)
        } catch (e: Exception) {
            error = e.localizedMessage ?: "Prava pristupa se ne mogu učitati."
        } finally {
            loaded = true
        }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Prava pristupa · ${user.name}") },
        text = {
            if (!loaded) CircularProgressIndicator() else Column {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                groups.forEach { group ->
                    val assignment = selected.firstOrNull { it.groupId == group.id }
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(
                            checked = assignment != null,
                            enabled = user.role != "cashier" || assignment == null,
                            onCheckedChange = { checked ->
                                selected = if (checked) selected + Assignment(group.id, group.name, false, false)
                                else selected.filterNot { it.groupId == group.id }.toSet()
                            }
                        )
                        Text(group.name)
                    }
                    if (assignment != null && user.role != "cashier") Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        RadioButton(selected = !assignment.canRecord, onClick = {
                            selected = selected.filterNot { it.groupId == group.id }.toSet() +
                                Assignment(group.id, group.name, false, assignment.canReport)
                        })
                        Text("Samo pregled")
                        RadioButton(selected = assignment.canRecord, onClick = {
                            selected = selected.filterNot { it.groupId == group.id }.toSet() +
                                Assignment(group.id, group.name, true, assignment.canReport)
                        })
                        Text("Trener / unos uplata")
                    }
                    if (assignment != null) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(
                            checked = assignment.canReport,
                            onCheckedChange = { canReport ->
                                selected = selected.filterNot { it.groupId == group.id }.toSet() +
                                    Assignment(group.id, group.name, assignment.canRecord, canReport)
                            }
                        )
                        Text("Može praviti PDF izvještaj")
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = loaded && error == null, onClick = { onSave(selected) }) { Text("Sačuvaj") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Odustani") } })
}

private fun Double.money(): String = "%.2f".format(this)
