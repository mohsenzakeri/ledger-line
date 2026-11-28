package com.mohsenzakeri.ledgerline.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.Delete
import androidx.room.Transaction
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "purchases")
data class PurchaseEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val date: String,
    val retailer: String,
    val receiptTotal: Double? = null,
    val receiptPhoto: String? = null
)

@Entity(tableName = "expense_entries")
data class ExpenseEntryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val purchaseId: Long,
    val amount: Double,
    val category: String,
    val secondaryCategory: String = "",
    val necessity: Int? = null,
    val details: String = "",
    val moreInformation: String = "",
    // Kept for importing and exporting legacy CSV rows; not shown in new-entry UI.
    val legacyPerson: String = "",
    @androidx.room.ColumnInfo(defaultValue = "''") val paymentMethod: String = ""
)

@Entity(tableName = "cloud_purchase_links")
data class CloudPurchaseLink(
    @PrimaryKey val localId: Long,
    val cloudId: String,
    val revision: String
)

data class CategoryTotal(val category: String, val total: Double)

@Dao
interface LedgerDao {
    @Query("SELECT * FROM cloud_purchase_links")
    suspend fun cloudLinks(): List<CloudPurchaseLink>
    @Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun putCloudLink(link: CloudPurchaseLink)
    @Query("DELETE FROM cloud_purchase_links WHERE localId = :id")
    suspend fun deleteCloudLink(id: Long)
    @Transaction
    suspend fun cacheCloudPurchase(purchase: PurchaseEntity, entries: List<ExpenseEntryEntity>, cloudId: String, revision: String): Long {
        val id = if (purchase.id == 0L) insertPurchase(purchase) else {
            updatePurchase(purchase)
            deleteEntries(purchase.id)
            purchase.id
        }
        insertEntries(entries.map { it.copy(id = 0, purchaseId = id) })
        putCloudLink(CloudPurchaseLink(id, cloudId, revision))
        return id
    }
    @Transaction
    suspend fun removeCloudPurchase(id: Long) {
        deletePurchase(id)
        deleteCloudLink(id)
    }
    @Insert suspend fun insertPurchase(purchase: PurchaseEntity): Long
    @Insert suspend fun insertEntries(entries: List<ExpenseEntryEntity>)
    @Query("SELECT * FROM purchases WHERE id = :id LIMIT 1")
    suspend fun getPurchase(id: Long): PurchaseEntity?
    @Query("SELECT * FROM expense_entries WHERE purchaseId = :purchaseId ORDER BY id")
    suspend fun getEntries(purchaseId: Long): List<ExpenseEntryEntity>
    @Transaction
    suspend fun importCsvRows(rows: List<Pair<Map<String, String>, Double>>) {
        val groups = rows.groupBy { (row, _) ->
            val purchaseId = row["Purchase ID"].orEmpty().trim()
            if (purchaseId.isNotEmpty()) listOf("id", purchaseId)
            else listOf("match", row.getValue("Date").trim(),
                row.getValue("Retailer").trim().lowercase(java.util.Locale.ROOT),
                row["Payment Method"].orEmpty().trim().lowercase(java.util.Locale.ROOT))
        }
        groups.values.forEach { group ->
            val first = group.first().first
            require(group.all { (row, _) -> row.getValue("Date").trim() == first.getValue("Date").trim() && row.getValue("Retailer").trim().equals(first.getValue("Retailer").trim(), ignoreCase = true) }) { "Conflicting dates or retailers for Purchase ID " + first["Purchase ID"].orEmpty() }
            val total = group.fold(java.math.BigDecimal.ZERO) { sum, (_, amount) ->
                sum.add(java.math.BigDecimal.valueOf(amount))
            }.toDouble()
            val id = insertPurchase(PurchaseEntity(date = first.getValue("Date").trim(),
                retailer = first.getValue("Retailer").trim(), receiptTotal = total))
            insertEntries(group.map { (row, amount) ->
                ExpenseEntryEntity(purchaseId = id, amount = amount,
                    category = row.getValue("Category"), secondaryCategory = row.getValue("Secondary-Category"),
                    necessity = row.getValue("Necessity").trim().toIntOrNull(),
                    details = row.getValue("Details"), moreInformation = row.getValue("More Information"),
                    legacyPerson = row["Person"].orEmpty(), paymentMethod = row["Payment Method"].orEmpty().trim())
            })
        }
    }
    @Query("SELECT * FROM purchases ORDER BY date DESC, id DESC")
    suspend fun getAllPurchases(): List<PurchaseEntity>
    @Query("DELETE FROM expense_entries WHERE purchaseId = :purchaseId")
    suspend fun deleteEntries(purchaseId: Long)
    @Query("DELETE FROM purchases WHERE id = :id")
    suspend fun deletePurchaseRow(id: Long)
    @Transaction suspend fun deletePurchase(id: Long) { deleteEntries(id); deletePurchaseRow(id) }
    @Transaction suspend fun replacePurchase(purchase: PurchaseEntity, entries: List<ExpenseEntryEntity>) {
        updatePurchase(purchase); deleteEntries(purchase.id); insertEntries(entries)
    }
    @androidx.room.Update suspend fun updatePurchase(purchase: PurchaseEntity)
    @Query("SELECT * FROM expense_entries ORDER BY id")
    suspend fun getAllEntries(): List<ExpenseEntryEntity>
    @Query("SELECT category, SUM(amount) AS total FROM expense_entries GROUP BY category ORDER BY total DESC")
    fun observeCategoryTotals(): Flow<List<CategoryTotal>>
    @Query("SELECT * FROM purchases ORDER BY date DESC, id DESC")
    fun observePurchases(): Flow<List<PurchaseEntity>>
    @Query("SELECT * FROM expense_entries WHERE purchaseId = :purchaseId ORDER BY id")
    fun observeEntries(purchaseId: Long): Flow<List<ExpenseEntryEntity>>
    @Query("SELECT * FROM expense_entries ORDER BY id DESC")
    fun observeAllEntries(): Flow<List<ExpenseEntryEntity>>
    @Query("SELECT COALESCE(SUM(amount), 0) FROM expense_entries")
    fun observeTotalSpent(): Flow<Double>
}

@Database(entities = [PurchaseEntity::class, ExpenseEntryEntity::class, CloudPurchaseLink::class], version = 4, exportSchema = false)
abstract class LedgerDatabase : RoomDatabase() {
    abstract fun ledgerDao(): LedgerDao

    companion object {
        @Volatile private var INSTANCE: LedgerDatabase? = null
        fun get(context: Context): LedgerDatabase = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(
                context.applicationContext,
                LedgerDatabase::class.java,
                "ledgerline.db"
            ).addMigrations(object : androidx.room.migration.Migration(1, 2) {
                override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE expense_entries ADD COLUMN paymentMethod TEXT NOT NULL DEFAULT ''")
                }
            }, object : androidx.room.migration.Migration(2, 3) {
                override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE purchases ADD COLUMN receiptPhoto TEXT")
                }
            }, object : androidx.room.migration.Migration(3, 4) {
                override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE IF NOT EXISTS cloud_purchase_links (localId INTEGER NOT NULL PRIMARY KEY, cloudId TEXT NOT NULL, revision TEXT NOT NULL)")
                }
            }).build().also { INSTANCE = it }
        }
    }
}
