package com.mohsenzakeri.ledgerline.data

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.io.File

object CloudUpload {
    private const val base = "https://wzkcnaazwdohaztknwxk.supabase.co"
    private const val key = "sb_publishable_CiD4j9HlMt0Dzdgq4pqkqQ_aa58bt2p"
    internal fun request(path: String, token: String?, body: ByteArray, type: String = "application/json", upsert: Boolean = false, method: String = "POST"): String {
        val c = URL(base + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 20000
            c.readTimeout = 60000
            c.setRequestProperty("apikey", key)
            if (token != null) c.setRequestProperty("Authorization", "Bearer " + token)
            c.setRequestProperty("Content-Type", type)
            if (upsert) {
                c.setRequestProperty("Prefer", "resolution=merge-duplicates,return=minimal")
                c.setRequestProperty("x-upsert", "true")
            }
            if (method != "GET") {
                c.doOutput = true
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            if (code !in 200..299) error("Cloud request failed (HTTP " + code + ")")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }
    internal fun downloadReceipt(path: String, token: String): ByteArray {
        val encoded = path.split("/").joinToString("/") { java.net.URLEncoder.encode(it,"UTF-8").replace("+","%20") }
        val c = URL(base + "/storage/v1/object/authenticated/receipts/" + encoded).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 20000
            c.readTimeout = 60000
            c.setRequestProperty("apikey",key)
            c.setRequestProperty("Authorization","Bearer " + token)
            check(c.responseCode in 200..299) { "Receipt download failed" }
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }
    internal fun post(path: String, token: String?, body: JSONObject, upsert: Boolean = false) =
        request(path, token, body.toString().toByteArray(Charsets.UTF_8), upsert = upsert)
    suspend fun upload(context: Context, dao: LedgerDao, email: String, password: String): Int {
        val auth = JSONObject(post("/auth/v1/token?grant_type=password", null, JSONObject().put("email",email).put("password",password)))
        val token = auth.getString("access_token")
        val user = auth.getJSONObject("user").getString("id")
        val prefs = context.getSharedPreferences("ledgerline_cloud", Context.MODE_PRIVATE)
        val device = prefs.getString("device",null) ?: UUID.randomUUID().toString().also {
            check(prefs.edit().putString("device",it).commit())
        }
        fun id(kind: String, local: Long) = UUID.nameUUIDFromBytes((user + ":" + device + ":" + kind + ":" + local).toByteArray(Charsets.UTF_8)).toString()
        val purchases = dao.getAllPurchases()
        val entries = dao.getAllEntries().groupBy { it.purchaseId }
        for (p in purchases) {
            val pid = id("purchase",p.id)
            val lines = entries[p.id].orEmpty()
            var photo: String? = null
            p.receiptPhoto?.let { name ->
                val file = File(File(context.filesDir,"receipts"),name)
                if (file.isFile) {
                    photo = user + "/" + pid + ".jpg"
                    request("/storage/v1/object/receipts/" + photo,token,file.readBytes(),"image/jpeg",true)
                }
            }
            post("/rest/v1/purchases",token,JSONObject().put("id",pid).put("user_id",user)
                .put("date",LedgerCsv.normalizeDate(p.date)).put("retailer",p.retailer)
                .put("receipt_total",p.receiptTotal ?: lines.sumOf { it.amount })
                .put("receipt_photo",photo ?: JSONObject.NULL),true)
            if (lines.isNotEmpty()) {
                val batch = JSONArray()
                lines.forEachIndexed { position,e ->
                    batch.put(JSONObject().put("id",id("entry",e.id)).put("user_id",user).put("purchase_id",pid)
                        .put("amount",e.amount).put("category",e.category).put("secondary_category",e.secondaryCategory)
                        .put("necessity",e.necessity ?: JSONObject.NULL).put("details",e.details)
                        .put("more_information",e.moreInformation).put("payment_method",e.paymentMethod)
                        .put("legacy_person",e.legacyPerson).put("position",position))
                }
                request("/rest/v1/expense_entries",token,batch.toString().toByteArray(Charsets.UTF_8),upsert=true)
            }
        }
        return purchases.size
    }
}
