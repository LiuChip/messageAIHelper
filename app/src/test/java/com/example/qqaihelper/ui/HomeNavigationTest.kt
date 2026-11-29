package com.example.qqaihelper.ui

import android.app.Activity
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ActivityScenario
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.R
import com.google.android.material.bottomnavigation.BottomNavigationView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 任务 8：四栏 XML 导航壳与 DayNight（Robolectric）。
 *
 * 行为契约（DESIGN.md:80-210）：
 * - HomeActivity 是纯导航壳：BottomNavigationView 恰好四项 schedule/input/tools/settings；
 * - 点击切换 fragmentContainer 内的 Fragment（按 tag，不叠加重复）；
 * - 默认选中 schedule；重建（配置变更）后保留选中项；
 * - 主题 values 与 values-night 均以 Theme.Material3.DayNight.NoActionBar 为 parent：
 *   日间解析浅色 Material3 调色板、夜间解析深色调色板（colorPrimary 必须不同）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeNavigationTest {

    private fun launchHome(): ActivityScenario<HomeActivity> =
        ActivityScenario.launch(HomeActivity::class.java)

    private fun bottomNavOf(activity: Activity): BottomNavigationView =
        activity.findViewById(R.id.bottomNav)

    private fun fragmentActivityOf(activity: Activity): FragmentActivity =
        activity as FragmentActivity

    private fun currentFragment(activity: Activity): Fragment? =
        fragmentActivityOf(activity).supportFragmentManager.findFragmentById(R.id.fragmentContainer)

    private fun themePrimaryOf(activity: Activity): Int {
        val typedArray = activity.theme.obtainStyledAttributes(intArrayOf(com.google.android.material.R.attr.colorPrimary))
        try {
            return typedArray.getColor(0, 0)
        } finally {
            typedArray.recycle()
        }
    }

    @Test
    fun bottomNavHasExactlyFourTabsInDeclaredOrder() {
        launchHome().use { scenario ->
            scenario.onActivity { activity ->
                val menu = bottomNavOf(activity).menu
                assertEquals(4, menu.size())
                assertEquals(R.id.schedule, menu.getItem(0).itemId)
                assertEquals(R.id.input, menu.getItem(1).itemId)
                assertEquals(R.id.tools, menu.getItem(2).itemId)
                assertEquals(R.id.settings, menu.getItem(3).itemId)
            }
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh")
    fun tabsUseChineseDefaultLabels() {
        launchHome().use { scenario ->
            scenario.onActivity { activity ->
                val menu = bottomNavOf(activity).menu
                assertEquals("日程", menu.getItem(0).title.toString())
                assertEquals("录入", menu.getItem(1).title.toString())
                assertEquals("工具", menu.getItem(2).title.toString())
                assertEquals("设置", menu.getItem(3).title.toString())
            }
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "en")
    fun tabsUseEnglishLabels() {
        launchHome().use { scenario ->
            scenario.onActivity { activity ->
                val menu = bottomNavOf(activity).menu
                assertEquals("Schedule", menu.getItem(0).title.toString())
                assertEquals("Input", menu.getItem(1).title.toString())
                assertEquals("Tools", menu.getItem(2).title.toString())
                assertEquals("Settings", menu.getItem(3).title.toString())
            }
        }
    }

    @Test
    fun launchSelectsScheduleTabAndFragmentByDefault() {
        launchHome().use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(R.id.schedule, bottomNavOf(activity).selectedItemId)
                fragmentActivityOf(activity).supportFragmentManager.executePendingTransactions()
                val fragment = currentFragment(activity)
                assertTrue(
                    "expected ScheduleFragment but was $fragment",
                    fragment is ScheduleFragment
                )
                assertEquals(1, fragmentActivityOf(activity).supportFragmentManager.fragments.size)
            }
        }
    }

    @Test
    fun tappingEachTabSwapsFragmentByTagWithoutStacking() {
        launchHome().use { scenario ->
            scenario.onActivity { activity ->
                val nav = bottomNavOf(activity)
                fragmentActivityOf(activity).supportFragmentManager.executePendingTransactions()
                assertTrue(currentFragment(activity) is ScheduleFragment)

                val expected: List<Pair<Int, Class<out Fragment>>> = listOf(
                    R.id.input to InputFragment::class.java,
                    R.id.tools to ToolsFragment::class.java,
                    R.id.settings to SettingsFragment::class.java,
                    R.id.schedule to ScheduleFragment::class.java
                )
                for ((tabId, fragmentClass) in expected) {
                    nav.selectedItemId = tabId
                    fragmentActivityOf(activity).supportFragmentManager.executePendingTransactions()
                    val fragment = currentFragment(activity)
                    assertTrue(
                        "tab $tabId: expected ${fragmentClass.simpleName} but was $fragment",
                        fragmentClass.isInstance(fragment)
                    )
                    // 按 tag 挂载：当前 fragment 必须能通过其 tag 找回，且容器内只有一个。
                    assertEquals(
                        fragment,
                        fragmentActivityOf(activity).supportFragmentManager.findFragmentByTag(fragmentClass.name)
                    )
                    assertEquals(1, fragmentActivityOf(activity).supportFragmentManager.fragments.size)
                }
                assertEquals(0, fragmentActivityOf(activity).supportFragmentManager.backStackEntryCount)
            }
        }
    }

    @Test
    fun recreateRetainsSelectedTabAndFragment() {
        launchHome().use { scenario ->
            scenario.onActivity { activity ->
                bottomNavOf(activity).selectedItemId = R.id.tools
                fragmentActivityOf(activity).supportFragmentManager.executePendingTransactions()
                assertTrue(currentFragment(activity) is ToolsFragment)
            }

            scenario.recreate()

            scenario.onActivity { activity ->
                assertEquals(R.id.tools, bottomNavOf(activity).selectedItemId)
                fragmentActivityOf(activity).supportFragmentManager.executePendingTransactions()
                val fragment = currentFragment(activity)
                assertTrue(
                    "after recreate expected ToolsFragment but was $fragment",
                    fragment is ToolsFragment
                )
                assertEquals(1, fragmentActivityOf(activity).supportFragmentManager.fragments.size)
            }
        }
    }

    @Test
    fun dayNightThemeResolvesDistinctPalettes() {
        var dayPrimary = 0
        launchHome().use { scenario ->
            scenario.onActivity { activity ->
                dayPrimary = themePrimaryOf(activity)
            }
        }

        RuntimeEnvironment.setQualifiers("+night")
        launchHome().use { scenario ->
            scenario.onActivity { activity ->
                val nightPrimary = themePrimaryOf(activity)
                assertNotEquals(
                    "values 与 values-night 主题必须分别解析浅/深 Material3 调色板 " +
                        "(day=$dayPrimary, night=$nightPrimary)",
                    dayPrimary,
                    nightPrimary
                )
            }
        }
    }
}
