package com.koreasalary.calculator

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.koreasalary.calculator.data.local.AppDatabase
import com.koreasalary.calculator.data.local.entity.DayRecordEntity
import com.koreasalary.calculator.data.local.entity.MonthlySnapshotEntity
import com.koreasalary.calculator.data.local.entity.ShiftTemplateEntity
import com.koreasalary.calculator.data.model.*
import com.koreasalary.calculator.data.repository.SalaryRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class CalendarStorageTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun versionFiveUpgradePreservesRawRecordsTemplatesAndSnapshotAndRoundTripsBackup() = runBlocking {
        val name = "calendar-migration-test.db"
        context.deleteDatabase(name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE IF NOT EXISTS `shift_templates` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `colorHex` TEXT NOT NULL, `regularHours` REAL NOT NULL, `scheduledBaseHours` REAL NOT NULL, `overtimeHours` REAL NOT NULL, `nightHours` REAL NOT NULL, `holidayHours` REAL NOT NULL, `holidayOvertimeHours` REAL NOT NULL, `isPaidHoliday` INTEGER NOT NULL, `isSundayPay` INTEGER NOT NULL, `isDefault` INTEGER NOT NULL, `orderIndex` INTEGER NOT NULL)")
                    db.execSQL("CREATE TABLE IF NOT EXISTS `day_records` (`date` TEXT NOT NULL, `yearMonth` TEXT NOT NULL, `regularHours` REAL NOT NULL, `scheduledBaseHours` REAL NOT NULL, `overtimeHours` REAL NOT NULL, `nightHours` REAL NOT NULL, `holidayHours` REAL NOT NULL, `holidayOvertimeHours` REAL NOT NULL, `isPaidHoliday` INTEGER NOT NULL, `isSundayPay` INTEGER NOT NULL, `templateId` INTEGER, `note` TEXT NOT NULL, PRIMARY KEY(`date`))")
                    db.execSQL("CREATE TABLE IF NOT EXISTS `monthly_snapshots` (`yearMonth` TEXT NOT NULL, `hourlyRate` REAL NOT NULL, `companySize` TEXT NOT NULL, `deductionsJson` TEXT NOT NULL, `allowancesJson` TEXT NOT NULL, `isFrozen` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`yearMonth`))")
                        db.execSQL("INSERT INTO day_records VALUES ('2026-11-01','2026-11',8,4,2.5,4,3,0.5,1,1,7,'legacy note')")
                        db.execSQL("INSERT INTO shift_templates VALUES (7,'legacy','#476A9C',8,4,2.5,4,3,0.5,1,1,0,5)")
                        db.execSQL("INSERT INTO monthly_snapshots VALUES ('2026-11',10000,'FIVE_OR_MORE','{}','{}',0,123)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build())
        helper.writableDatabase.close()
        helper.close()
        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_5_6).build()
        try {
            val before = database.dayRecordDao().getDayByDate("2026-11-01")!!
            assertEquals(1, before.workHoursVersion)
            assertEquals(8.0, before.regularHours, 0.0)
            assertEquals(2.5, before.overtimeHours, 0.0)
            assertEquals(3.0, before.holidayHours, 0.0)
            assertEquals("legacy note", before.note)
            assertEquals(7L, before.templateId)
            val template = database.shiftTemplateDao().getAllTemplatesSync().single()
            assertEquals(1, template.workHoursVersion)
            assertEquals(WorkHours.from(before), WorkHours.from(template.recordFor(LocalDate.parse(before.date))))
            val snapshot = database.monthlySnapshotDao().getAllSnapshots().single()
            assertEquals(10000.0, snapshot.hourlyRate, 0.0)
            val repository = SalaryRepository(database)
            val json = repository.exportDataToJson()
            assertTrue(json.contains("\"version\": 4"))
            assertTrue(repository.importDataFromJson(json))
            assertEquals(before, database.dayRecordDao().getDayByDate(before.date))
            assertEquals(template, database.shiftTemplateDao().getAllTemplatesSync().single())
            assertEquals(snapshot, database.monthlySnapshotDao().getAllSnapshots().single())
        } finally { database.close(); context.deleteDatabase(name) }
    }

    @Test fun oldBackupsAndNewExplicitRecordsRoundTripThroughRealRoom() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repository = SalaryRepository(database)
            for (version in 1..3) {
                val json = """{"version":$version,"templates":[{"id":7,"title":"old","colorHex":"#476A9C","regularHours":8,"isSundayPay":true}],"dayRecords":[{"date":"2026-11-01","yearMonth":"2026-11","regularHours":8,"overtimeHours":2.5,"holidayHours":3,"isSundayPay":true,"note":"old"}],"snapshots":[]}"""
                assertTrue(repository.importDataFromJson(json))
                val old = database.dayRecordDao().getDayByDate("2026-11-01")!!
                assertEquals(0, old.workHoursVersion)
                assertEquals(WorkHours(0.0, 2.5, 0.0, 8.0, 3.0), WorkHours.from(old))
                val backup = repository.exportDataToJson()
                assertTrue(repository.importDataFromJson(backup))
                assertEquals(old, database.dayRecordDao().getDayByDate(old.date))
            }
            val explicit = DayRecordEntity("2026-11-02", "2026-11", regularHours = 8.0,
                overtimeHours = 2.5, holidayHours = 3.0, isSundayPay = true, isPaidHoliday = true)
            repository.saveDayRecord(explicit)
            val backup = repository.exportDataToJson()
            assertTrue(repository.importDataFromJson(backup))
            assertEquals(explicit, database.dayRecordDao().getDayByDate(explicit.date))
            assertEquals(8.0, WorkHours.from(explicit).regular, 0.0)
        } finally { database.close() }
    }

    private data class StoredRows(
        val templates: List<ShiftTemplateEntity>,
        val days: List<DayRecordEntity>,
        val snapshots: List<MonthlySnapshotEntity>
    )

    private suspend fun rows(database: AppDatabase) = StoredRows(
        database.shiftTemplateDao().getAllTemplatesSync(),
        database.dayRecordDao().getAllRecords().sortedBy { it.date },
        database.monthlySnapshotDao().getAllSnapshots()
    )

    private suspend fun seedBackupTest(database: AppDatabase) {
        database.shiftTemplateDao().insert(ShiftTemplateEntity(
            id = 71, title = "Synthetic shift", colorHex = "#476A9C",
            regularHours = 8.0, overtimeHours = 2.5, orderIndex = 3
        ))
        database.dayRecordDao().insertOrUpdateAll(listOf(
            DayRecordEntity("2099-01-02", "2099-01", regularHours = 8.0,
                overtimeHours = 2.5, nightHours = 4.0, templateId = 71L, note = "Synthetic note"),
            DayRecordEntity("2099-02-01", "2099-02", holidayHours = 8.0,
                holidayOvertimeHours = 2.0, isPaidHoliday = true, note = "Second month")
        ))
        database.monthlySnapshotDao().insertOrUpdate(MonthlySnapshotEntity(
            yearMonth = "2099-01", hourlyRate = 12345.0,
            deductionsJson = """{"isBusinessTax33Enabled":true}""",
            allowancesJson = """{"fuelAllowance":3000}""", updatedAt = 123L
        ))
        database.monthlySnapshotDao().insertOrUpdate(MonthlySnapshotEntity(
            yearMonth = "2099-02", hourlyRate = 23456.0,
            deductionsJson = "{}", allowancesJson = "{}", updatedAt = 456L
        ))
    }

    @Test fun malformedBackupsAreRejectedWithoutChangingAnyStoredRow() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            seedBackupTest(database)
            val repository = SalaryRepository(database)
            val before = rows(database)
            val valid = JsonParser.parseString(repository.exportDataToJson()).asJsonObject
            val bad = mutableListOf(
                "{}" to "{}",
                "unrelated object" to """{"unrelated":true}""",
                "no root object" to "[]",
                "null root" to "null",
                "invalid syntax" to "{",
                "trailing input" to valid.toString() + "{}",
                "duplicate collection" to valid.toString().replaceFirst(
                    "{", """{"dayRecords":[],"""
                ),
                "non-standard JSON" to valid.toString().replaceFirst("{", "{/* comment */"),
                "excessive nesting" to valid.toString().replaceFirst(
                    "{", """{"extra":""" + "[".repeat(70) + "0" + "]".repeat(70) + ","
                )
            )
            for (name in listOf("templates", "dayRecords", "snapshots")) {
                bad += "$name absent" to valid.deepCopy().apply { remove(name) }.toString()
                for (wrong in listOf(JsonNull.INSTANCE, JsonObject(), JsonPrimitive("oops"),
                    JsonPrimitive(5), JsonPrimitive(true))) {
                    bad += "$name wrong type $wrong" to valid.deepCopy().apply { add(name, wrong) }.toString()
                }
                for (wrong in listOf(JsonNull.INSTANCE, JsonObject(), JsonPrimitive("oops"))) {
                    bad += "$name invalid item $wrong" to valid.deepCopy().apply {
                        add(name, JsonArray().apply { add(wrong) })
                    }.toString()
                }
            }
            bad += "version absent" to valid.deepCopy().apply { remove("version") }.toString()
            for (wrong in listOf(JsonNull.INSTANCE, JsonPrimitive("4"), JsonPrimitive(false),
                JsonObject(), JsonPrimitive(0), JsonPrimitive(-1), JsonPrimitive(4.5), JsonPrimitive(5),
                JsonPrimitive(4294967300L))) {
                bad += "invalid version $wrong" to valid.deepCopy().apply { add("version", wrong) }.toString()
            }
            for ((collection, field) in listOf(
                "templates" to "regularHours", "dayRecords" to "workHoursVersion",
                "dayRecords" to "note", "snapshots" to "hourlyRate",
                "snapshots" to "companySize"
            )) {
                bad += "$collection missing $field" to valid.deepCopy().apply {
                    getAsJsonArray(collection)[0].asJsonObject.remove(field)
                }.toString()
            }
            bad += "wrong numeric type" to valid.deepCopy().apply {
                getAsJsonArray("dayRecords")[0].asJsonObject.addProperty("regularHours", "8")
            }.toString()
            bad += "mismatched day and month" to valid.deepCopy().apply {
                getAsJsonArray("dayRecords")[0].asJsonObject.addProperty("yearMonth", "2099-03")
            }.toString()
            bad += "duplicate day" to valid.deepCopy().apply {
                val days = getAsJsonArray("dayRecords")
                days.add(days[0].deepCopy())
            }.toString()
            for (name in listOf("templates", "snapshots")) {
                bad += "duplicate $name" to valid.deepCopy().apply {
                    val collection = getAsJsonArray(name)
                    collection.add(collection[0].deepCopy())
                }.toString()
            }
            bad += "invalid nested snapshot JSON" to valid.deepCopy().apply {
                getAsJsonArray("snapshots")[0].asJsonObject.addProperty("deductionsJson", "[")
            }.toString()
            bad += "invalid nested snapshot row" to valid.deepCopy().apply {
                getAsJsonArray("snapshots")[0].asJsonObject.addProperty(
                    "allowancesJson", """{"customBonuses":[null]}"""
                )
            }.toString()

            for ((label, json) in bad) {
                assertFalse(label, repository.importDataFromJson(json))
                assertEquals(label, before, rows(database))
            }
        } finally { database.close() }
    }

    @Test fun supportedBackupsRestoreAndExplicitEmptyBackupRemainsValid() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val emptyDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            seedBackupTest(database)
            val repository = SalaryRepository(database)
            val original = rows(database)
            val current = repository.exportDataToJson()
            assertTrue(repository.importDataFromJson(current))
            assertEquals(original, rows(database))

            for (version in 1..3) {
                // Sparse legacy format matches the existing compatibility fixture.
                val json = """{"version":$version,"templates":[{"id":7,"title":"old","colorHex":"#476A9C","regularHours":8,"isSundayPay":true}],"dayRecords":[{"date":"2026-11-01","yearMonth":"2026-11","regularHours":8,"overtimeHours":2.5,"holidayHours":3,"isSundayPay":true,"note":"old"}],"snapshots":[{"yearMonth":"2026-11","hourlyRate":10000,"deductionsJson":"{}","allowancesJson":"{}","updatedAt":123}]}"""
                assertTrue("legacy v$version", repository.importDataFromJson(json))
                val restored = rows(database)
                assertEquals("old", restored.days.single().note)
                assertEquals(0, restored.days.single().workHoursVersion)
                assertEquals(10000.0, restored.snapshots.single().hourlyRate, 0.0)
                assertEquals(CompanySize.FIVE_OR_MORE, restored.snapshots.single().companySize)
                assertEquals("old", restored.templates.single().title)
                assertTrue(repository.importDataFromJson(repository.exportDataToJson()))
                assertEquals(restored, rows(database))
            }

            val empty = JsonParser.parseString(SalaryRepository(emptyDatabase).exportDataToJson()).asJsonObject
            for (version in 1..4) {
                assertTrue(repository.importDataFromJson(current))
                assertEquals(original, rows(database))
                empty.addProperty("version", version)
                assertTrue("empty v$version", repository.importDataFromJson(empty.toString()))
                val restoredEmpty = rows(database)
                assertTrue(restoredEmpty.days.isEmpty())
                assertTrue(restoredEmpty.snapshots.isEmpty())
                assertEquals(ShiftTemplateEntity.builtInDefaults(), restoredEmpty.templates.map { it.copy(id = 0) })
            }
        } finally {
            emptyDatabase.close()
            database.close()
        }
    }

    @Test fun legacyTemplatesWithGeneratedIdsKeepEveryRow() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repository = SalaryRepository(database)
            val json = """{"version":1,"templates":[{"title":"Generated","colorHex":"#476A9C"},
                {"id":1,"title":"Explicit","colorHex":"#476A9C"}],"dayRecords":[],"snapshots":[]}"""
            assertTrue(repository.importDataFromJson(json))
            assertEquals(
                mapOf(1L to "Explicit", 2L to "Generated"),
                rows(database).templates.associate { it.id to it.title }
            )
        } finally { database.close() }
    }

    @Test fun failureDuringReplacementRollsBackAllThreeTables() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            seedBackupTest(database)
            val repository = SalaryRepository(database)
            val before = rows(database)
            val backup = JsonParser.parseString(repository.exportDataToJson()).asJsonObject
            backup.getAsJsonArray("templates")[0].asJsonObject.addProperty("title", "Replacement")
            backup.getAsJsonArray("dayRecords")[0].asJsonObject.addProperty("note", "Replacement")
            backup.getAsJsonArray("snapshots")[0].asJsonObject.addProperty("hourlyRate", 30000.0)
            // Fail the last category after the DELETEs and prior inserts have executed.
            database.openHelper.writableDatabase.execSQL(
                """CREATE TRIGGER fail_import_snapshot BEFORE INSERT ON monthly_snapshots
                   BEGIN SELECT RAISE(ABORT, 'test rollback'); END"""
            )
            assertFalse(repository.importDataFromJson(backup.toString()))
            assertEquals(before, rows(database))
        } finally { database.close() }
    }

}
