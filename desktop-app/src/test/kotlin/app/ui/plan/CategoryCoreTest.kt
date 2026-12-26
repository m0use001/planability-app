package app.ui.plan

import app.ui.common.DesktopLabelStore
import io.github.m0use001.planability.desktop.core.store.JsonStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 第二十四批门：分类管理纯函数——标签 CSV 替换/移除（手机 replaceLabelIn/deleteLabelEverywhere
 * 同语义）+ 全库改名/删除扫描 + 地点分类过滤。写入面用临时 JsonStore 真跑（不 mock）。
 */
class CategoryCoreTest {

    private fun withStore(block: (JsonStore) -> Unit) {
        val work = Files.createTempDirectory("category-core").toFile()
        try {
            block(JsonStore(work))
        } finally {
            work.deleteRecursively()
        }
    }

    private fun seedLabels(store: JsonStore) {
        store.upsert("todos", org.json.JSONObject().put("id", "t1").put("title", "a").put("labels", "重要,校园"))
        store.upsert("todos", org.json.JSONObject().put("id", "t2").put("title", "b").put("labels", "重要"))
        store.upsert("schedules", org.json.JSONObject().put("id", "s1").put("title", "c").put("startIso", "2026-12-21T09:00:00").put("labels", "校园"))
        store.upsert("notebooks", org.json.JSONObject().put("id", "n1").put("name", "n").put("labels", "阅读"))
        // 无 labels 的记录不许被碰出假字段
        store.upsert("todos", org.json.JSONObject().put("id", "t3").put("title", "d"))
    }

    @Test
    fun `replace - swaps one token keeps others and dedups`() {
        assertEquals("紧急,校园", DesktopLabelStore.replace("重要,校园", "重要", "紧急"))
        // new 空 = 无意义替换，原样返回（移除走 remove，不混语义）
        assertEquals("重要,校园", DesktopLabelStore.replace("重要,校园", "重要", ""))
        assertEquals("重要,校园", DesktopLabelStore.replace("重要,校园", "缺席", "x")) // 不在=原样
        assertEquals("重要,重要", DesktopLabelStore.replace("重要,重要", "重要", "重要")) // old==new=原样
    }

    @Test
    fun `remove - drops exactly one token`() {
        assertEquals("校园", DesktopLabelStore.remove("重要,校园", "重要"))
        assertEquals("", DesktopLabelStore.remove("重要", "重要"))
        assertEquals("重要,校园", DesktopLabelStore.remove("重要,校园", "缺席"))
    }

    @Test
    fun `renameLabelEverywhere - rewrites csv across three sources only`() {
        withStore { store ->
            seedLabels(store)
            val n = CategoryCore.renameLabelEverywhere(store, "重要", "紧急")
            assertEquals(2, n, "t1/t2 各改一次；s1/n1 无该标签不改")
            assertEquals("紧急,校园", store.live("todos").first { it.optString("id") == "t1" }.optString("labels"))
            assertEquals("紧急", store.live("todos").first { it.optString("id") == "t2" }.optString("labels"))
            assertEquals("校园", store.live("schedules").first { it.optString("id") == "s1" }.optString("labels"))
            assertEquals("阅读", store.live("notebooks").first { it.optString("id") == "n1" }.optString("labels"))
            assertFalse(
                store.live("todos").first { it.optString("id") == "t3" }.has("labels"),
                "原本没有 labels 的记录不许被写出空字段",
            )
        }
    }

    @Test
    fun `deleteLabelEverywhere - strips token everywhere`() {
        withStore { store ->
            seedLabels(store)
            val n = CategoryCore.deleteLabelEverywhere(store, "校园")
            assertEquals(2, n, "t1/s1 各摘一次")
            assertEquals("重要", store.live("todos").first { it.optString("id") == "t1" }.optString("labels"))
            assertEquals("", store.live("schedules").first { it.optString("id") == "s1" }.optString("labels"))
            // 未涉及的记录原样
            assertEquals("重要", store.live("todos").first { it.optString("id") == "t2" }.optString("labels"))
        }
    }

    @Test
    fun `places - only kind 1`() {
        withStore { store ->
            store.upsert("categories", org.json.JSONObject().put("id", "c1").put("name", "图书馆").put("kind", 1).put("lat", 22.0).put("lng", 113.0))
            store.upsert("categories", org.json.JSONObject().put("id", "c2").put("name", "旧标签").put("kind", 0))
            store.upsert("categories", org.json.JSONObject().put("id", "c3").put("name", "文件夹").put("kind", 2))
            val places = CategoryCore.places(store)
            assertEquals(1, places.size)
            assertEquals("图书馆", places[0].optString("name"))
        }
    }
}
