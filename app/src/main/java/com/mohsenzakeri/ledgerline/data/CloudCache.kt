package com.mohsenzakeri.ledgerline.data

import android.content.Context
import androidx.room.withTransaction
import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID

class CloudCache(private val context: Context) {
    private val database = LedgerDatabase.get(context)
    private val dao = database.ledgerDao()
    private val prefs = context.getSharedPreferences("ledgerline_cloud", Context.MODE_PRIVATE)
    private val session = CloudSession(context)
    private var expiresAt = 0L
    private var token: String? = null
    private var user: String? = null
    suspend fun login(email: String, password: String) {
        val auth = JSONObject(CloudUpload.post("/auth/v1/token?grant_type=password", null,
            JSONObject().put("email",email).put("password",password)))
        accept(auth)
        refresh()
    }
    private fun accept(auth: JSONObject) {
        val uid = auth.getJSONObject("user").getString("id")
        val bound = prefs.getString("bound_user",null)
        require(bound == null || bound == uid) { "This device is linked to another account" }
        token = auth.getString("access_token")
        user = uid
        session.save(auth.getString("refresh_token"))
        expiresAt = System.currentTimeMillis() + auth.optLong("expires_in",3600)*1000 - 60000
    }
    fun restore(): Boolean {
        val refresh = session.load() ?: return false
        accept(JSONObject(CloudUpload.post("/auth/v1/token?grant_type=refresh_token",null,JSONObject().put("refresh_token",refresh))))
        return true
    }
    suspend fun reconnectAndRefresh(): Boolean {
        if (token == null && !restore()) return false
        refresh()
        return true
    }
    private fun ensureSession() {
        if (token == null || System.currentTimeMillis() >= expiresAt) require(restore()) { "Sign in first" }
    }
    suspend fun save(p: PurchaseEntity, entries: List<ExpenseEntryEntity>) {
        ensureSession()
        val t = requireNotNull(token) { "Sign in and connect first" }
        val uid = requireNotNull(user)
        val link = dao.cloudLinks().find { it.localId == p.id }
        require(p.id == 0L || link != null) { "Refresh before editing" }
        val pid = link?.cloudId ?: UUID.randomUUID().toString()
        val body = JSONObject().put("id",pid).put("date",p.date).put("retailer",p.retailer)
            .put("receipt_total",p.receiptTotal)
        if (p.receiptPhoto != null) {
            val file = java.io.File(java.io.File(context.filesDir,"receipts"),p.receiptPhoto)
            require(file.isFile) { "Receipt file missing" }
            val photo = uid + "/" + UUID.randomUUID() + ".jpg"
            CloudUpload.request("/storage/v1/object/receipts/"+photo,t,file.readBytes(),"image/jpeg")
            body.put("receipt_photo",photo)
        } else body.put("receipt_photo",JSONObject.NULL)
        val rows = JSONArray()
        entries.forEachIndexed { i,e ->
            rows.put(JSONObject().put("id",UUID.randomUUID().toString()).put("amount",e.amount)
                .put("category",e.category).put("secondary_category",e.secondaryCategory)
                .put("necessity",e.necessity ?: JSONObject.NULL).put("details",e.details)
                .put("more_information",e.moreInformation).put("payment_method",e.paymentMethod).put("position",i))
        }
        CloudUpload.post("/rest/v1/rpc/ledgerline_save_checked",t,JSONObject().put("purchase",body)
            .put("entries",rows).put("expected_revision",link?.revision ?: JSONObject.NULL))
    }
    private fun csvId(value: String): String {
        val b = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).copyOf(16)
        b[6] = ((b[6].toInt() and 15) or 80).toByte()
        b[8] = ((b[8].toInt() and 63) or 128).toByte()
        val buffer = java.nio.ByteBuffer.wrap(b)
        return UUID(buffer.long,buffer.long).toString()
    }
    private fun csvField(value: String): String = value.toByteArray(Charsets.UTF_8).size.toString() + ":" + value
    suspend fun prepareCsv(rows: List<Pair<Map<String,String>,Double>>): Pair<JSONArray,JSONArray> {
        ensureSession()
        require(rows.isNotEmpty()) { "Empty CSV" }
        val uid = requireNotNull(user)
        val groups = rows.groupBy { (row,_) ->
            val id = row["Purchase ID"].orEmpty().trim()
            if (id.isNotEmpty()) listOf("id",id) else listOf("match",row.getValue("Date").trim(),
                row.getValue("Retailer").trim().lowercase(java.util.Locale.ROOT))
        }
        val batch = JSONArray()
        for (group in groups.values) {
            val first = group.first().first
            require(group.all { (row,_) -> row.getValue("Date").trim() == first.getValue("Date").trim() &&
                row.getValue("Retailer").trim().equals(first.getValue("Retailer").trim(),ignoreCase=true) }) { "Conflicting purchase dates or retailers" }
            val canonical = group.map { (row,amount) ->
                listOf(row.getValue("Date").trim(),row.getValue("Retailer").trim(),
                    java.math.BigDecimal.valueOf(amount).setScale(2,java.math.RoundingMode.UNNECESSARY).movePointRight(2).toPlainString(),
                    row.getValue("Category"),row.getValue("Secondary-Category"),row.getValue("Necessity").trim(),
                    row.getValue("Details"),row.getValue("More Information"),row["Person"].orEmpty(),
                    row["Payment Method"].orEmpty().trim(),row["Purchase ID"].orEmpty().trim())
                    .joinToString("") { csvField(it) }
            }.sorted().joinToString("") { csvField(it) }
            val pid = csvId(uid+":csv:v2:"+canonical)
            val total = group.fold(java.math.BigDecimal.ZERO) { sum,(_,amount) ->
                sum.add(java.math.BigDecimal.valueOf(amount).setScale(2,java.math.RoundingMode.UNNECESSARY))
            }
            val purchase = JSONObject().put("id",pid).put("date",first.getValue("Date").trim())
                .put("retailer",first.getValue("Retailer").trim()).put("receipt_total",total.toPlainString())
            val entries = JSONArray()
            group.forEachIndexed { i,(row,amount) ->
                entries.put(JSONObject().put("id",csvId(pid+":"+i))
                    .put("amount",java.math.BigDecimal.valueOf(amount).toPlainString()).put("category",row.getValue("Category"))
                    .put("secondary_category",row.getValue("Secondary-Category")).put("necessity",row.getValue("Necessity").trim().toIntOrNull() ?: JSONObject.NULL)
                    .put("details",row.getValue("Details")).put("more_information",row.getValue("More Information"))
                    .put("legacy_person",row["Person"].orEmpty()).put("payment_method",row["Payment Method"].orEmpty().trim()).put("position",i))
            }
            batch.put(JSONObject().put("source_id",first["Purchase ID"].orEmpty().trim()).put("purchase",purchase).put("entries",entries))
        }
        return batch to JSONArray(CloudUpload.post("/rest/v1/rpc/ledgerline_csv_review",requireNotNull(token),JSONObject().put("batch",batch)))
    }
    fun importReviewed(batch: JSONArray, approved: JSONArray): Int {
        ensureSession()
        return CloudUpload.post("/rest/v1/rpc/ledgerline_import_reviewed",requireNotNull(token),JSONObject().put("batch",batch).put("approved",approved)).trim().toInt()
    }
    fun mergePreferences(patch: JSONObject): JSONObject {
        ensureSession()
        return JSONObject(CloudUpload.post("/rest/v1/rpc/ledgerline_merge_preferences",requireNotNull(token),JSONObject().put("patch",patch)))
    }
    fun undoLast(): String {
        ensureSession()
        val rows = get("/rest/v1/ledgerline_undo_state?select=purchase_id,action,expected_revision&user_id=eq."+requireNotNull(user))
        require(rows.length()>0) { "No action to undo" }
        val row=rows.getJSONObject(0)
        return CloudUpload.post("/rest/v1/rpc/ledgerline_undo_last",requireNotNull(token),JSONObject()
            .put("expected_purchase",row.getString("purchase_id")).put("expected_revision",row.getString("expected_revision"))).trim('"')
    }
    suspend fun delete(id: Long) {
        ensureSession()
        val link = dao.cloudLinks().find { it.localId == id } ?: error("Refresh before deleting")
        CloudUpload.post("/rest/v1/rpc/ledgerline_delete_checked",requireNotNull(token),
            JSONObject().put("purchase_id",link.cloudId).put("expected_revision",link.revision))
    }
    private fun get(path: String): JSONArray = JSONArray(CloudUpload.request(path,
        requireNotNull(token) { "Sign in first" }, byteArrayOf(), method="GET"))
    private fun JSONObject.nullableString(key: String): String? =
        if (isNull(key)) null else getString(key)
    suspend fun refresh(): Int {
        ensureSession()
        val uid = requireNotNull(user)
        val device = prefs.getString("device",null)
        val remote = mutableListOf<JSONObject>()
        var offset = 0
        while (true) {
            val batch = get("/rest/v1/purchases?select=*&order=id&limit=200&offset=" + offset)
            for (i in 0 until batch.length()) remote.add(batch.getJSONObject(i))
            if (batch.length() < 200) break
            offset += batch.length()
        }
        val entries = mutableMapOf<String, MutableList<JSONObject>>()
        offset = 0
        while (true) {
            val batch = get("/rest/v1/expense_entries?select=*&deleted_at=is.null&order=id&limit=200&offset=" + offset)
            for (i in 0 until batch.length()) {
                val e = batch.getJSONObject(i)
                entries.getOrPut(e.getString("purchase_id")) { mutableListOf() }.add(e)
            }
            if (batch.length() < 200) break
            offset += batch.length()
        }
        val remoteIds = remote.map { it.getString("id") }.toSet()
        database.withTransaction {
            val links = dao.cloudLinks().associateBy { it.cloudId }.toMutableMap()
            val linkedLocal = links.values.map { it.localId }.toSet()
            for (p in dao.getAllPurchases().filter { it.id !in linkedLocal }) {
                val legacy = device?.let { UUID.nameUUIDFromBytes((uid+":"+it+":purchase:"+p.id).toByteArray(Charsets.UTF_8)).toString() }
                require(legacy != null && legacy in remoteIds && legacy !in links) {
                    "Unmatched local purchase; cache refresh stopped to preserve your data"
                }
                links[legacy] = CloudPurchaseLink(p.id,legacy,"")
            }
            for (p in remote) {
                val id = p.getString("id")
                val link = links[id]
                if (!p.isNull("deleted_at")) {
                    if (link != null) dao.removeCloudPurchase(link.localId)
                    continue
                }
                val revision = p.getString("updated_at")
                if (link?.revision == revision) continue
                val old = link?.let { dao.getPurchase(it.localId) }
                val photo = p.nullableString("receipt_photo")
                val localPhoto = if (photo == null) null else {
                    require(photo.startsWith(uid + "/")) { "Invalid receipt path" }
                    val name = UUID.nameUUIDFromBytes(photo.toByteArray(Charsets.UTF_8)).toString() + ".jpg"
                    val folder = java.io.File(context.filesDir,"receipts").apply { mkdirs() }
                    val file = java.io.File(folder,name)
                    if (!file.isFile) {
                        val bytes = CloudUpload.downloadReceipt(photo,requireNotNull(token))
                        val tmp = java.io.File.createTempFile("receipt",".tmp",folder)
                        try { tmp.writeBytes(bytes); check(tmp.renameTo(file)) } finally { tmp.delete() }
                    }
                    name
                }
                val rows = entries[id].orEmpty().sortedBy { it.optInt("position") }
                require(rows.isNotEmpty()) { "Incomplete cloud purchase; refresh stopped" }
                dao.cacheCloudPurchase(PurchaseEntity(id=old?.id ?: 0L,date=p.getString("date"),
                    retailer=p.getString("retailer"),receiptTotal=p.getDouble("receipt_total"),
                    receiptPhoto=localPhoto), rows.map { e ->
                    ExpenseEntryEntity(purchaseId=0,amount=e.getDouble("amount"),category=e.getString("category"),
                        secondaryCategory=e.optString("secondary_category"),necessity=if(e.isNull("necessity")) null else e.getInt("necessity"),
                        details=e.optString("details"),moreInformation=e.optString("more_information"),
                        legacyPerson=e.optString("legacy_person"),paymentMethod=e.optString("payment_method"))
                },id,revision)
            }
        }
        check(prefs.edit().putString("bound_user",uid).commit())
        return remote.count { it.isNull("deleted_at") }
    }
}
