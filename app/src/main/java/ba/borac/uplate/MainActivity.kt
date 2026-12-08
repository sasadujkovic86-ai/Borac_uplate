package ba.borac.uplate

import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.functions.FirebaseFunctions
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.time.YearMonth
import org.json.JSONObject

private const val FUNCTIONS_REGION = "europe-west1"
private const val ANDROID_PACKAGE_NAME = "ba.borac.uplate"

data class AppUser(val id: String, val name: String, val email: String, val role: String)
data class Group(val id: String, val name: String, val coachIds: Set<String> = emptySet())
data class Person(val id: String, val name: String, val monthlyAmount: Double, val active: Boolean)
data class Payment(val amount: Double, val paidAt: Long, val note: String)
data class Assignment(val groupId: String, val groupName: String, val canRecord: Boolean, val canReport: Boolean)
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
        setContent { MaterialTheme { BoracApp() } }
    }
}

private object Data {
    private lateinit var db: FirebaseFirestore
    private lateinit var auth: FirebaseAuth
    private lateinit var functions: FirebaseFunctions

    fun connect(app: FirebaseApp) {
        db = FirebaseFirestore.getInstance(app)
        auth = FirebaseAuth.getInstance(app)
        functions = FirebaseFunctions.getInstance(app, FUNCTIONS_REGION)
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
        note: String,
        uid: String
    ): Payment {
        db.collection("groups").document(groupId).collection("monthlyPayments").document(month)
            .collection("payments").document(personId).set(
                mapOf(
                    "month" to month,
                    "groupId" to groupId,
                    "personId" to personId,
                    "amount" to amount,
                    "paidAt" to FieldValue.serverTimestamp(),
                    "note" to note,
                    "updatedBy" to uid,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
        return Payment(amount, System.currentTimeMillis(), note)
    }

    suspend fun saveGroup(name: String, coachIds: Set<String>): Group {
        require(coachIds.isNotEmpty()) { "Grupi morate dodijeliti najmanje jednog trenera." }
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
        batch.commit().await()
        return Group(ref.id, cleanName, coachIds)
    }

    suspend fun updateGroup(group: Group, name: String, coachIds: Set<String>, users: List<AppUser>): Group {
        require(coachIds.isNotEmpty()) { "Grupi morate dodijeliti najmanje jednog trenera." }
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
            val payments = db.collectionGroup("payments")
                .whereEqualTo("personId", person.id)
                .get().await()
            refs.addAll(payments.documents
                .filter { it.reference.path.startsWith("groups/$groupId/monthlyPayments/") }
                .map { it.reference })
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

    suspend fun createUser(name: String, email: String, password: String): AppUser {
        val result = functions.getHttpsCallable("createUser")
            .call(mapOf("name" to name.trim(), "email" to email.trim(), "password" to password))
            .await()
        val uid = ((result.getData() as? Map<*, *>)?.get("uid") as? String)
            ?: throw IllegalStateException("Server nije vratio ID kreiranog korisnika.")
        return AppUser(uid, name.trim(), email.trim(), "member")
    }

    fun signOut() = auth.signOut()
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
        Text("Poveži Firebase projekat", style = MaterialTheme.typography.headlineSmall)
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
    if (firebaseUser == null) LoginScreen(onDemo) else MainScreen(firebaseUser!!.uid, onEnterDemo = onDemo)
}

@Composable
private fun LoginScreen(onDemo: () -> Unit) {
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("Borac — evidencija uplata", style = MaterialTheme.typography.headlineSmall)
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
    onExitDemo: () -> Unit = {},
    onEnterDemo: () -> Unit = {}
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
            val unpaidPeople = selectedPeople.filter { selectedPayments[it.id] == null }
            pendingReportBytes = createUnpaidPaymentsPdf(group.name, month.toString(), unpaidPeople)
            val safeGroupName = group.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            pdfLauncher.launch("neplacene_uplate_${safeGroupName}_${month}.pdf")
        } catch (e: Exception) {
            message = e.localizedMessage ?: "PDF izvještaj nije moguće napraviti."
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

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(selectedGroup?.name ?: "Borac — uplate") },
            navigationIcon = {
                if (selectedGroup != null) TextButton(onClick = { selectedGroup = null }) { Text("← Nazad") }
            },
            actions = {
                if (demoMode) {
                    TextButton(onClick = onExitDemo) { Text("Izađi iz demo") }
                } else {
                    TextButton(onClick = onEnterDemo) { Text("Demo") }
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
                reportDataLoaded = reportDataLoaded,
                message = message,
                isLoading = loadingPeople || loadingPayments,
                onMonthChange = {
                    loadingPayments = paymentCacheKey(selectedGroup!!.id, it) !in paymentsByMonth
                    month = it
                },
                onRefresh = { refreshSelectedGroup() },
                onExportReport = { exportUnpaidReport(selectedGroup!!) },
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
                            existing == null -> Data.saveGroup(name, coachIds)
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
            onDismiss = { dialog = null },
            onSave = { name, email, password ->
                scope.launch {
                    runOperation({
                        if (demoMode) DemoData.createUser(name, email, password)
                        else Data.createUser(name, email, password)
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
                            DemoData.savePayment(groupId, currentDialog.person.id, month.toString(), amount, note, uid)
                        } else {
                            Data.savePayment(groupId, currentDialog.person.id, month.toString(), amount, note, uid)
                        }
                    }) { savedPayment ->
                        val updated = paymentsByMonth[key].orEmpty() + (currentDialog.person.id to savedPayment)
                        paymentsByMonth = paymentsByMonth + (key to updated)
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
    reportDataLoaded: Boolean,
    message: String?,
    isLoading: Boolean,
    onMonthChange: (YearMonth) -> Unit,
    onRefresh: () -> Unit,
    onExportReport: () -> Unit,
    onRecord: (Person) -> Unit,
    onEditPerson: (Person) -> Unit,
    onAddPerson: () -> Unit,
    onDeletePerson: (Person) -> Unit
) {
    Column(modifier.fillMaxSize().padding(16.dp)) {
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { onMonthChange(month.minusMonths(1)) }) { Text("‹") }
            Text(month.toString(), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = { onMonthChange(month.plusMonths(1)) }) { Text("›") }
        }
        TextButton(onClick = onRefresh, enabled = !isLoading) { Text("Osvježi podatke") }
        if (canReport) {
            Button(
                onClick = onExportReport,
                enabled = !isLoading && reportDataLoaded,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Izvještaj neplaćenih · PDF")
            }
            Text(
                "Prije izvoza osvježite podatke ako su drugi korisnici nedavno unosili uplate.",
                style = MaterialTheme.typography.bodySmall
            )
        }
        if (isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (isAdmin || canRecord) {
            Button(onClick = onAddPerson, modifier = Modifier.fillMaxWidth()) { Text("Dodaj dijete") }
        }
        if (people.isEmpty() && !isLoading) Text("Nema evidentiranih osoba u ovoj grupi.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(people, key = { it.id }) { person ->
                val payment = payments[person.id]
                Card {
                    Column(Modifier.fillMaxWidth().padding(14.dp)) {
                        Text(person.name, style = MaterialTheme.typography.titleMedium)
                        Text("Mjesečni iznos: ${person.monthlyAmount.money()} KM")
                        if (payment != null) {
                            val paidOn = if (payment.paidAt > 0) {
                                SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(payment.paidAt))
                            } else {
                                "datum nije dostupan"
                            }
                            val status = if (payment.amount < person.monthlyAmount) "Djelimično uplaćeno" else "Uplaćeno"
                            Text("$status: ${payment.amount.money()} KM · $paidOn")
                        } else {
                            Text("Nije evidentirano")
                        }
                        if (payment?.note?.isNotBlank() == true) Text("Napomena: ${payment.note}")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (canRecord) Button(onClick = { onRecord(person) }) {
                                Text(if (payment == null) "Evidentiraj uplatu" else "Izmijeni uplatu")
                            }
                            if (isAdmin || canRecord) {
                                TextButton(onClick = { onEditPerson(person) }) { Text("Uredi dijete / cijenu") }
                            }
                            if (isAdmin) TextButton(onClick = { onDeletePerson(person) }) { Text("Obriši") }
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
                users.filter { it.role != "admin" }.forEach { user ->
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
                if (users.none { it.role != "admin" }) {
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
private fun UserDialog(onDismiss: () -> Unit, onSave: (String, String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Novi korisnik") },
        text = { Column {
            OutlinedTextField(name, { name = it }, label = { Text("Ime i prezime") })
            OutlinedTextField(email, { email = it }, label = { Text("E-mail") })
            OutlinedTextField(password, { password = it }, label = { Text("Početna lozinka (min. 6 znakova)") })
        } },
        confirmButton = { TextButton(enabled = name.isNotBlank() && email.contains("@") && password.length >= 6,
            onClick = { onSave(name, email, password) }) { Text("Kreiraj") } },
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
                        Checkbox(checked = assignment != null, onCheckedChange = { checked ->
                            selected = if (checked) selected + Assignment(group.id, group.name, false, false)
                            else selected.filterNot { it.groupId == group.id }.toSet()
                        })
                        Text(group.name)
                    }
                    if (assignment != null) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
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
