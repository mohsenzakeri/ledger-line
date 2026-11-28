package com.mohsenzakeri.ledgerline

import android.os.Bundle
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.util.UUID
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.History
import androidx.compose.foundation.lazy.itemsIndexed
import java.time.YearMonth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.KeyboardCapitalization
import java.time.ZoneOffset
import java.time.Instant
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mohsenzakeri.ledgerline.data.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.math.BigDecimal
import java.math.RoundingMode

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dao = LedgerDatabase.get(this).ledgerDao()
        setContent { LedgerLineApp(dao) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CategoryDropdown(
    label: String,
    value: String,
    options: List<String>,
    onSelect: (String) -> Unit,
    onAdd: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var newCategory by remember { mutableStateOf("") }

    Column {
        OutlinedTextField(
            value = if (expanded) query else value,
            onValueChange = { query = it; expanded = true },
            placeholder = { Text("Search " + label) },
            label = { Text(label) },
            singleLine = true,
            trailingIcon = {
                TextButton(onClick = { expanded = !expanded; query = "" }) {
                    Text(if (expanded) "Close" else "Choose")
                }
            },
            modifier = Modifier.fillMaxWidth()
        )
        if (expanded) {
            val matches = options.filter { it.contains(query, ignoreCase = true) }
            Column(Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                if (matches.isEmpty()) Text("No matching options", modifier = Modifier.padding(12.dp))
                matches.forEach { option ->
                    DropdownMenuItem(text = { Text(option) }, onClick = { onSelect(option); expanded = false; query = "" })
                }
                HorizontalDivider()
                DropdownMenuItem(text = { Text("+ Add new…") }, onClick = {
                    newCategory = query
                    expanded = false
                    showAddDialog = true
                })
            }
        }
    }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Add $label") },
            text = {
                OutlinedTextField(value = newCategory, onValueChange = { newCategory = it }, label = { Text("Name") }, singleLine = true)
            },
            confirmButton = {
                TextButton(onClick = {
                    val cleaned = newCategory.trim()
                    if (cleaned.isNotEmpty()) onAdd(cleaned)
                    showAddDialog = false
                }) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = { showAddDialog = false }) { Text("Cancel") } }
        )
    }
}

