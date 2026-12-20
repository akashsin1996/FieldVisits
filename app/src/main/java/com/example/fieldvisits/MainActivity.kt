package com.example.fieldvisits

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.example.fieldvisits.ui.theme.FieldVisitsTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.max

// ─── Domain Models ───────────────────────────────────────────────────────────

enum class SyncStatus {
    PENDING,
    SYNCING,
    SYNCED,
    FAILED
}

enum class VisitOutcome(val label: String) {
    INTERESTED("Interested"),
    FOLLOW_UP("Follow-up"),
    NOT_INTERESTED("Not Interested"),
    CLOSED("Shop Closed")
}

data class Visit(
    val id: String = UUID.randomUUID().toString(),
    val shopName: String,
    val outcome: VisitOutcome,
    val note: String,
    val photoPath: String? = null,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val syncStatus: SyncStatus = SyncStatus.PENDING,
    val retryCount: Int = 0
)

// ─── Connectivity & Fake Endpoint Stub ───────────────────────────────────────

fun interface NetworkChecker {
    fun hasSignal(): Boolean
}

class AndroidNetworkChecker(context: Context) : NetworkChecker {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    override fun hasSignal(): Boolean {
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        val hasTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        return hasTransport && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun observeSignalChanges(onChange: (Boolean) -> Unit): () -> Unit {
        onChange(hasSignal())
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onChange(hasSignal())
            }

            override fun onLost(network: Network) {
                onChange(hasSignal())
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                onChange(hasSignal())
            }
        }

        cm.registerNetworkCallback(request, callback)
        return {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }
}

interface VisitStore {
    fun getTodayVisits(): List<Visit>
    fun getUnsyncedVisits(): List<Visit>
    fun insertVisit(visit: Visit)
    fun updateSyncStatus(id: String, status: SyncStatus, retryCount: Int)
}

interface SyncClient {
    suspend fun upload(visit: Visit)
}

class FakeSyncApi(
    private val networkChecker: NetworkChecker,
    private val authTokenProvider: () -> String? = { "stub-field-agent-token" },
    var latencyMillis: Long = 450L
) : SyncClient {
    override suspend fun upload(visit: Visit) {
        if (latencyMillis > 0) delay(latencyMillis)
        if (!networkChecker.hasSignal()) {
            throw IOException("No signal while syncing ${visit.shopName}")
        }
        val token = authTokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing stub auth token")
        if (token.isEmpty()) throw IllegalStateException("Invalid token")
    }
}

class SyncEngine(
    private val store: VisitStore,
    private val syncClient: SyncClient,
    private val maxAttempts: Int = 2,
    private val retryDelayMillis: Long = 350L,
    private val onProgress: (suspend () -> Unit)? = null
) {
    fun saveVisitLocally(
        shopName: String,
        outcome: VisitOutcome,
        note: String,
        photoPath: String?
    ): Visit {
        val visit = Visit(
            shopName = shopName.trim(),
            outcome = outcome,
            note = note.trim(),
            photoPath = photoPath,
            syncStatus = SyncStatus.PENDING
        )
        store.insertVisit(visit)
        return visit
    }

    suspend fun syncPendingVisits() {
        val pending = store.getUnsyncedVisits().sortedBy { it.createdAtMillis }
        for (visit in pending) {
            var attempts = visit.retryCount
            store.updateSyncStatus(visit.id, SyncStatus.SYNCING, attempts)
            onProgress?.invoke()

            var synced = false
            for (attempt in 1..maxAttempts) {
                try {
                    syncClient.upload(visit)
                    store.updateSyncStatus(visit.id, SyncStatus.SYNCED, attempts)
                    synced = true
                    break
                } catch (_: Exception) {
                    attempts++
                    if (attempt < maxAttempts && retryDelayMillis > 0) {
                        delay(retryDelayMillis * attempt)
                    }
                }
            }

            if (!synced) {
                store.updateSyncStatus(visit.id, SyncStatus.FAILED, attempts)
            }
            onProgress?.invoke()
        }
    }
}

// ─── Local SQLite Persistence ────────────────────────────────────────────────

