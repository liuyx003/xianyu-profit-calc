package com.liu.momohelper

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * 把无障碍节点树序列化成 JSON，供 Muse 在服务器上看清陌陌真实界面结构。
 * 剪枝：没有文本、没有描述、没有 resource-id、又不可点、不可编辑的叶子节点直接丢掉，
 * 否则一棵树轻松几千节点，传不动。
 */
object NodeDumper {
    private const val MAX_DEPTH = 25
    private const val MAX_NODES = 1500

    fun dump(root: AccessibilityNodeInfo?, screenWidth: Int, screenHeight: Int): JSONObject {
        val out = JSONObject()
        out.put("package", root?.packageName?.toString() ?: "")
        out.put("screen", JSONObject().put("w", screenWidth).put("h", screenHeight))
        var count = 0
        val nodes = JSONArray()
        fun walk(node: AccessibilityNodeInfo?, depth: Int): JSONObject? {
            if (node == null || depth > MAX_DEPTH || count >= MAX_NODES) return null
            count++
            val obj = JSONObject()
            obj.put("class", node.className?.toString() ?: "")
            node.text?.let { if (it.isNotEmpty()) obj.put("text", it.toString()) }
            node.contentDescription?.let { if (it.isNotEmpty()) obj.put("desc", it.toString()) }
            try {
                node.viewIdResourceName?.let { obj.put("view_id", it) }
            } catch (e: Exception) {
            }
            val r = Rect()
            node.getBoundsInScreen(r)
            obj.put("bounds", JSONArray(listOf(r.left, r.top, r.right, r.bottom)))
            obj.put("clickable", node.isClickable)
            obj.put("editable", node.isEditable)
            obj.put("enabled", node.isEnabled)
            if (node.isScrollable) obj.put("scrollable", true)
            val kids = JSONArray()
            for (i in 0 until node.childCount) {
                val c = walk(node.getChild(i), depth + 1)
                if (c != null) kids.put(c)
            }
            if (kids.length() > 0) obj.put("children", kids)
            // 剪枝：叶子节点且无任何有用信息
            if (kids.length() == 0 && !obj.has("text") && !obj.has("desc") &&
                !obj.has("view_id") && !node.isClickable && !node.isEditable
            ) {
                return null
            }
            return obj
        }
        val tree = walk(root, 0)
        if (tree != null) nodes.put(tree)
        out.put("nodes", nodes)
        out.put("node_count", count)
        return out
    }
}
