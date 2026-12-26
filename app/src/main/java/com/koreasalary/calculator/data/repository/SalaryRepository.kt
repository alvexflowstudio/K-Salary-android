package com.koreasalary.calculator.data.repository

import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.koreasalary.calculator.data.local.AppDatabase
import com.koreasalary.calculator.data.local.entity.DayRecordEntity
import com.koreasalary.calculator.data.local.entity.MonthlySnapshotEntity
import com.koreasalary.calculator.data.local.entity.ShiftTemplateEntity
import com.koreasalary.calculator.data.model.AllowancesState
import com.koreasalary.calculator.data.model.BackupPayload
import com.koreasalary.calculator.data.model.CompanySize
import com.koreasalary.calculator.data.model.DeductionSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.StringReader
import java.time.LocalDate
import java.time.YearMonth

class SalaryRepository(
    private val database: AppDatabase
) {
    companion object {
        private const val CURRENT_BACKUP_VERSION = 4
        private const val MAX_BACKUP_JSON_DEPTH = 64
    }

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val backupGson: Gson = GsonBuilder().setStrictness(Strictness.STRICT).create()

    // 1. Shift Templates
    fun getAllShiftTemplates(): Flow<List<ShiftTemplateEntity>> {
        return database.shiftTemplateDao().getAllTemplates()
    }

    suspend fun saveShiftTemplate(template: ShiftTemplateEntity): Long = withContext(Dispatchers.IO) {
        if (template.id == 0L) {
            database.shiftTemplateDao().insert(template)
        } else {
            database.shiftTemplateDao().update(template)
            template.id
        }
    }

    suspend fun deleteShiftTemplate(id: Long) = withContext(Dispatchers.IO) {
        database.shiftTemplateDao().deleteById(id)
    }

    // 2. Day Records (DTR Calendar)
    fun getDayRecordsForMonth(yearMonth: String): Flow<List<DayRecordEntity>> {
        return database.dayRecordDao().getDaysByMonth(yearMonth)
    }

    suspend fun saveDayRecord(record: DayRecordEntity) = withContext(Dispatchers.IO) {
        database.dayRecordDao().insertOrUpdate(record)
    }

    suspend fun saveDayRecords(records: List<DayRecordEntity>) = withContext(Dispatchers.IO) {
        database.dayRecordDao().insertOrUpdateAll(records)
    }

    suspend fun getDayRecord(date: String): DayRecordEntity? = withContext(Dispatchers.IO) {
        database.dayRecordDao().getDayByDate(date)
    }

    suspend fun deleteDayRecord(date: String) = withContext(Dispatchers.IO) {
        database.dayRecordDao().deleteByDate(date)
    }

    // 3. Monthly Snapshots (one independent settings record per YYYY-MM)
    fun getMonthlySnapshot(yearMonth: String): Flow<MonthlySnapshotEntity?> {
        return database.monthlySnapshotDao().getSnapshot(yearMonth)
    }

    suspend fun saveMonthlySnapshot(
        yearMonth: String,
        hourlyRate: Double,
        deductions: DeductionSettings,
        allowances: AllowancesState
    ) = withContext(Dispatchers.IO) {
        val snapshot = MonthlySnapshotEntity(
            yearMonth = yearMonth,
            hourlyRate = hourlyRate,
            deductionsJson = gson.toJson(deductions),
            allowancesJson = gson.toJson(allowances),
            updatedAt = System.currentTimeMillis()
        )
        database.monthlySnapshotDao().insertOrUpdate(snapshot)
    }

    fun parseDeductionsJson(json: String?): DeductionSettings {
        if (json.isNullOrBlank()) return DeductionSettings()
        return try {
            val parsed = gson.fromJson(json, DeductionSettings::class.java)
            (parsed ?: DeductionSettings()).copy(customDeductions = parsed?.customDeductions.orEmpty())
        } catch (e: Exception) {
            DeductionSettings()
        }
    }

    fun parseAllowancesJson(json: String?): AllowancesState {
        if (json.isNullOrBlank()) return AllowancesState()
        return try {
            val parsed = gson.fromJson(json, AllowancesState::class.java)
            (parsed ?: AllowancesState()).copy(customBonuses = parsed?.customBonuses.orEmpty())
        } catch (e: Exception) {
            AllowancesState()
        }
    }

    // 4. Backup & Restore (JSON Export / Import)
    suspend fun exportDataToJson(): String = withContext(Dispatchers.IO) {
        val templates = database.shiftTemplateDao().getAllTemplatesSync()
        val dayRecords = database.dayRecordDao().getAllRecords()
        val snapshots = database.monthlySnapshotDao().getAllSnapshots()

        val payload = BackupPayload(
            version = CURRENT_BACKUP_VERSION,
            timestamp = System.currentTimeMillis(),
            templates = templates,
            dayRecords = dayRecords,
            snapshots = snapshots
        )
        gson.toJson(payload)
    }

    suspend fun importDataFromJson(json: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val normalizedJson = normalizeBackupJson(json) ?: return@withContext false
            val payload = backupGson.fromJson(normalizedJson, BackupPayload::class.java)
                ?: return@withContext false
            val templates = payload.templates.ifEmpty { ShiftTemplateEntity.builtInDefaults() }
            // Legacy rows without IDs must receive generated IDs after all explicit IDs are reserved.
            val (identifiedTemplates, generatedTemplates) = templates.partition { it.id != 0L }

            database.withTransaction {
                // Импорт переносит состояние приложения целиком. Старые записи,
                // которых нет в файле, не должны оставаться на новом устройстве.
                database.dayRecordDao().clearAll()
                database.monthlySnapshotDao().clearAll()
                database.shiftTemplateDao().clearAll()

                database.shiftTemplateDao().insertAll(identifiedTemplates + generatedTemplates)
                if (payload.dayRecords.isNotEmpty()) {
                    database.dayRecordDao().insertOrUpdateAll(payload.dayRecords)
                }
                if (payload.snapshots.isNotEmpty()) {
                    payload.snapshots.forEach { snapshot ->
                        database.monthlySnapshotDao().insertOrUpdate(snapshot)
                    }
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Validate the original envelope before applying legacy defaults. Missing or
     * invalid collections are not equivalent to explicitly empty collections:
     * import replaces the entire database, rather than merging records.
     */
    private fun normalizeBackupJson(json: String): JsonObject? {
        val root = readBackupObject(json)
        val version = root.get("version")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asBigDecimal?.intValueExact() ?: return null
        if (version !in 1..CURRENT_BACKUP_VERSION) return null

        // The timestamp is informational and can be absent.
        if (!root.validPrimitives(listOf("timestamp"), required = false) { it.isWholeLong() }) {
            return null
        }

        val collections = listOf("templates", "dayRecords", "snapshots")
        if (collections.any { name ->
                val value = root.get(name)
                value == null || !value.isJsonArray || value.asJsonArray.any { !it.isJsonObject }
            }) return null

        // v4 exports contain every non-null entity property. Legacy backups
        // may omit primitive fields introduced in newer schemas.
        val complete = version == 4
        val hourFields = listOf("regularHours", "scheduledBaseHours", "overtimeHours",
            "nightHours", "holidayHours", "holidayOvertimeHours")
        val paidFlags = listOf("isPaidHoliday", "isSundayPay")

        val templateIds = mutableSetOf<Long>()
        for (element in root.getAsJsonArray("templates")) {
            val row = element.asJsonObject
            if (!row.validPrimitives(listOf("title", "colorHex"), true) { it.isString } ||
                !row.validPrimitives(hourFields, complete) { it.isFiniteNumber() } ||
                !row.validPrimitives(paidFlags + "isDefault", complete) { it.isBoolean } ||
                !row.validPrimitives(listOf("id"), complete) { it.isWholeLong() } ||
                !row.validPrimitives(listOf("orderIndex", "workHoursVersion"), complete) { it.isWholeInt() }
            ) return null
            val id = row.get("id")?.asLong ?: 0L
            if (complete && id == 0L) return null
            if (id != 0L && !templateIds.add(id)) return null
        }

        val dates = mutableSetOf<String>()
        for (element in root.getAsJsonArray("dayRecords")) {
            val row = element.asJsonObject
            if (!row.validPrimitives(listOf("date", "yearMonth", "note"), true) { it.isString } ||
                !row.validPrimitives(hourFields, complete) { it.isFiniteNumber() } ||
                !row.validPrimitives(paidFlags, complete) { it.isBoolean } ||
                !row.validPrimitives(listOf("workHoursVersion"), complete) { it.isWholeInt() }
            ) return null
            val templateId = row.get("templateId")
            if (templateId != null && !templateId.isJsonNull &&
                (!templateId.isJsonPrimitive || !templateId.asJsonPrimitive.isWholeLong())
            ) return null
            val date = row.get("date").asString
            val month = row.get("yearMonth").asString
            val parsedDate = LocalDate.parse(date)
            if (parsedDate.toString() != date || YearMonth.from(parsedDate).toString() != month ||
                !dates.add(date)
            ) return null
        }

        val months = mutableSetOf<String>()
        for (element in root.getAsJsonArray("snapshots")) {
            val row = element.asJsonObject
            if (!row.validPrimitives(listOf("yearMonth", "deductionsJson", "allowancesJson"), true) { it.isString } ||
                !row.validPrimitives(listOf("hourlyRate"), complete) { it.isFiniteNumber() } ||
                !row.validPrimitives(listOf("isFrozen"), complete) { it.isBoolean } ||
                !row.validPrimitives(listOf("updatedAt"), complete) { it.isWholeLong() }
            ) return null
            val month = row.get("yearMonth").asString
            if (YearMonth.parse(month).toString() != month || !months.add(month)) return null
            // A legacy snapshot may contain an empty settings string.
            val deductions = row.get("deductionsJson").asString
            val allowances = row.get("allowancesJson").asString
            if (deductions.isNotBlank()) {
                val settings = readBackupObject(deductions)
                if (!settings.validBackupItems("customDeductions")) return null
                backupGson.fromJson(settings, DeductionSettings::class.java)
            }
            if (allowances.isNotBlank()) {
                val settings = readBackupObject(allowances)
                if (!settings.validBackupItems("customBonuses")) return null
                backupGson.fromJson(settings, AllowancesState::class.java)
            }

            // Older backups can omit companySize.
            if (!row.has("companySize") && !complete) {
                row.addProperty("companySize", CompanySize.FIVE_OR_MORE.name)
            }
            if (!row.validPrimitives(listOf("companySize"), true) {
                    it.isString && CompanySize.entries.any { size -> size.name == it.asString }
                }) return null
        }

        return root
    }

    private fun readBackupObject(json: String): JsonObject =
        backupGson.newJsonReader(StringReader(json)).use { reader ->
            val root = reader.readUniqueJson(depth = 0)
            require(root.isJsonObject && reader.peek() == JsonToken.END_DOCUMENT)
            root.asJsonObject
        }

    // Gson's usual tree parser keeps the last value for repeated object members.
    private fun JsonReader.readUniqueJson(depth: Int): JsonElement {
        require(depth <= MAX_BACKUP_JSON_DEPTH)
        return when (peek()) {
            JsonToken.BEGIN_OBJECT -> JsonObject().apply {
                beginObject()
                while (hasNext()) {
                    val name = nextName()
                    require(!has(name))
                    add(name, readUniqueJson(depth + 1))
                }
                endObject()
            }
            JsonToken.BEGIN_ARRAY -> JsonArray().apply {
                beginArray()
                while (hasNext()) add(readUniqueJson(depth + 1))
                endArray()
            }
            else -> backupGson.getAdapter(JsonElement::class.java).read(this)
        }
    }

    private fun JsonObject.validPrimitives(
        names: List<String>,
        required: Boolean,
        valid: (JsonPrimitive) -> Boolean
    ): Boolean = names.all { name ->
        val value = get(name)
        if (value == null) !required
        else value.isJsonPrimitive && valid(value.asJsonPrimitive)
    }

    private fun JsonObject.validBackupItems(name: String): Boolean {
        val items = get(name) ?: return true
        return items.isJsonArray && items.asJsonArray.all { item ->
            item.isJsonObject && item.asJsonObject.run {
                validPrimitives(listOf("id", "title"), required = true) { it.isString } &&
                    validPrimitives(listOf("amount"), required = false) { it.isFiniteNumber() }
            }
        }
    }

    private fun JsonPrimitive.isFiniteNumber(): Boolean = isNumber && asDouble.isFinite()

    private fun JsonPrimitive.isWholeLong(): Boolean =
        isNumber && runCatching { asBigDecimal.longValueExact() }.isSuccess

    private fun JsonPrimitive.isWholeInt(): Boolean =
        isNumber && runCatching { asBigDecimal.intValueExact() }.isSuccess

    suspend fun resetAllData() = withContext(Dispatchers.IO) {
        database.dayRecordDao().clearAll()
        database.monthlySnapshotDao().clearAll()
        database.shiftTemplateDao().clearAll()
        database.shiftTemplateDao().insertAll(ShiftTemplateEntity.builtInDefaults())
    }
}