private data class DraftLine(
    val amount: String = "",
    val category: String = "",
    val secondary: String = "",
    val necessity: Int = 3,
    val details: String = "",
    val notes: String = "",
    val paymentMethod: String? = null
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LedgerLineApp(dao: LedgerDao) {
    var screen by remember { mutableStateOf("home") }
    var historyMonth by remember { mutableStateOf<String?>(null) }
    var editingId by remember { mutableStateOf<Long?>(null) }
    var deleteId by remember { mutableStateOf<Long?>(null) }
    var search by remember { mutableStateOf("") }
    var period by remember { mutableStateOf("Month") }
    var historyCategory by remember { mutableStateOf("All") }
    var date by remember { mutableStateOf(LocalDate.now().toString()) }
    var showDatePicker by remember { mutableStateOf(false) }
    var retailer by remember { mutableStateOf("") }
    var receiptTotal by remember { mutableStateOf("") }
    var receiptPhoto by remember { mutableStateOf<String?>(null) }
    var viewingPhoto by remember { mutableStateOf<String?>(null) }
    var lines by remember { mutableStateOf(listOf(DraftLine())) }
    var purchasePaymentMethod by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var cloudEmail by remember { mutableStateOf("") }
    var cloudPassword by remember { mutableStateOf("") }
    var cloudBusy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val cloud = remember { CloudCache(context.applicationContext) }
    var cloudReady by remember { mutableStateOf(false) }
    var syncError by remember { mutableStateOf<String?>(null) }
    var lastSync by remember { mutableStateOf<String?>(null) }
    val syncRequests = remember { kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) syncRequests.trySend(Unit)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(screen) {
        if (screen != "add") syncRequests.trySend(Unit)
    }
    LaunchedEffect(Unit) {
        while (true) {
            if (!cloudBusy && screen != "add" && deleteId == null &&
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                cloudBusy = true
                try {
                    cloudReady = withContext(Dispatchers.IO) { cloud.reconnectAndRefresh() }
                    syncError = null
                    if (cloudReady) lastSync = java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { cloudReady = false; syncError = e.message ?: "Connection unavailable" }
                finally { cloudBusy = false }
            }
            kotlinx.coroutines.withTimeoutOrNull(if (cloudReady) 15000L else 5000L) { syncRequests.receive() }
        }
    }
    val preferences = remember { context.getSharedPreferences("ledgerline_preferences", android.content.Context.MODE_PRIVATE) }
    val defaultCategories = listOf("bills", "administration", "groceries", "food", "health", "snacks", "transportation", "entertainment", "home", "clothes", "vacation", "decoration", "wedding", "beauty", "socializing")
    var categories by remember { mutableStateOf(preferences.getString("categories", defaultCategories.joinToString("\n"))!!.lines().filter { it.isNotBlank() }) }
    var secondaryCategories by remember { mutableStateOf(preferences.getString("secondary_categories", "food\ndecoration\nsubscription\nsocializing\ntransportation")!!.lines().filter { it.isNotBlank() }) }
    val purchases by dao.observePurchases().collectAsStateWithLifecycle(emptyList())
    val total by dao.observeTotalSpent().collectAsStateWithLifecycle(0.0)
    val categoryTotals by dao.observeCategoryTotals().collectAsStateWithLifecycle(emptyList())
    val allEntries by dao.observeAllEntries().collectAsStateWithLifecycle(emptyList())
    var customMethods by remember { mutableStateOf(preferences.getStringSet("payment_methods", emptySet())!!.toSet()) }
    var hiddenMethods by remember { mutableStateOf(preferences.getStringSet("hidden_payment_methods", emptySet())!!.toSet()) }
    var preferenceError by remember { mutableStateOf<String?>(null) }
    var preferenceRevision by remember { mutableStateOf(0) }
    val prefQueue = remember { mutableListOf<org.json.JSONObject>() }
    fun queuePreference(key: String, value: String, unhide: Boolean = false) {
        val patch = org.json.JSONObject().put(key,org.json.JSONArray(listOf(value)))
        if (unhide) patch.put("unhide_payment_methods",org.json.JSONArray(listOf(value.lowercase())))
        prefQueue.add(patch)
        preferences.edit().putString("pending_cloud_preferences",org.json.JSONArray(prefQueue).toString()).apply()
        preferenceRevision++
    }
    LaunchedEffect(Unit) {
        val pending = org.json.JSONArray(preferences.getString("pending_cloud_preferences","[]"))
        for (i in 0 until pending.length()) prefQueue.add(pending.getJSONObject(i))
        if (!preferences.getBoolean("cloud_preferences_seeded",false)) {
            prefQueue.add(org.json.JSONObject().put("categories",org.json.JSONArray(categories))
                .put("secondary_categories",org.json.JSONArray(secondaryCategories))
                .put("payment_methods",org.json.JSONArray(customMethods.toList()))
                .put("hidden_payment_methods",org.json.JSONArray(hiddenMethods.toList())))
        }
        preferenceRevision++
    }
    LaunchedEffect(cloudReady, lastSync, preferenceRevision, screen) {
        if (cloudReady && !cloudBusy && screen != "add") {
            cloudBusy = true
            try {
                var result = withContext(Dispatchers.IO) { cloud.mergePreferences(org.json.JSONObject()) }
                while (prefQueue.isNotEmpty()) {
                    val patch = prefQueue.first()
                    result = withContext(Dispatchers.IO) { cloud.mergePreferences(patch) }
                    prefQueue.removeAt(0)
                    preferences.edit().putString("pending_cloud_preferences",org.json.JSONArray(prefQueue).toString()).apply()
                }
                fun values(key: String): List<String> {
                    val arr = result.optJSONArray(key) ?: return emptyList()
                    return (0 until arr.length()).map { arr.getString(it) }
                }
                categories = (categories + values("categories")).distinctBy { it.lowercase() }
                secondaryCategories = (secondaryCategories + values("secondary_categories")).distinctBy { it.lowercase() }
                customMethods = values("payment_methods").toSet()
                hiddenMethods = values("hidden_payment_methods").toSet()
                preferences.edit().putString("categories",categories.joinToString("\n"))
                    .putString("secondary_categories",secondaryCategories.joinToString("\n"))
                    .putStringSet("payment_methods",customMethods).putStringSet("hidden_payment_methods",hiddenMethods)
                    .putBoolean("cloud_preferences_seeded",true).apply()
                preferenceError = null
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { preferenceError = e.message }
            finally { cloudBusy = false }
        }
    }
    val paymentMethods = (allEntries.map { it.paymentMethod.trim() } + customMethods)
        .filter { it.isNotBlank() && it.lowercase() !in hiddenMethods }
        .distinctBy { it.lowercase() }.sortedBy { it.lowercase() }
    fun addPaymentMethod(value: String) {
        val cleaned = value.trim()
        if (cleaned.isNotBlank()) {
            queuePreference("payment_methods",cleaned,true)
            customMethods = customMethods + cleaned
            hiddenMethods = hiddenMethods - cleaned.lowercase()
            preferences.edit().putStringSet("payment_methods", customMethods).putStringSet("hidden_payment_methods", hiddenMethods).apply()
        }
    }
    fun removePaymentMethod(value: String) {
        customMethods = customMethods.filterNot { it.equals(value, true) }.toSet()
        queuePreference("hidden_payment_methods",value.lowercase())
        hiddenMethods = hiddenMethods + value.lowercase()
        preferences.edit().putStringSet("payment_methods", customMethods).putStringSet("hidden_payment_methods", hiddenMethods).apply()
    }
    var methodEditor by remember { mutableStateOf<String?>(null) }
    var methodName by remember { mutableStateOf("") }
    if (methodEditor != null) {
        AlertDialog(onDismissRequest = { methodEditor = null },
            title = { Text(if (methodEditor == "") "Add payment method" else "Rename payment method") },
            text = { OutlinedTextField(value = methodName, onValueChange = { methodName = it }, label = { Text("Name") }, singleLine = true) },
            confirmButton = { TextButton(enabled = methodName.isNotBlank(), onClick = {
                val old = methodEditor.orEmpty()
                if (old.isNotBlank() && !old.equals(methodName.trim(), true)) removePaymentMethod(old)
                addPaymentMethod(methodName)
                methodEditor = null
            }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { methodEditor = null }) { Text("Cancel") } })
    }
    val receiptAmount = AmountMath.evaluate(receiptTotal)
    val computedFirstAmount = if (receiptAmount != null && lines.isNotEmpty()) {
        val earlier = lines.drop(1).map { AmountMath.evaluate(it.amount) }
        if (earlier.all { it != null }) receiptAmount.subtract(earlier.filterNotNull().fold(BigDecimal.ZERO, BigDecimal::add)).setScale(2, RoundingMode.HALF_UP) else null
    } else null
    val spendingByPurchase = remember(allEntries) { allEntries.groupBy { it.purchaseId }.mapValues { (_, entries) -> entries.sumOf { it.amount } } }
    var pendingCameraPhoto by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val takeReceiptPhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        pendingCameraPhoto?.let { name ->
            val file = File(File(context.filesDir, "receipts"), name)
            if (success && file.length() > 0) receiptPhoto = name else file.delete()
        }
        pendingCameraPhoto = null
    }
    val chooseReceiptPhoto = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            try {
                receiptPhoto = withContext(Dispatchers.IO) {
                    val dir = File(context.filesDir, "receipts").apply { mkdirs() }
                    val file = File(dir, UUID.randomUUID().toString() + ".jpg")
                    try {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
                        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Invalid image" }
                        var sample = 1
                        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2400) sample *= 2
                        val bitmap = context.contentResolver.openInputStream(uri)!!.use {
                            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                        } ?: error("Unable to read image")
                        file.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it)) }
                        bitmap.recycle()
                        file.name
                    } catch (e: Exception) { file.delete(); throw e }
                }
            } catch (e: Exception) { message = "Receipt photo failed: " + e.message }
        }
    }
    var pendingImport by remember { mutableStateOf<Pair<org.json.JSONArray,org.json.JSONArray>?>(null) }
    var approvedImports by remember { mutableStateOf(setOf<String>()) }
    pendingImport?.let { (batch,review) ->
        AlertDialog(onDismissRequest = { pendingImport = null },
            title = { Text("Review CSV import") },
            text = { Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                for (i in 0 until review.length()) {
                    val item = review.getJSONObject(i)
                    val kind = item.getString("kind")
                    val id = item.getString("id")
                    if (kind == "exact" || kind == "possible") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = id in approvedImports, onCheckedChange = { checked -> approvedImports = if (checked) approvedImports + id else approvedImports - id })
                            Text(kind + ": " + item.getString("date") + " · " + item.getString("retailer") + " · $" + item.getString("total"))
                        }
                    } else Text(kind + ": " + item.getString("retailer") + " · " + item.getString("date"))
                }
            } },
            confirmButton = { TextButton(enabled = !cloudBusy, onClick = {
                val approved = org.json.JSONArray(approvedImports.toList())
                pendingImport = null
                cloudBusy = true
                scope.launch {
                    try {
                        val count = withContext(Dispatchers.IO) { cloud.importReviewed(batch,approved) }
                        message = "Imported " + count + " new purchases"
                        withContext(Dispatchers.IO) { cloud.refresh() }
                    } catch (e: Exception) { message = "Import or refresh failed: " + e.message }
                    finally { cloudBusy = false }
                }
            }) { Text("Import new and approved") } },
            dismissButton = { TextButton(onClick = { pendingImport = null }) { Text("Cancel") } })
    }
    val importCsv = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            if (!cloudReady || cloudBusy) { message = "Connect to cloud before importing"; return@launch }
            cloudBusy = true
            try {
                val parsed = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)!!.bufferedReader().use { LedgerCsv.readRows(it) }
                }
                val validated = parsed.mapIndexed { index, row ->
                    val amount = LedgerCsv.parseAmount(row.getValue("Amount"))
                        ?: error("Invalid amount on CSV row " + (index + 2))
                    require(amount > 0 && amount.isFinite()) { "Invalid amount on CSV row " + (index + 2) }
                    val normalizedDate = runCatching { LedgerCsv.normalizeDate(row.getValue("Date")) }.getOrElse { error("Invalid date on CSV row " + (index + 2)) }
                    require(row.getValue("Category").isNotBlank()) { "Missing category on CSV row " + (index + 2) }
                    val necessityText = row.getValue("Necessity").trim()
                    require(necessityText.isBlank() || necessityText.toIntOrNull() in 1..5) { "Invalid necessity on CSV row " + (index + 2) }
                    (row + ("Date" to normalizedDate)) to amount
                }
                approvedImports = emptySet()
                pendingImport = withContext(Dispatchers.IO) { cloud.prepareCsv(validated) }
            } catch (e: Exception) { message = "Import failed: ${e.message}" }
            finally { cloudBusy = false }
        }
    }
    val exportFullBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            if (cloudBusy) { message = "Wait for the current operation"; return@launch }
            cloudBusy = true
            try {
                val missing = withContext(Dispatchers.IO) { FullBackup.export(context,uri) }
                message = if (missing == 0) "Full ZIP backup exported" else "Backup exported; " + missing + " referenced photos missing locally"
            } catch (e: Exception) { message = "Backup failed: " + e.message }
            finally { cloudBusy = false }
        }
    }
    val exportCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) scope.launch {
            try {
                val byId = dao.getAllPurchases().associateBy { it.id }
                val rows = dao.getAllEntries()
                    .sortedWith(compareBy({ byId[it.purchaseId]?.date.orEmpty() }, { it.purchaseId }, { it.id }))
                    .mapNotNull { e ->
                    val p = byId[e.purchaseId] ?: return@mapNotNull null
                    listOf(p.date, e.amount.toString(), e.paymentMethod, e.category, e.secondaryCategory,
                        e.necessity?.toString() ?: "", p.retailer, e.details, e.moreInformation, p.id.toString())
                }
                context.contentResolver.openOutputStream(uri)!!.bufferedWriter().use { it.write(LedgerCsv.encode(rows)) }
                message = "CSV exported"
            } catch (e: Exception) { message = "Export failed: ${e.message}" }
        }
    }

    if (viewingPhoto != null) {
        val photo = viewingPhoto!!
        val bitmap = remember(photo) {
            BitmapFactory.decodeFile(File(File(context.filesDir, "receipts"), photo).absolutePath)
        }
        AlertDialog(onDismissRequest = { viewingPhoto = null },
            title = { Text("Receipt photo") },
            text = { if (bitmap != null) Image(bitmap.asImageBitmap(), contentDescription = "Receipt photo", modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp)) else Text("Photo unavailable") },
            confirmButton = { TextButton(onClick = { viewingPhoto = null }) { Text("Close") } })
    }
    if (showDatePicker) {
        val initialDate = runCatching { LocalDate.parse(date) }.getOrDefault(LocalDate.now())
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = initialDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = { TextButton(onClick = {
                pickerState.selectedDateMillis?.let {
                    date = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString()
                }
                showDatePicker = false
            }) { Text("OK") } },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text("Cancel") } }
        ) { DatePicker(state = pickerState) }
    }
    if (deleteId != null) AlertDialog(
        onDismissRequest = { deleteId = null },
        title = { Text("Delete purchase?") },
        text = { Text("All expense lines in this purchase will be deleted.") },
        confirmButton = { TextButton(onClick = {
            val id = deleteId!!
            deleteId = null
            scope.launch {
                if (!cloudReady || cloudBusy) { message = "Connect to cloud first"; return@launch }
                cloudBusy = true
                try { withContext(Dispatchers.IO) { cloud.delete(id); cloud.refresh() }; message = "Purchase deleted" }
                catch (e: Exception) { message = "Delete failed: " + e.message }
                finally { cloudBusy = false }
            }
        }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { deleteId = null }) { Text("Cancel") } }
    )
    MaterialTheme(colorScheme = lightColorScheme(
        primary = androidx.compose.ui.graphics.Color(0xFF176B5B),
        secondary = androidx.compose.ui.graphics.Color(0xFF64877E),
        background = androidx.compose.ui.graphics.Color(0xFFF6F8F7)
    )) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("LedgerLine", fontWeight = FontWeight.Bold)
                            Text("Personal finance, clearly organized", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                )
            },
            floatingActionButton = {
                FloatingActionButton(onClick = { editingId = null; date = LocalDate.now().toString(); retailer = ""; receiptTotal = ""; receiptPhoto = null; purchasePaymentMethod = ""; lines = listOf(DraftLine()); screen = "add" }) {
                    Icon(Icons.Default.Add, contentDescription = "Add purchase")
                }
            },
            bottomBar = {
                NavigationBar {
                    NavigationBarItem(selected = screen == "home", onClick = { screen = "home" }, icon = { Icon(Icons.Default.ReceiptLong, null) }, label = { Text("Home") })
                    NavigationBarItem(selected = screen == "history", onClick = { historyMonth = null; screen = "history" }, icon = { Icon(Icons.Default.History, null) }, label = { Text("History") })
                    NavigationBarItem(selected = screen == "add", onClick = { editingId = null; date = LocalDate.now().toString(); retailer = ""; receiptTotal = ""; receiptPhoto = null; purchasePaymentMethod = ""; lines = listOf(DraftLine()); screen = "add" }, icon = { Icon(Icons.Default.Add, null) }, label = { Text("Add") })
                    NavigationBarItem(selected = screen == "analytics", onClick = { screen = "analytics" }, icon = { Icon(Icons.Default.Analytics, null) }, label = { Text("Analytics") })
                    NavigationBarItem(selected = screen == "settings", onClick = { screen = "settings" }, icon = { Icon(Icons.Default.Settings, null) }, label = { Text("Settings") })
                }
            }
        ) { padding ->
            if (screen == "home") {
                val currentMonth = YearMonth.now()
                val monthPurchases = purchases.filter { runCatching { YearMonth.from(LocalDate.parse(it.date)) }.getOrNull() == currentMonth }
                val monthIds = monthPurchases.map { it.id }.toSet()
                val monthEntries = allEntries.filter { it.purchaseId in monthIds }
                val monthTotal = monthEntries.sumOf { it.amount }
                val monthCategories = monthEntries.groupBy { it.category }.map { (category, entries) -> CategoryTotal(category, entries.sumOf { it.amount }) }.sortedByDescending { it.total }
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        Card(shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary)) {
                            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                                Text(currentMonth.format(java.time.format.DateTimeFormatter.ofPattern("MMMM yyyy")) + " spending", color = MaterialTheme.colorScheme.onPrimary.copy(alpha = .8f))
                                Text("$" + "%,.2f".format(monthTotal), color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                                Text("${monthPurchases.size} purchases this month", color = MaterialTheme.colorScheme.onPrimary.copy(alpha = .8f))
                            }
                        }
                    }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled = cloudReady && !cloudBusy, onClick = { importCsv.launch(arrayOf("text/*", "application/csv")) }) { Text("Import CSV") }
                            OutlinedButton(onClick = { exportCsv.launch("ledgerline.csv") }) { Text("Export CSV") }
                        }
                        if (message.isNotBlank()) Text(message)
                    }
                    if (monthCategories.isNotEmpty()) {
                        item { Text("Spending by category", style = MaterialTheme.typography.titleLarge) }
                        items(monthCategories) { entry ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(entry.category)
                                Text("$" + "%.2f".format(entry.total))
                            }
                        }
                    }
                    item { Text("Purchases this month", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold) }
                    if (monthPurchases.isEmpty()) {
                        item {
                            Card {
                                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(Icons.Default.ReceiptLong, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(42.dp))
                                    Spacer(Modifier.height(8.dp))
                                    Text("No purchases this month", fontWeight = FontWeight.SemiBold)
                                    Text("Add a purchase and split its receipt into as many categories as you need.", style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    } else {
                        items(monthPurchases, key = { it.id }) { purchase ->
                            Card {
                                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                    Text(purchase.retailer.ifBlank { "Purchase" }, fontWeight = FontWeight.SemiBold)
                                    Text(purchase.date, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    purchase.receiptPhoto?.let { photo -> TextButton(onClick = { viewingPhoto = photo }) { Text("View receipt") } }
                                    if (purchase.receiptTotal != null) Text("$" + "%.2f".format(purchase.receiptTotal), style = MaterialTheme.typography.titleMedium)
                                    Row {
                                        TextButton(onClick = {
                                            scope.launch {
                                                val entries = dao.getEntries(purchase.id)
                                                editingId = purchase.id
                                                date = purchase.date
                                                retailer = purchase.retailer
                                                receiptTotal = purchase.receiptTotal?.toString() ?: ""
                                                receiptPhoto = purchase.receiptPhoto
                                                purchasePaymentMethod = entries.firstOrNull()?.paymentMethod.orEmpty()
                                                lines = entries.map { DraftLine(it.amount.toString(), it.category, it.secondaryCategory,
                                                    it.necessity ?: 3, it.details, it.moreInformation, it.paymentMethod.takeUnless { method -> method == purchasePaymentMethod }) }.ifEmpty { listOf(DraftLine()) }
                                                screen = "add"
                                            }
                                        }) { Text("Edit") }
                                        TextButton(onClick = { deleteId = purchase.id }) { Text("Delete") }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (screen == "history") {
                val filtered = purchases.filter { p ->
                    (search.isBlank() || p.retailer.contains(search, ignoreCase = true) || p.date.contains(search)) &&
                    (historyCategory == "All" || allEntries.any { it.purchaseId == p.id && it.category == historyCategory })
                }
                LazyColumn(modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item { Text("Purchase history", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) }
                    item { OutlinedTextField(value = search, onValueChange = { search = it }, label = { Text("Search retailer or date") }, modifier = Modifier.fillMaxWidth()) }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = historyCategory == "All", onClick = { historyCategory = "All" }, label = { Text("All") })
                            categories.take(3).forEach { cat ->
                                FilterChip(selected = historyCategory == cat, onClick = { historyCategory = cat }, label = { Text(cat) })
                            }
                        }
                    }
                    val grouped = filtered.groupBy { p ->
                        runCatching { YearMonth.from(LocalDate.parse(p.date)).toString() }.getOrDefault("Unknown date")
                    }.toSortedMap(reverseOrder())
                    if (historyMonth == null) {
                        items(grouped.toList(), key = { it.first }) { (month, monthPurchases) ->
                            val label = runCatching { YearMonth.parse(month).format(java.time.format.DateTimeFormatter.ofPattern("MMMM yyyy")) }.getOrDefault(month)
                            Card(onClick = { historyMonth = month }) {
                                Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(label, fontWeight = FontWeight.SemiBold)
                                        Text("${monthPurchases.size} purchases", style = MaterialTheme.typography.bodySmall)
                                    }
                                    Text("$" + "%,.2f".format(monthPurchases.sumOf { spendingByPurchase[it.id] ?: 0.0 }))
                                }
                            }
                        }
                    } else {
                    item {
                        TextButton(onClick = { historyMonth = null }) { Text("‹ All months") }
                        Text(runCatching { YearMonth.parse(historyMonth!!).format(java.time.format.DateTimeFormatter.ofPattern("MMMM yyyy")) }.getOrDefault(historyMonth.orEmpty()), style = MaterialTheme.typography.titleLarge)
                    }
                    items(grouped[historyMonth].orEmpty(), key = { it.id }) { p ->
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(p.retailer.ifBlank { "Purchase" }, fontWeight = FontWeight.SemiBold)
                                    Text("$" + "%,.2f".format(spendingByPurchase[p.id] ?: 0.0))
                                }
                                Text(p.date, style = MaterialTheme.typography.labelMedium)
                                p.receiptPhoto?.let { photo -> TextButton(onClick = { viewingPhoto = photo }) { Text("View receipt") } }
                                Row {
                                    TextButton(onClick = {
                                        scope.launch {
                                            val entries = dao.getEntries(p.id)
                                            editingId = p.id; date = p.date; retailer = p.retailer
                                            receiptTotal = p.receiptTotal?.toString() ?: ""
                                            receiptPhoto = p.receiptPhoto
                                            purchasePaymentMethod = entries.firstOrNull()?.paymentMethod.orEmpty()
                                                lines = entries.map { DraftLine(it.amount.toString(), it.category, it.secondaryCategory, it.necessity ?: 3, it.details, it.moreInformation, it.paymentMethod.takeUnless { method -> method == purchasePaymentMethod }) }.ifEmpty { listOf(DraftLine()) }
                                            screen = "add"
                                        }
                                    }) { Text("Edit") }
                                    TextButton(onClick = { deleteId = p.id }) { Text("Delete") }
                                }
                            }
                        }
                    }
                    }
                    if (filtered.isEmpty() || (historyMonth != null && grouped[historyMonth].isNullOrEmpty())) item { Text("No matching purchases") }
                }
            } else if (screen == "analytics") {
                val monthTotals = remember(purchases, spendingByPurchase) {
                    purchases.groupBy { it.date.take(7) }.mapValues { (_, ps) -> ps.sumOf { spendingByPurchase[it.id] ?: 0.0 } }.toSortedMap()
                }
                val yearTotals = purchases.mapNotNull { p -> runCatching { LocalDate.parse(p.date).year }.getOrNull()?.let { it to (spendingByPurchase[p.id] ?: 0.0) } }.groupBy({ it.first }, { it.second }).mapValues { (_, amounts) -> amounts.sum() }.toMutableMap().apply { putIfAbsent(LocalDate.now().year, 0.0) }.toSortedMap(reverseOrder())
                val month = YearMonth.now().toString()
                val monthSpent = purchases.filter { it.date.startsWith(month) }.sumOf { spendingByPurchase[it.id] ?: 0.0 }
                LazyColumn(modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    item { Text("Analytics", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) }
                    item {
                        Card {
                            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                                Text("This month")
                                Text("$" + "%,.2f".format(monthSpent), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                                Text("All-time: $" + "%,.2f".format(total))
                            }
                        }
                    }
                    item { Text("Yearly spending", style = MaterialTheme.typography.titleLarge) }
                    items(yearTotals.toList()) { (year, amount) ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(year.toString())
                            Text("$" + "%,.2f".format(amount), fontWeight = FontWeight.SemiBold)
                        }
                    }
                    item { Text("Monthly spending", style = MaterialTheme.typography.titleLarge) }
                    items(monthTotals.toList().takeLast(12).reversed()) { (monthKey, value) ->
                        Column {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(monthKey)
                                Text("$" + "%,.2f".format(value))
                            }
                            LinearProgressIndicator(progress = { if (total > 0) (value / total).toFloat().coerceIn(0f, 1f) else 0f },
                                modifier = Modifier.fillMaxWidth())
                        }
                    }
                    item { Text("By category", style = MaterialTheme.typography.titleLarge) }
                    items(categoryTotals) { category ->
                        Column {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(category.category.ifBlank { "Uncategorized" })
                                Text("$" + "%,.2f".format(category.total))
                            }
                            LinearProgressIndicator(progress = { if (total > 0) (category.total / total).toFloat().coerceIn(0f, 1f) else 0f },
                                modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            } else if (screen == "settings") {
                LazyColumn(modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    item { Text("Settings & data", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) }
                    item {
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("Your data", style = MaterialTheme.typography.titleMedium)
                                Text("Stored locally on this device. Export a CSV to make your own backup.")
                                OutlinedButton(enabled = cloudReady && !cloudBusy, onClick = { importCsv.launch(arrayOf("text/*", "application/csv")) }) { Text("Import spreadsheet CSV") }
                                OutlinedButton(onClick = { exportCsv.launch("ledgerline-backup.csv") }) { Text("Export CSV backup") }
                                OutlinedButton(enabled = !cloudBusy, onClick = { exportFullBackup.launch("ledgerline-full-backup.zip") }) { Text("Export Full Backup (ZIP)") }
                                if (message.isNotBlank()) Text(message)
                            }
                        }
                    }
                    item {
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("Categories", style = MaterialTheme.typography.titleMedium)
                                Text(categories.joinToString(", "))
                                Text("Add new categories using the purchase entry dropdowns.")
                            }
                        }
                    }
                    item {
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("Payment methods", style = MaterialTheme.typography.titleMedium)
                                Text("Manage choices for new expenses. Changes do not alter past transactions.")
                                paymentMethods.forEach { method ->
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(method, modifier = Modifier.weight(1f))
                                        TextButton(onClick = { methodEditor = method; methodName = method }) { Text("Rename") }
                                        TextButton(onClick = { removePaymentMethod(method) }) { Text("Remove") }
                                    }
                                }
                                TextButton(onClick = { methodEditor = ""; methodName = "" }) { Text("+ Add payment method") }
                            }
                        }
                    }
                    item {
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("Cloud backup & sync", style = MaterialTheme.typography.titleMedium)
                                Text(if (cloudReady) "Cloud connected" else "Offline read-only. Retrying connection automatically.")
                                lastSync?.let { Text("Last successful sync: " + it) }
                                preferenceError?.let { Text("Preference sync error: " + it) }
                                syncError?.let { Text("Sync error: " + it) }
                                OutlinedButton(enabled = !cloudBusy, onClick = { syncRequests.trySend(Unit) }) { Text("Sync now") }
                                OutlinedTextField(value = cloudEmail, onValueChange = { cloudEmail = it }, label = { Text("Email") }, singleLine = true, enabled = !cloudBusy)
                                OutlinedTextField(value = cloudPassword, onValueChange = { cloudPassword = it }, label = { Text("Password") }, singleLine = true, enabled = !cloudBusy, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                                Button(enabled = !cloudBusy && cloudEmail.isNotBlank() && cloudPassword.isNotBlank(), onClick = {
                                    val email = cloudEmail.trim()
                                    val password = cloudPassword
                                    cloudPassword = ""
                                    cloudBusy = true
                                    scope.launch {
                                        try {
                                            withContext(Dispatchers.IO) { cloud.login(email, password) }
                                            cloudReady = true
                                            syncError = null
                                            lastSync = java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
                                            message = "Cloud connected"
                                        } catch (e: Exception) { cloudReady = false; message = "Connection failed: " + e.message }
                                        finally { cloudBusy = false }
                                    }
                                }) { Text(if (cloudBusy) "Connecting…" else "Connect to cloud") }
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item { Text(if (editingId == null) "New purchase" else "Edit purchase", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) }
                    item {
                        OutlinedButton(onClick = { showDatePicker = true }, modifier = Modifier.fillMaxWidth()) { Text("Date: " + date + " · Choose from calendar") }
                        OutlinedTextField(value = retailer, onValueChange = { retailer = it.replaceFirstChar { ch -> ch.titlecase() } }, label = { Text("Retailer") }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences), singleLine = true)
                        val retailerSuggestions = purchases.map { it.retailer.trim() }.filter { it.isNotBlank() && it.contains(retailer, ignoreCase = true) && it != retailer }.distinct().take(4)
                        if (retailer.isNotBlank() && retailerSuggestions.isNotEmpty()) {
                            Text("Previously used retailers", style = MaterialTheme.typography.labelSmall)
                            retailerSuggestions.forEach { suggestion ->
                                TextButton(onClick = { retailer = suggestion.replaceFirstChar { ch -> ch.titlecase() } }) { Text(suggestion) }
                            }
                        }
                        OutlinedTextField(value = receiptTotal, onValueChange = { receiptTotal = it }, label = { Text("Receipt total (required)") }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text), singleLine = true)
                        CategoryDropdown(
                            label = "Purchase payment method (optional)",
                            value = purchasePaymentMethod,
                            options = (paymentMethods + purchasePaymentMethod).filter { it.isNotBlank() }.distinctBy { it.lowercase() },
                            onSelect = { purchasePaymentMethod = it },
                            onAdd = { addPaymentMethod(it); purchasePaymentMethod = it }
                        )
                        if (purchasePaymentMethod.isNotBlank()) {
                            TextButton(onClick = { purchasePaymentMethod = "" }) { Text("Clear purchase payment method") }
                        }
                        Text("Applies to all expense lines unless overridden.", style = MaterialTheme.typography.bodySmall)
                        Text("Receipt photo (optional)", style = MaterialTheme.typography.titleSmall)
                        OutlinedButton(onClick = {
                            try {
                                val dir = File(context.filesDir, "receipts").apply { mkdirs() }
                                val file = File(dir, UUID.randomUUID().toString() + ".jpg")
                                pendingCameraPhoto = file.name
                                val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".receiptfiles", file)
                                takeReceiptPhoto.launch(uri)
                            } catch (e: Exception) {
                                pendingCameraPhoto = null
                                message = "Could not open camera: " + e.message
                            }
                        }) { Text("Take receipt photo") }
                        OutlinedButton(onClick = { chooseReceiptPhoto.launch("image/*") }) { Text(if (receiptPhoto == null) "Attach receipt picture" else "Replace receipt picture") }
                        receiptPhoto?.let { photo ->
                            Row {
                                TextButton(onClick = { viewingPhoto = photo }) { Text("View receipt") }
                                TextButton(onClick = { receiptPhoto = null }) { Text("Remove") }
                            }
                        }
                        if (receiptTotal.isNotBlank()) Text("Total: " + (receiptAmount?.let { "$" + AmountMath.display(it) } ?: "Invalid expression"))
                    }
                    items(lines.size) { index ->
                        Card {
                            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Expense line ${index + 1}", fontWeight = FontWeight.SemiBold)
                                val isRemainder = index == 0
                                val amountText = if (isRemainder) computedFirstAmount?.let { AmountMath.display(it) } ?: "" else lines[index].amount
                                OutlinedTextField(value = amountText, onValueChange = { v ->
                                    if (!isRemainder) lines = lines.toMutableList().also { it[index] = it[index].copy(amount = v) }
                                }, readOnly = isRemainder,
                                    label = { Text(if (isRemainder) "Amount (automatic remainder)" else "Amount or formula") },
                                    modifier = Modifier.fillMaxWidth(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text), singleLine = true)
                                if (!isRemainder && lines[index].amount.isNotBlank()) {
                                    Text("Calculated: " + (AmountMath.evaluate(lines[index].amount)?.let { "$" + AmountMath.display(it) } ?: "Invalid expression"),
                                        style = MaterialTheme.typography.labelMedium)
                                }
                                CategoryDropdown(
                                    label = "Category",
                                    value = lines[index].category,
                                    options = categories,
                                    onSelect = { v -> lines = lines.toMutableList().also { it[index] = it[index].copy(category = v) } },
                                    onAdd = { v -> queuePreference("categories",v); categories = (categories + v).distinct(); preferences.edit().putString("categories", categories.joinToString("\n")).apply(); lines = lines.toMutableList().also { it[index] = it[index].copy(category = v) } }
                                )
                                CategoryDropdown(
                                    label = "Secondary category",
                                    value = lines[index].secondary,
                                    options = secondaryCategories,
                                    onSelect = { v -> lines = lines.toMutableList().also { it[index] = it[index].copy(secondary = v) } },
                                    onAdd = { v -> queuePreference("secondary_categories",v); secondaryCategories = (secondaryCategories + v).distinct(); preferences.edit().putString("secondary_categories", secondaryCategories.joinToString("\n")).apply(); lines = lines.toMutableList().also { it[index] = it[index].copy(secondary = v) } }
                                )
                                var necessityExpanded by remember { mutableStateOf(false) }
                                ExposedDropdownMenuBox(expanded = necessityExpanded, onExpandedChange = { necessityExpanded = !necessityExpanded }) {
                                    OutlinedTextField(value = lines[index].necessity.toString(), onValueChange = {}, readOnly = true,
                                        label = { Text("Necessity (1–5)") },
                                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(necessityExpanded) },
                                        modifier = Modifier.fillMaxWidth().menuAnchor())
                                    ExposedDropdownMenu(expanded = necessityExpanded, onDismissRequest = { necessityExpanded = false }) {
                                        (1..5).forEach { n ->
                                            DropdownMenuItem(text = { Text(n.toString()) }, onClick = {
                                                lines = lines.toMutableList().also { it[index] = it[index].copy(necessity = n) }
                                                necessityExpanded = false
                                            })
                                        }
                                    }
                                }
                                OutlinedTextField(value = lines[index].details, onValueChange = { v -> lines = lines.toMutableList().also { it[index] = it[index].copy(details = v.replaceFirstChar { ch -> ch.titlecase() }) } }, label = { Text("Details") }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences), minLines = 2)
                                CategoryDropdown(
                                    label = "Payment method (optional)",
                                    value = lines[index].paymentMethod ?: purchasePaymentMethod,
                                    options = (paymentMethods + (lines[index].paymentMethod ?: purchasePaymentMethod)).filter { it.isNotBlank() }.distinctBy { it.lowercase() },
                                    onSelect = { v -> lines = lines.toMutableList().also { it[index] = it[index].copy(paymentMethod = v) } },
                                    onAdd = { v -> addPaymentMethod(v); lines = lines.toMutableList().also { it[index] = it[index].copy(paymentMethod = v) } }
                                )
                                if (lines[index].paymentMethod != null) {
                                    TextButton(onClick = { lines = lines.toMutableList().also { it[index] = it[index].copy(paymentMethod = null) } }) { Text("Use purchase payment method") }
                                }
                                if ((lines[index].paymentMethod ?: purchasePaymentMethod).isNotBlank()) {
                                    TextButton(onClick = { lines = lines.toMutableList().also { it[index] = it[index].copy(paymentMethod = "") } }) { Text("Clear payment method") }
                                }
                                OutlinedTextField(value = lines[index].notes, onValueChange = { v -> lines = lines.toMutableList().also { it[index] = it[index].copy(notes = v) } }, label = { Text("More information") }, modifier = Modifier.fillMaxWidth(), minLines = 2)
                                if (lines.size > 1) TextButton(onClick = { lines = lines.toMutableList().also { it.removeAt(index) } }) { Text("Remove this line") }
                            }
                        }
                    }
                    item {
                        OutlinedButton(onClick = { lines = lines + DraftLine() }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.Add, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Add another expense line")
                        }
                    }
                    item {
                        val lineAmounts = lines.drop(1).map { AmountMath.evaluate(it.amount) }
                        val allValid = receiptAmount != null && receiptAmount > BigDecimal.ZERO &&
                            lineAmounts.all { it != null && it > BigDecimal.ZERO } &&
                            computedFirstAmount != null && computedFirstAmount > BigDecimal.ZERO
                        val lineTotal = if (allValid) receiptAmount!! else BigDecimal.ZERO
                        Text("Expense lines total: $" + AmountMath.display(lineTotal), fontWeight = FontWeight.SemiBold)
                        Text("The first expense line is calculated from the receipt total minus the other lines.",
                            style = MaterialTheme.typography.bodySmall)
                        if (computedFirstAmount != null && computedFirstAmount <= BigDecimal.ZERO) {
                            Text("The remaining amount must be greater than zero.", color = MaterialTheme.colorScheme.error)
                        }
                        Button(
                            onClick = {
                                val valid = date.isNotBlank() && allValid && lines.all { it.category.isNotBlank() }
                                if (!valid) {
                                    message = "Check receipt total, all categories, and amounts on lines 2 onward. The first line is automatic."
                                } else {
                                    scope.launch {
                                      try {
                                        require(cloudReady && !cloudBusy) { "Connect to cloud first" }
                                        cloudBusy = true
                                        val id = editingId ?: 0L
                                        val prior = if (editingId != null) dao.getEntries(id) else emptyList()
                                        val entries = lines.mapIndexed { index, line -> ExpenseEntryEntity(purchaseId = id, amount = (if (index == 0) computedFirstAmount!! else lineAmounts[index - 1]!!).toDouble(), category = line.category.trim(), secondaryCategory = line.secondary.trim(), necessity = line.necessity, details = line.details, moreInformation = line.notes, legacyPerson = prior.getOrNull(index)?.legacyPerson ?: "", paymentMethod = (line.paymentMethod ?: purchasePaymentMethod).trim()) }
                                        withContext(Dispatchers.IO) { cloud.save(PurchaseEntity(id = id, date = date, retailer = retailer, receiptTotal = receiptAmount!!.toDouble(), receiptPhoto = receiptPhoto), entries); cloud.refresh() }
                                        editingId = null
                                        date = LocalDate.now().toString(); retailer = ""; receiptTotal = ""; receiptPhoto = null; purchasePaymentMethod = ""; lines = listOf(DraftLine()); message = "Purchase saved."; screen = "home"
                                      } catch (e: Exception) { message = "Save failed: " + (e.message ?: "Unknown error") }
                                      finally { cloudBusy = false }
                                    }
                                }
                            },
                            enabled = cloudReady && !cloudBusy,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (editingId == null) "Save purchase" else "Save changes") }
                        if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}
