package com.example.qqaihelper.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.nio.file.Files
import java.nio.file.FileAlreadyExistsException
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyMemoMigratorTest {
    private lateinit var context: Context
    private lateinit var helper: ScheduleDbHelper
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        helper = ScheduleDbHelper(context)
        tempDir = File(context.cacheDir, "legacy-memo-${System.nanoTime()}").apply {
            check(mkdirs()) { "Could not create test directory: $absolutePath" }
        }
    }

    @After
    fun tearDown() {
        helper.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        tempDir.deleteRecursively()
    }

    @Test
    fun selectedLegacyDocumentImportsIntoExistingDatabaseOnce() {
        helper.writableDatabase
        val raw = "来源: QQ\n摘要: 旧备忘\n内容: 保留的正文"
        val source = File(tempDir, "memo_list.txt").apply { writeText(raw) }
        val migrator = LegacyMemoMigrator(context, helper, fixedClock())

        assertEquals(1, migrator.importText(source.readText()))
        assertEquals(0, migrator.importText(source.readText()))
        assertEquals(raw, source.readText())
        val row = readItems(helper.readableDatabase).single()
        assertEquals(raw, row["due_raw"])
        assertEquals("旧备忘", row["title"])
    }

    @Test
    fun migratesAllFieldsAndRenamesSource() {
        val firstRaw = memo(
            source = "QQ",
            sender = "张三",
            category = "日程",
            time = "2026-10-06 12:00:00",
            importance = "高",
            summary = "项目评审",
            keyInfo = "地点：主楼 302\n携带：身份证件",
            suggestion = "提前十五分钟出发\n先签到",
            content = "项目群通知\n带电脑和纸质材料"
        )
        val secondRaw = memo(
            source = "微信",
            sender = "李四",
            category = "备忘",
            time = "2026-10-06 13:04:05",
            importance = "低",
            summary = "保留购物清单",
            keyInfo = "牛奶：两盒\n鸡蛋：一盒",
            suggestion = "下班顺路购买\n核对保质期",
            content = "家庭群\n周六前买完"
        )
        val originalText = "$firstRaw\n\n$secondRaw\n\n"
        val source = File(tempDir, "memo_list.txt").apply { writeText(originalText) }

        val result = LegacyMemoMigrator(
            context = context,
            helper = helper,
            clock = fixedClock(),
            candidatePaths = { listOf(source) }
        ).migrateIfNeeded()

        assertEquals(2, result.count)
        val backup = File("${source.absolutePath}.bak")
        assertEquals(listOf(backup.absolutePath), result.backupPaths)
        assertFalse("Original path must be renamed, never deleted", source.exists())
        assertTrue("A .bak backup must remain", backup.isFile)
        assertEquals("Backup must be byte-for-byte identical", originalText, backup.readText())

        val rows = readItems(helper.readableDatabase)
        assertEquals(2, rows.size)
        assertMigratedItem(
            row = rows.single { it["title"] == "项目评审" },
            raw = firstRaw,
            type = "schedule",
            source = "QQ",
            sender = "张三",
            importance = "高",
            createdAt = isoFromLegacyLocalTime("2026-10-06 12:00:00"),
            keyInfo = "地点：主楼 302\n携带：身份证件",
            suggestion = "提前十五分钟出发\n先签到",
            content = "项目群通知\n带电脑和纸质材料"
        )
        assertMigratedItem(
            row = rows.single { it["title"] == "保留购物清单" },
            raw = secondRaw,
            type = "memo",
            source = "微信",
            sender = "李四",
            importance = "低",
            createdAt = isoFromLegacyLocalTime("2026-10-06 13:04:05"),
            keyInfo = "牛奶：两盒\n鸡蛋：一盒",
            suggestion = "下班顺路购买\n核对保质期",
            content = "家庭群\n周六前买完"
        )
        assertEquals(0, helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM event", null).use {
            it.moveToFirst()
            it.getInt(0)
        })
    }

    @Test
    fun rollbackDoesNotLeavePartialDatabase() {
        val source = File(tempDir, "memo_list.txt").apply {
            writeText(
                memo(
                    source = "QQ", sender = "测试", category = "日程", time = "2026-10-06 12:00:00",
                    importance = "中", summary = "第一条", keyInfo = "保留一", suggestion = "建议一",
                    content = "正文一"
                ) + "\n\n" + memo(
                    source = "微信", sender = "测试", category = "备忘", time = "2026-10-06 13:00:00",
                    importance = "中", summary = "故障记录", keyInfo = "保留二", suggestion = "建议二",
                    content = "正文二"
                ) + "\n\n"
            )
        }
        var failInsert = true
        val migrator = LegacyMemoMigrator(
            context = context,
            helper = helper,
            clock = fixedClock(),
            candidatePaths = { listOf(source) },
            beforeInsert = { values ->
                if (failInsert && values.getAsString("title") == "故障记录") {
                    throw SQLiteExceptionForTest()
                }
            }
        )

        try {
            migrator.migrateIfNeeded()
            fail("Injected second-record failure must be propagated")
        } catch (_: SQLiteExceptionForTest) {
            // Expected explicit failure.
        }

        assertTrue("Failed migration must preserve source bytes", source.isFile)
        assertFalse("Failed migration must not rename source", File("${source.path}.bak").exists())
        assertFalse("Failed migration must not leave a new database", databaseFile().exists())

        failInsert = false
        val retry = migrator.migrateIfNeeded()
        assertEquals(2, retry.count)
        assertEquals(2, readItems(helper.readableDatabase).size)
    }

    @Test
    fun existingBackupIsNotImportedTwice() {
        val raw = memo(
            source = "QQ", sender = "备份", category = "备忘", time = "2026-10-06 12:00:00",
            importance = "高", summary = "备份不重复导入", keyInfo = "备份信息", suggestion = "备份建议",
            content = "备份内容"
        )
        val backup = File(tempDir, "memo_list.txt.bak").apply { writeText(raw) }
        val migrator = LegacyMemoMigrator(
            context = context,
            helper = helper,
            clock = fixedClock(),
            candidatePaths = { listOf(File(tempDir, "memo_list.txt"), backup) }
        )

        assertEquals(LegacyMemoMigrator.MigrationResult(0, emptyList()), migrator.migrateIfNeeded())
        assertFalse(databaseFile().exists())
        assertEquals(raw, backup.readText())

        val source = File(tempDir, "memo_list.txt").apply { writeText(raw) }
        assertEquals(
            LegacyMemoMigrator.MigrationResult(0, listOf(backup.absolutePath)),
            migrator.migrateIfNeeded()
        )
        assertTrue("Identical source is retained rather than deleting user data", source.isFile)
        assertEquals(raw, source.readText())
        assertEquals(raw, backup.readText())
        assertEquals(0, readItems(helper.readableDatabase).size)
        assertEquals(
            LegacyMemoMigrator.MigrationResult(0, emptyList()),
            migrator.migrateIfNeeded()
        )
        assertEquals(0, readItems(helper.readableDatabase).size)
    }

    @Test
    fun laterSourceFailureLeavesNoCommittedItems() {
        val first = File(tempDir, "external.txt").apply {
            writeText(
                memo(
                    source = "QQ", sender = "第一条来源", category = "备忘", time = "2026-10-06 12:00:00",
                    importance = "高", summary = "第一来源已提交", keyInfo = "随后回滚", suggestion = "无丢失",
                    content = "不能留下第一条记录"
                )
            )
        }
        val second = File(tempDir, "private.txt").apply {
            writeText(
                memo(
                    source = "微信", sender = "第二条来源", category = "备忘", time = "2026-10-06 13:00:00",
                    importance = "高", summary = "第二来源失败", keyInfo = "整个库删除", suggestion = "保留原文件",
                    content = "故障必须回滚"
                )
            )
        }
        var failInsert = true
        val migrator = LegacyMemoMigrator(
            context = context,
            helper = helper,
            clock = fixedClock(),
            candidatePaths = { listOf(first, second) },
            beforeInsert = { values ->
                if (failInsert && values.getAsString("title") == "第二来源失败") {
                    throw SQLiteExceptionForTest()
                }
            }
        )

        try {
            migrator.migrateIfNeeded()
            fail("Second-source insert must fail")
        } catch (_: SQLiteExceptionForTest) {
            // Expected.
        }
        assertTrue(first.isFile)
        assertTrue(second.isFile)
        assertFalse(File("${first.path}.bak").exists())
        assertFalse(File("${second.path}.bak").exists())
        assertFalse("Retry cleanup removes only the newly-created DB", databaseFile().exists())

        failInsert = false
        assertEquals(2, migrator.migrateIfNeeded().count)
        assertEquals(2, countItems(helper.readableDatabase))
    }

    @Test
    fun emptyAndMissingInputsPreserveDataAndDoNotCreateDatabase() {
        val empty = File(tempDir, "empty.txt").apply { writeText("") }
        val missing = File(tempDir, "missing.txt")

        val result = LegacyMemoMigrator(
            context = context,
            helper = helper,
            clock = fixedClock(),
            candidatePaths = { listOf(empty, missing) }
        ).migrateIfNeeded()

        assertEquals(0, result.count)
        assertEquals(listOf("${empty.absolutePath}.bak"), result.backupPaths)
        assertFalse(empty.exists())
        assertEquals("", File("${empty.path}.bak").readText())
        assertFalse(missing.exists())
        assertEquals(0, readItems(helper.readableDatabase).size)
    }

    @Test
    fun sameContentInExternalAndPrivatePathsIsImportedOnce() {
        val raw = memo(
            source = "QQ", sender = "重复来源", category = "日程", time = "2026-10-06 12:00:00",
            importance = "高", summary = "跨路径去重", keyInfo = "只导入一次", suggestion = "检查重复",
            content = "同一份原始记录"
        )
        val externalDir = File(tempDir, "external").apply { check(mkdirs()) }
        val privateDir = File(tempDir, "private").apply { check(mkdirs()) }
        val external = File(externalDir, "memo_list.txt").apply { writeText(raw) }
        val private = File(privateDir, "memo_list.txt").apply { writeText(raw) }

        val result = LegacyMemoMigrator(
            context = context,
            helper = helper,
            clock = fixedClock(),
            candidatePaths = { listOf(external, private) }
        ).migrateIfNeeded()

        assertEquals("Identical external/private content must be imported once", 1, result.count)
        assertEquals(2, result.backupPaths.size)
        assertFalse(external.exists())
        assertFalse(private.exists())
        assertEquals(raw, File("${external.path}.bak").readText())
        assertEquals(raw, File("${private.path}.bak").readText())
        assertEquals(1, readItems(helper.readableDatabase).size)
    }

    @Test
    fun renameFailureKeepsCommittedDataAndPreventsRepeatedImport() {
        val raw = memo(
            source = "QQ", sender = "失败重试", category = "备忘", time = "2026-10-06 12:00:00",
            importance = "高", summary = "保留已提交数据", keyInfo = "原子改名失败", suggestion = "不可重复",
            content = "数据库已经提交"
        )
        val source = File(tempDir, "memo_list.txt").apply { writeText(raw) }
        var failRename = true
        val migrator = LegacyMemoMigrator(
            context = context,
            helper = helper,
            clock = fixedClock(),
            candidatePaths = { listOf(source) },
            rename = { from, to ->
                if (failRename) throw IOException("Injected atomic rename failure")
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
        )

        try {
            migrator.migrateIfNeeded()
            fail("Rename failure must be explicit")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("Injected atomic rename failure"))
        }
        assertTrue(source.isFile)
        assertEquals(raw, source.readText())
        assertTrue(databaseFile().isFile)
        assertEquals(1, readItems(helper.readableDatabase).size)

        failRename = false
        assertEquals(LegacyMemoMigrator.MigrationResult(0, emptyList()), migrator.migrateIfNeeded())
        assertTrue("Committed database must not be deleted on rename failure", databaseFile().isFile)
        assertTrue("Unrenamed source must remain recoverable", source.isFile)
        assertEquals(1, readItems(helper.readableDatabase).size)
    }

    @Test
    fun existingBackupIsNeverOverwritten() {
        val raw = memo(
            source = "QQ", sender = "旧备份", category = "备忘", time = "2026-10-06 12:00:00",
            importance = "高", summary = "保留既有备份", keyInfo = "禁止覆盖", suggestion = "源数据可恢复",
            content = "新旧内容都必须保留"
        )
        val source = File(tempDir, "memo_list.txt").apply { writeText(raw) }
        val backup = File(tempDir, "memo_list.txt.bak").apply { writeText("existing user backup") }
        val migrator = LegacyMemoMigrator(
            context = context,
            helper = helper,
            clock = fixedClock(),
            candidatePaths = { listOf(source) }
        )

        try {
            migrator.migrateIfNeeded()
            fail("An existing fixed .bak must never be overwritten")
        } catch (_: FileAlreadyExistsException) {
            // Expected before creating any database rows.
        }

        assertEquals("existing user backup", backup.readText())
        assertTrue("Source must remain if its fixed .bak already exists", source.isFile)
        assertEquals(raw, source.readText())
        assertFalse("Conflicting backup is rejected before DB creation", databaseFile().exists())
    }

    @Test
    fun concurrentInvocationsImportOnce() {
        val raw = memo(
            source = "QQ", sender = "并发", category = "日程", time = "2026-10-06 12:00:00",
            importance = "高", summary = "只导入一次", keyInfo = "互斥", suggestion = "并发启动",
            content = "两条线程同时调用"
        )
        val source = File(tempDir, "memo_list.txt").apply { writeText(raw) }
        val migrator = LegacyMemoMigrator(
            context = context,
            helper = helper,
            clock = fixedClock(),
            candidatePaths = { listOf(source) }
        )
        val executor = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val results = Collections.synchronizedList(mutableListOf<LegacyMemoMigrator.MigrationResult>())
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        try {
            repeat(2) {
                executor.execute {
                    ready.countDown()
                    start.await()
                    try {
                        results += migrator.migrateIfNeeded()
                    } catch (error: Throwable) {
                        failures += error
                    }
                }
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            executor.shutdown()
            assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }

        assertEquals(emptyList<Throwable>(), failures)
        assertEquals(1, results.sumOf { it.count })
        assertEquals(1, results.single { it.count == 1 }.backupPaths.size)
        assertEquals(1, readItems(helper.readableDatabase).size)
        assertEquals(raw, File("${source.path}.bak").readText())
    }

    @Test
    fun independentMigratorsConcurrentlyImportOnce() {
        val raw = memo(
            source = "QQ", sender = "独立实例", category = "日程", time = "2026-10-06 12:00:00",
            importance = "高", summary = "跨实例只导入一次", keyInfo = "共享锁", suggestion = "独立helper",
            content = "两个migrator同时调用"
        )
        val source = File(tempDir, "memo_list.txt").apply { writeText(raw) }
        // Two independently constructed migrators with their own helpers, racing on the same
        // source file and DB. The shared PROCESS_LOCK + file lock must let exactly one import.
        val firstHelper = ScheduleDbHelper(context)
        val secondHelper = ScheduleDbHelper(context)
        val first = LegacyMemoMigrator(
            context, firstHelper, fixedClock(), { listOf(source) }
        )
        val second = LegacyMemoMigrator(
            context, secondHelper, fixedClock(), { listOf(source) }
        )
        val executor = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val results = Collections.synchronizedList(mutableListOf<LegacyMemoMigrator.MigrationResult>())
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        try {
            listOf(first, second).forEach { migrator ->
                executor.execute {
                    ready.countDown()
                    start.await()
                    try {
                        results += migrator.migrateIfNeeded()
                    } catch (error: Throwable) {
                        failures += error
                    }
                }
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            executor.shutdown()
            assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
            firstHelper.close()
            secondHelper.close()
        }

        assertEquals(emptyList<Throwable>(), failures)
        assertEquals("Independent migrators must import the same source only once", 1, results.sumOf { it.count })
        assertEquals(
            "Second independent migrator must observe committed DB and return no work",
            LegacyMemoMigrator.MigrationResult(0, emptyList()),
            results.single { it.count == 0 }
        )
        assertEquals(1, countItems(helper.readableDatabase))
        assertEquals(raw, File("${source.path}.bak").readText())
    }

    private fun countItems(db: SQLiteDatabase): Int = db.rawQuery("SELECT COUNT(*) FROM item", null).use {
        it.moveToFirst()
        it.getInt(0)
    }

    private fun databaseFile(): File = context.getDatabasePath(ScheduleDbHelper.DATABASE_NAME)

    private class SQLiteExceptionForTest : IllegalStateException("Injected insert failure")

    private fun assertMigratedItem(
        row: Map<String, String?>,
        raw: String,
        type: String,
        source: String,
        sender: String,
        importance: String,
        createdAt: String,
        keyInfo: String,
        suggestion: String,
        content: String
    ) {
        assertNull(row["event_id"])
        assertEquals(type, row["type"])
        assertEquals(source, row["source_app"])
        assertEquals(sender, row["source_sender"])
        assertEquals(importance, row["importance"])
        assertEquals(createdAt, row["created_at"])
        assertEquals(iso(Instant.ofEpochMilli(NOW + TimeUnit.DAYS.toMillis(180))), row["due"])
        assertEquals("1", row["due_inferred"])
        assertEquals("0", row["ai_created"])
        assertEquals(raw, row["due_raw"])
        assertTrue(row["content"]!!.contains(content))
        assertTrue(row["content"]!!.contains(keyInfo))
        assertTrue(row["content"]!!.contains(suggestion))
        assertTrue(row["content"]!!.contains(raw))
        assertTrue(row["due"]!!.matches(ISO_PATTERN))
        assertTrue(row["created_at"]!!.matches(ISO_PATTERN))
        assertFalse(row["due"] == NOW.toString())
        assertFalse(row["created_at"]!!.contains("1791"))
    }

    private fun memo(
        source: String,
        sender: String,
        category: String,
        time: String,
        importance: String,
        summary: String,
        keyInfo: String,
        suggestion: String,
        content: String
    ): String = buildString {
        append("来源: ").append(source).append('\n')
        append("发送人: ").append(sender).append('\n')
        append("分类: ").append(category).append('\n')
        append("时间: ").append(time).append('\n')
        append("重要性: ").append(importance).append('\n')
        append("摘要: ").append(summary).append('\n')
        append("关键信息: ").append(keyInfo).append('\n')
        append("智能建议: ").append(suggestion).append('\n')
        append("内容: ").append(content)
    }

    private fun readItems(db: SQLiteDatabase): List<Map<String, String?>> =
        db.rawQuery(
            """SELECT event_id,type,title,due,due_inferred,due_raw,content,
               source_app,source_sender,importance,ai_created,created_at FROM item ORDER BY id""",
            null
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        (0 until cursor.columnCount).associate { index ->
                            cursor.getColumnName(index) to if (cursor.isNull(index)) {
                                null
                            } else {
                                cursor.getString(index)
                            }
                        }
                    )
                }
            }
        }

    private fun fixedClock(): Clock = object : Clock {
        override fun now(): Long = NOW
    }

    private fun iso(instant: Instant): String = ISO_FORMATTER.format(instant)

    private fun isoFromLegacyLocalTime(value: String): String = iso(
        LocalDateTime.parse(value, LEGACY_FORMATTER).atZone(ZoneId.systemDefault()).toInstant()
    )

    private companion object {
        const val NOW = 1_800_000_000_000L
        val ISO_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
                .withZone(ZoneId.of("UTC"))
        val LEGACY_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        val ISO_PATTERN = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z""")
    }
}
