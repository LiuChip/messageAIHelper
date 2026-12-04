package com.example.qqaihelper.ui

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.widget.EditText
import android.widget.Switch
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.example.qqaihelper.MainActivity
import com.example.qqaihelper.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPackageManager

/**
 * 任务 15：应用选择器 UI（修四个 bug）。
 *
 * 行为契约（DESIGN.md 批 1 ⑤ 与 P0 修复）：
 * 1. 同名应用（如 QQ/QQ HD）必须两行显示：label + package，不可只显示应用名。
 * 2. 搜索 EditText + TextWatcher：按 label 或 package 实时过滤。
 * 3. 勾选状态在过滤后不丢（已勾选的包保留，即使被过滤隐藏）。
 * 4. 默认隐藏系统应用（FLAG_SYSTEM），但提供"显示系统应用"开关。
 * 5. 移除旧的 FLAG_SYSTEM==0 硬过滤，厂商预装（小米/华为）应用必须可见（通过开关）。
 * 6. 仅排除本应用自身（com.example.qqaihelper）。
 * 7. 过滤规则候选也显示 label + package 两行。
 * 8. 保存为去重排序的逗号分隔包名。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppPickerDialogTest {

    private lateinit var context: Application
    private lateinit var shadowPm: ShadowPackageManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowPm = shadowOf(context.packageManager)
    }

    private fun installApp(
        packageName: String,
        label: String,
        isSystem: Boolean = false
    ) {
        val appInfo = ApplicationInfo().apply {
            this.packageName = packageName
            this.sourceDir = "/data/app/$packageName/base.apk"
            this.flags = if (isSystem) ApplicationInfo.FLAG_SYSTEM else 0
            // Robolectric 假包没有资源表，labelRes 解析不出来；
            // ApplicationInfo.loadLabel 对 nonLocalizedLabel 有第一优先级，
            // 这是 Robolectric 与真机行为一致的官方注入路径。
            this.nonLocalizedLabel = label
        }
        val pkgInfo = android.content.pm.PackageInfo().apply {
            this.packageName = packageName
            this.applicationInfo = appInfo
        }
        shadowPm.installPackage(pkgInfo)
    }

    private fun launchMainActivity(): ActivityScenario<MainActivity> {
        return ActivityScenario.launch(MainActivity::class.java)
    }

    // ============== 测试 1：同名应用两行显示 ==============

    @Test
    fun sameNameAppsShowLabelAndPackageOnTwoRows() {
        // 安装同名 QQ / QQ HD（同 label 不同 package）
        installApp("com.tencent.mobileqq", "QQ")
        installApp("com.tencent.mobileqq.hd", "QQ")

        val dialog = AppPickerDialog(context)
        dialog.show()

        val recyclerView = dialog.findViewById<RecyclerView>(R.id.rvAppList)
        assertNotNull("RecyclerView 必须存在", recyclerView)
        val adapter = recyclerView!!.adapter as AppPickerAdapter

        // 找到 QQ 应用的两个条目
        val qqItems = adapter.currentItems().filter { it.packageName.startsWith("com.tencent.mobileqq") }
        assertEquals("QQ 与 QQ HD 必须都显示", 2, qqItems.size)

        // 每个条目必须同时有 label 和 package 字段（用于两行显示）
        for (item in qqItems) {
            assertEquals("QQ", item.label)
            assertTrue("packageName 必须非空", item.packageName.isNotEmpty())
        }
        // 两个条目的 packageName 必须不同（区分同名应用）
        assertNotEquals(qqItems[0].packageName, qqItems[1].packageName)

        dialog.dismiss()
    }

    // ============== 测试 2：搜索按 label 或 package 过滤 ==============

    @Test
    fun searchFiltersByLabelOrPackage() {
        installApp("com.tencent.mm", "微信")
        installApp("com.tencent.mobileqq", "QQ")
        installApp("com.alibaba.android.rimet", "钉钉")

        val dialog = AppPickerDialog(context)
        dialog.show()

        val etSearch = dialog.findViewById<EditText>(R.id.etSearch)
        val recyclerView = dialog.findViewById<RecyclerView>(R.id.rvAppList)
        assertNotNull(etSearch)
        assertNotNull(recyclerView)
        val adapter = recyclerView!!.adapter as AppPickerAdapter

        val initialCount = adapter.currentItems().size
        assertTrue("初始应至少有 3 个应用", initialCount >= 3)

        // 按 label 搜索
        etSearch!!.setText("微信")
        val afterLabelSearch = adapter.currentItems()
        assertEquals("按 label 搜索应只返回微信", 1, afterLabelSearch.size)
        assertEquals("com.tencent.mm", afterLabelSearch[0].packageName)

        // 按 package 搜索
        etSearch.setText("tencent")
        val afterPackageSearch = adapter.currentItems()
        assertEquals("按 package 搜索 tencent 应返回微信和 QQ", 2, afterPackageSearch.size)

        // 清空恢复
        etSearch.setText("")
        assertEquals("清空后恢复所有", initialCount, adapter.currentItems().size)

        dialog.dismiss()
    }

    // ============== 测试 3：勾选状态过滤后不丢 ==============

    @Test
    fun checkedStateSurvivesFilterChanges() {
        installApp("com.tencent.mm", "微信")
        installApp("com.tencent.mobileqq", "QQ")
        installApp("com.alibaba.android.rimet", "钉钉")

        val dialog = AppPickerDialog(context)
        dialog.show()

        val recyclerView = dialog.findViewById<RecyclerView>(R.id.rvAppList)
        val adapter = recyclerView!!.adapter as AppPickerAdapter

        // 勾选微信
        adapter.setChecked("com.tencent.mm", true)
        assertTrue("微信已勾选", adapter.isChecked("com.tencent.mm"))

        // 过滤：搜索 QQ
        val etSearch = dialog.findViewById<EditText>(R.id.etSearch)
        etSearch!!.setText("QQ")
        // 此时微信不可见但仍应保持勾选
        assertTrue("过滤后微信勾选状态保留", adapter.isChecked("com.tencent.mm"))

        // 清空过滤
        etSearch.setText("")
        assertTrue("清空后微信仍勾选", adapter.isChecked("com.tencent.mm"))

        // 保存的 selectedPackages 应包含微信
        val saved = adapter.getSelectedPackages()
        assertTrue("保存应包含微信", saved.contains("com.tencent.mm"))

        dialog.dismiss()
    }

    // ============== 测试 4：默认隐藏系统应用 ==============

    @Test
    fun systemAppsHiddenByDefault() {
        installApp("com.tencent.mm", "微信", isSystem = false)
        installApp("com.android.mms", "短信", isSystem = true)
        installApp("com.miui.securitycenter", "安全中心", isSystem = true)

        val dialog = AppPickerDialog(context)
        dialog.show()

        val recyclerView = dialog.findViewById<RecyclerView>(R.id.rvAppList)
        val adapter = recyclerView!!.adapter as AppPickerAdapter

        val items = adapter.currentItems()
        assertTrue("应包含普通应用微信", items.any { it.packageName == "com.tencent.mm" })
        assertFalse("默认应隐藏系统应用短信", items.any { it.packageName == "com.android.mms" })
        assertFalse("默认应隐藏厂商预装安全中心", items.any { it.packageName == "com.miui.securitycenter" })

        dialog.dismiss()
    }

    // ============== 测试 5：开关后显示系统应用 ==============

    @Test
    fun togglingSwitchShowsSystemApps() {
        installApp("com.tencent.mm", "微信", isSystem = false)
        installApp("com.android.mms", "短信", isSystem = true)
        installApp("com.miui.securitycenter", "安全中心", isSystem = true)

        val dialog = AppPickerDialog(context)
        dialog.show()

        val recyclerView = dialog.findViewById<RecyclerView>(R.id.rvAppList)
        val adapter = recyclerView!!.adapter as AppPickerAdapter
        val switchSystem = dialog.findViewById<Switch>(R.id.switchShowSystem)
        assertNotNull("显示系统应用开关必须存在", switchSystem)
        assertFalse("默认关闭", switchSystem!!.isChecked)

        // 打开开关
        switchSystem.isChecked = true

        val items = adapter.currentItems()
        assertTrue("开关后应显示普通应用", items.any { it.packageName == "com.tencent.mm" })
        assertTrue("开关后应显示系统应用短信", items.any { it.packageName == "com.android.mms" })
        assertTrue("开关后应显示厂商预装安全中心（小米/华为等）",
            items.any { it.packageName == "com.miui.securitycenter" })

        dialog.dismiss()
    }

    // ============== 测试 6：过滤规则候选也显示包名 ==============

    @Test
    fun filterRuleCandidatesShowPackageName() {
        // 预置 monitored_packages
        val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        prefs.edit().putString("monitored_packages",
            "com.tencent.mobileqq,com.tencent.mm").apply()

        installApp("com.tencent.mm", "微信")
        installApp("com.tencent.mobileqq", "QQ")

        // 使用 AppPickerDialog 的 filter-rule 模式
        val dialog = AppPickerDialog(context, mode = AppPickerDialog.Mode.FILTER_RULE_CANDIDATES)
        dialog.show()

        val recyclerView = dialog.findViewById<RecyclerView>(R.id.rvAppList)
        val adapter = recyclerView!!.adapter as AppPickerAdapter

        // 应只显示 monitored 的两个应用
        val items = adapter.currentItems()
        assertEquals("过滤规则候选应只显示已监听应用", 2, items.size)

        // 每项必须 label + package 都非空（两行显示）
        for (item in items) {
            assertTrue("label 必须非空", item.label.isNotEmpty())
            assertTrue("package 必须非空", item.packageName.isNotEmpty())
        }
        val labels = items.map { it.label }.toSet()
        val packages = items.map { it.packageName }.toSet()
        assertEquals(setOf("微信", "QQ"), labels)
        assertEquals(setOf("com.tencent.mm", "com.tencent.mobileqq"), packages)

        dialog.dismiss()
    }

    // ============== 测试 7：排除本应用自身 ==============

    @Test
    fun excludesSelfPackage() {
        installApp("com.example.qqaihelper", "messageAIHelper")
        installApp("com.tencent.mm", "微信")

        val dialog = AppPickerDialog(context)
        dialog.show()

        val recyclerView = dialog.findViewById<RecyclerView>(R.id.rvAppList)
        val adapter = recyclerView!!.adapter as AppPickerAdapter

        val items = adapter.currentItems()
        assertFalse("必须排除本应用自身", items.any { it.packageName == "com.example.qqaihelper" })
        assertTrue("应保留其他应用", items.any { it.packageName == "com.tencent.mm" })

        dialog.dismiss()
    }

    // ============== 测试 8：保存为去重排序的逗号分隔 ==============

    @Test
    fun saveProducesSortedDeduplicatedPackages() {
        installApp("com.tencent.mm", "微信")
        installApp("com.tencent.mobileqq", "QQ")
        installApp("com.alibaba.android.rimet", "钉钉")

        val dialog = AppPickerDialog(context)
        dialog.show()

        val recyclerView = dialog.findViewById<RecyclerView>(R.id.rvAppList)
        val adapter = recyclerView!!.adapter as AppPickerAdapter

        // 乱序勾选 + 重复勾选
        adapter.setChecked("com.tencent.mm", true)
        adapter.setChecked("com.alibaba.android.rimet", true)
        adapter.setChecked("com.tencent.mm", true) // 重复
        adapter.setChecked("com.tencent.mobileqq", true)

        dialog.save()

        val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val saved = prefs.getString("monitored_packages", "") ?: ""
        val parts = saved.split(",").filter { it.isNotEmpty() }
        assertEquals("去重后 3 个", 3, parts.size)
        assertEquals("排序", listOf(
            "com.alibaba.android.rimet",
            "com.tencent.mm",
            "com.tencent.mobileqq"
        ), parts)

        dialog.dismiss()
    }

}
