package com.mohsenzakeri.ledgerline.data

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object FullBackup {
    suspend fun export(context: Context, uri: Uri): Int {
        val db = LedgerDatabase.get(context)
        val (purchases, entries) = db.withTransaction {
            db.ledgerDao().getAllPurchases() to db.ledgerDao().getAllEntries()
        }
        val byId = purchases.associateBy { it.id }
        val rows = entries.sortedWith(compareBy({ byId[it.purchaseId]?.date.orEmpty() }, { it.purchaseId }, { it.id }))
            .map { e ->
                val p = requireNotNull(byId[e.purchaseId])
                listOf(p.date,e.amount.toString(),e.paymentMethod,e.category,e.secondaryCategory,
                    e.necessity?.toString() ?: "",p.retailer,e.details,e.moreInformation,p.id.toString())
            }
        val manifest = JSONObject().put("format_version",1).put("created_at",java.time.Instant.now().toString())
        val mapping = JSONArray()
        val folder = File(context.filesDir,"receipts")
        val photos = folder.listFiles()?.filter { it.isFile }?.associateBy { it.name }.orEmpty()
        val missing = JSONArray()
        purchases.forEach { p ->
            val name = p.receiptPhoto
            val path = name?.let { if (photos.containsKey(it)) "receipts/"+it else null }
            if (name != null && path == null) missing.put(p.id)
            mapping.put(JSONObject().put("purchase_id",p.id.toString()).put("receipt",path ?: JSONObject.NULL))
        }
        manifest.put("purchases",mapping).put("missing_receipt_purchase_ids",missing)
        val preferences = JSONObject()
        context.getSharedPreferences("ledgerline_preferences",Context.MODE_PRIVATE).all.forEach { (k,v) ->
            preferences.put(k,if (v is Set<*>) JSONArray(v.toList()) else v)
        }
        val output = requireNotNull(context.contentResolver.openOutputStream(uri,"wt"))
        ZipOutputStream(output.buffered()).use { zip ->
            fun write(name: String, value: String) {
                zip.putNextEntry(ZipEntry(name)); zip.write(value.toByteArray(Charsets.UTF_8)); zip.closeEntry()
            }
            write("purchases.csv",LedgerCsv.encode(rows))
            write("manifest.json",manifest.toString(2))
            write("preferences.json",preferences.toString(2))
            val legacy = JSONArray()
            entries.forEach { e -> legacy.put(JSONObject().put("purchase_id",e.purchaseId.toString())
                .put("entry_id",e.id.toString()).put("legacy_person",e.legacyPerson)) }
            write("legacy_entries.json",legacy.toString(2))
            photos.forEach { (name,file) ->
                zip.putNextEntry(ZipEntry("receipts/"+name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return missing.length()
    }
}