private class VisitDbHelper(context: Context) :
    SQLiteOpenHelper(context, "field_visits.db", null, 2), VisitStore {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE visits (
                id TEXT PRIMARY KEY,
                shop_name TEXT NOT NULL,
                outcome TEXT NOT NULL,
                note TEXT NOT NULL,
                photo_path TEXT,
                created_at INTEGER NOT NULL,
                sync_status TEXT NOT NULL,
                retry_count INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS visits")
        onCreate(db)
    }

    override fun getTodayVisits(): List<Visit> {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val list = mutableListOf<Visit>()
        readableDatabase.query(
            "visits",
            null,
            "created_at >= ?",
            arrayOf(cal.timeInMillis.toString()),
            null,
            null,
            "created_at DESC"
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    Visit(
                        id = c.getString(c.getColumnIndexOrThrow("id")),
                        shopName = c.getString(c.getColumnIndexOrThrow("shop_name")),
                        outcome = VisitOutcome.valueOf(c.getString(c.getColumnIndexOrThrow("outcome"))),
                        note = c.getString(c.getColumnIndexOrThrow("note")),
                        photoPath = c.getString(c.getColumnIndexOrThrow("photo_path")),
                        createdAtMillis = c.getLong(c.getColumnIndexOrThrow("created_at")),
                        syncStatus = SyncStatus.valueOf(c.getString(c.getColumnIndexOrThrow("sync_status"))),
                        retryCount = c.getInt(c.getColumnIndexOrThrow("retry_count"))
                    )
                )
            }
        }
        return list
    }

    override fun getUnsyncedVisits(): List<Visit> =
        getTodayVisits().filter { it.syncStatus != SyncStatus.SYNCED }

    override fun insertVisit(visit: Visit) {
        val values = ContentValues().apply {
            put("id", visit.id)
            put("shop_name", visit.shopName)
            put("outcome", visit.outcome.name)
            put("note", visit.note)
            put("photo_path", visit.photoPath)
            put("created_at", visit.createdAtMillis)
            put("sync_status", visit.syncStatus.name)
            put("retry_count", visit.retryCount)
        }
        writableDatabase.insertWithOnConflict("visits", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun updateSyncStatus(id: String, status: SyncStatus, retryCount: Int) {
        val values = ContentValues().apply {
            put("sync_status", status.name)
            put("retry_count", retryCount)
        }
        writableDatabase.update("visits", values, "id = ?", arrayOf(id))
    }
}

private fun decodeSampledBitmap(path: String, reqWidth: Int = 800, reqHeight: Int = 450): Bitmap? {
    val file = File(path)
    if (!file.exists()) return null

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var inSampleSize = 1
    if (bounds.outHeight > reqHeight || bounds.outWidth > reqWidth) {
        val halfHeight = bounds.outHeight / 2
        val halfWidth = bounds.outWidth / 2
        while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
            inSampleSize *= 2
        }
    }
    inSampleSize = max(1, inSampleSize)

    return BitmapFactory.decodeFile(
        path,
        BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
    )
}

// ─── Activity Entry Point ────────────────────────────────────────────────────

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val appContext = applicationContext
        val db = VisitDbHelper(appContext)
        val networkChecker = AndroidNetworkChecker(appContext)
        val fakeApi = FakeSyncApi(networkChecker = networkChecker)

        setContent {
            FieldVisitsTheme {
                FieldVisitsApp(
                    db = db,
                    networkChecker = networkChecker,
                    fakeApi = fakeApi
                )
            }
        }
    }
}

@Composable
private fun FieldVisitsApp(
    db: VisitDbHelper,
    networkChecker: AndroidNetworkChecker,
    fakeApi: FakeSyncApi
) {
    val scope = rememberCoroutineScope()

    var visits by remember { mutableStateOf<List<Visit>>(emptyList()) }
    var isOnline by remember { mutableStateOf(networkChecker.hasSignal()) }
    var isSyncing by remember { mutableStateOf(false) }
    var showLogForm by remember { mutableStateOf(false) }

    suspend fun refreshVisits() {
        val latest = withContext(Dispatchers.IO) { db.getTodayVisits() }
        visits = latest
    }

    val syncEngine = remember(db, fakeApi) {
        SyncEngine(
            store = db,
            syncClient = fakeApi,
            onProgress = { refreshVisits() }
        )
    }

    fun triggerSync() {
        if (isSyncing) return
        scope.launch {
            isOnline = networkChecker.hasSignal()
            isSyncing = true
            withContext(Dispatchers.IO) {
                syncEngine.syncPendingVisits()
            }
            refreshVisits()
            isOnline = networkChecker.hasSignal()
            isSyncing = false
        }
    }

    DisposableEffect(networkChecker) {
        val stopObserving = networkChecker.observeSignalChanges { onlineNow ->
            val wasOffline = !isOnline
            isOnline = onlineNow
            if (wasOffline && onlineNow) {
                triggerSync()
            }
        }
        onDispose { stopObserving() }
    }

    LaunchedEffect(Unit) {
        refreshVisits()
        if (networkChecker.hasSignal()) {
            triggerSync()
        }
    }

    if (showLogForm) {
        LogVisitScreen(
            onBack = { showLogForm = false },
            onSave = { shopName, outcome, note, photoPath ->
                scope.launch {
                    withContext(Dispatchers.IO) {
                        syncEngine.saveVisitLocally(shopName, outcome, note, photoPath)
                    }
                    refreshVisits()
                    showLogForm = false
                    triggerSync()
                }
            }
        )
    } else {
        TodayVisitsScreen(
            visits = visits,
            isOnline = isOnline,
            isSyncing = isSyncing,
            onRefreshSignal = {
                isOnline = networkChecker.hasSignal()
                if (isOnline) triggerSync()
            },
            onRetrySync = { triggerSync() },
            onAddVisitClick = { showLogForm = true }
        )
    }
}

// ─── Screen 1: Today's Visits ────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TodayVisitsScreen(
    visits: List<Visit>,
    isOnline: Boolean,
    isSyncing: Boolean,
    onRefreshSignal: () -> Unit,
    onRetrySync: () -> Unit,
    onAddVisitClick: () -> Unit
) {
    val unsyncedCount = visits.count { it.syncStatus != SyncStatus.SYNCED }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Today's Visits (${visits.size})") },
                actions = {
                    FilterChip(
                        selected = isOnline,
                        onClick = onRefreshSignal,
                        label = { Text(if (isOnline) "Online" else "Offline") },
                        modifier = Modifier.padding(end = 12.dp)
                    )
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onAddVisitClick,
                text = { Text("Log Visit") },
                icon = { Text("+", style = MaterialTheme.typography.titleLarge) }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (unsyncedCount > 0) {
                Surface(
                    color = if (isOnline) MaterialTheme.colorScheme.secondaryContainer
                    else MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = when {
                                isSyncing -> "Syncing $unsyncedCount visit(s)..."
                                !isOnline -> "$unsyncedCount visit(s) saved offline — no signal"
                                else -> "$unsyncedCount visit(s) waiting to sync"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        if (!isSyncing) {
                            TextButton(onClick = onRetrySync) {
                                Text("Retry")
                            }
                        }
                    }
                }
            }

            if (visits.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "No visits logged today.\nTap \"Log Visit\" to add one.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(visits, key = { it.id }) { visit ->
                        VisitCard(visit = visit, onRetry = onRetrySync)
                    }
                }
            }
        }
    }
}

@Composable
private fun VisitCard(visit: Visit, onRetry: () -> Unit) {
    val timeText = remember(visit.createdAtMillis) {
        SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(visit.createdAtMillis))
    }
    val bitmap = remember(visit.photoPath) {
        visit.photoPath?.let { decodeSampledBitmap(it)?.asImageBitmap() }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = visit.shopName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                AssistChip(
                    onClick = {
                        if (visit.syncStatus == SyncStatus.FAILED || visit.syncStatus == SyncStatus.PENDING) {
                            onRetry()
                        }
                    },
                    label = {
                        Text(
                            text = when (visit.syncStatus) {
                                SyncStatus.SYNCED -> "Synced"
                                SyncStatus.SYNCING -> "Syncing..."
                                SyncStatus.PENDING -> "Pending"
                                SyncStatus.FAILED -> "Retry"
                            },
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                )
            }

            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "${visit.outcome.label} • $timeText",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (bitmap != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Image(
                    bitmap = bitmap,
                    contentDescription = "Shop front photo for ${visit.shopName}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(150.dp)
                        .clip(RoundedCornerShape(8.dp))
                )
            }

            if (visit.note.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = visit.note, style = MaterialTheme.typography.bodyMedium)
            }

            if (visit.syncStatus == SyncStatus.FAILED) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Failed after ${visit.retryCount} attempt(s) — saved safely on phone",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

// ─── Screen 2: Log a Visit ───────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun LogVisitScreen(
    onBack: () -> Unit,
    onSave: (shopName: String, outcome: VisitOutcome, note: String, photoPath: String?) -> Unit
) {
    val context = LocalContext.current
    var shopName by remember { mutableStateOf("") }
    var selectedOutcome by remember { mutableStateOf(VisitOutcome.INTERESTED) }
    var note by remember { mutableStateOf("") }
    var capturedPhotoPath by remember { mutableStateOf<String?>(null) }
    var pendingPhotoFile by remember { mutableStateOf<File?>(null) }

    val takePictureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        if (success) {
            capturedPhotoPath = pendingPhotoFile?.absolutePath
        } else {
            pendingPhotoFile?.delete()
            pendingPhotoFile = null
        }
    }

    fun launchCamera() {
        val dir = File(context.filesDir, "shop_photos").apply { mkdirs() }
        val photoFile = File(dir, "visit_${UUID.randomUUID()}.jpg")
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            photoFile
        )
        pendingPhotoFile = photoFile
        takePictureLauncher.launch(uri)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Log Shop Visit") },
                navigationIcon = {
                    TextButton(onClick = onBack) {
                        Text("Back")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            OutlinedTextField(
                value = shopName,
                onValueChange = { shopName = it },
                label = { Text("Shop name *") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Outcome", style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VisitOutcome.entries.forEach { outcome ->
                        FilterChip(
                            selected = selectedOutcome == outcome,
                            onClick = { selectedOutcome = outcome },
                            label = { Text(outcome.label) }
                        )
                    }
                }
            }

            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text("Note (optional)") },
                minLines = 3,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(onClick = { launchCamera() }) {
                    Text(if (capturedPhotoPath == null) "Add Shop Photo" else "Retake Photo")
                }
                if (capturedPhotoPath != null) {
                    Text(
                        text = "Photo attached",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            Button(
                onClick = { onSave(shopName, selectedOutcome, note, capturedPhotoPath) },
                enabled = shopName.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Text("Save Visit")
            }
        }
    }
}
