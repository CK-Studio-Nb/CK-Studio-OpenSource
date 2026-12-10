package com.agentpad.workspace.data

import android.content.Context

/** 对话线程：把一条对话当"准文件夹"挂子对话，但不改变会话本身的任何存储格式。
 *  关系只存 parentId 与工作区互通标记，会话 JSON、Room 分片、消息全部沿用原样。
 */
object ChatThreads {
    private const val STORE = "agent_workspace_store"
    private const val PARENT = "chat_thread_parent_"
    private const val INTEROP = "chat_thread_interop_"

    private fun prefs(context: Context) = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    fun parentOf(context: Context, sessionId: String): String? =
        prefs(context).getString(PARENT + sessionId, null)
            ?.takeIf { it.isNotBlank() && it != sessionId }

    fun isInterop(context: Context, sessionId: String): Boolean =
        prefs(context).getBoolean(INTEROP + sessionId, false)

    /** 母对话 id → 直接子对话。母对话不在集合里的子对话不出现，由调用方提升为顶层。 */
    fun groupByParent(context: Context, sessions: List<ChatStore.Session>): Map<String, List<ChatStore.Session>> {
        val p = prefs(context)
        val known = sessions.mapTo(HashSet()) { it.id }
        val map = LinkedHashMap<String, MutableList<ChatStore.Session>>()
        for (item in sessions) {
            val parent = p.getString(PARENT + item.id, null)
                ?.takeIf { it.isNotBlank() && it != item.id && it in known } ?: continue
            map.getOrPut(parent) { mutableListOf() }.add(item)
        }
        return map
    }

    fun isRoot(context: Context, sessionId: String, sessions: List<ChatStore.Session>): Boolean {
        val parent = parentOf(context, sessionId) ?: return true
        return sessions.none { it.id == parent }
    }

    /** 根对话的全部后代，广度优先，父在前。 */
    fun descendants(context: Context, rootId: String, sessions: List<ChatStore.Session>): List<ChatStore.Session> {
        val groups = groupByParent(context, sessions)
        val out = ArrayList<ChatStore.Session>()
        val queue = ArrayDeque(listOf(rootId))
        val seen = HashSet<String>()
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            groups[id].orEmpty().forEach { child ->
                if (seen.add(child.id)) {
                    out.add(child)
                    queue.addLast(child.id)
                }
            }
        }
        return out
    }

    fun count(context: Context, sessionId: String, sessions: List<ChatStore.Session>): Int =
        descendants(context, sessionId, sessions).size

    /** 已知直接子对话表时，统计整棵子树节点数（含隔代），用于行内角标。 */
    fun subtreeCount(children: Map<String, List<ChatStore.Session>>, rootId: String, depth: Int = 0): Int {
        if (depth > 8) return 0
        val kids = children[rootId].orEmpty()
        return kids.size + kids.sumOf { subtreeCount(children, it.id, depth + 1) }
    }

    /** 在母对话下开子对话。互通 = 共用母对话的工作区目录，不互通 = 独立工作区。 */
    fun createChild(
        context: Context,
        parent: ChatStore.Session,
        title: String,
        mode: String,
        interop: Boolean,
    ): ChatStore.Session {
        val folder = ChatFolders.folderId(context, parent.id)
        val parentKey = ChatFolders.workspaceKey(context, parent.id)
        val child = ChatStore.createSession(
            context,
            title.trim().ifBlank { "新对话" },
            mode,
            if (interop) folder else null,
        )
        check(
            prefs(context).edit()
                .putString(PARENT + child.id, parent.id)
                .putBoolean(INTEROP + child.id, interop)
                .commit(),
        ) { "子对话归属保存失败" }
        if (interop) ChatFolders.bindWorkspace(context, child.id, parentKey, folder)
        return child
    }

    /** 母对话被删除：子对话提升为顶层，不跟着消失。 */
    fun detachAll(context: Context, parentId: String) {
        val p = prefs(context)
        val editor = p.edit()
        p.all.forEach { (key, value) -> if (key.startsWith(PARENT) && value == parentId) editor.remove(key) }
        check(editor.commit()) { "子对话归属保存失败" }
    }

    fun forget(context: Context, sessionId: String) {
        prefs(context).edit().remove(PARENT + sessionId).remove(INTEROP + sessionId).apply()
    }

    /** 母对话移入文件夹：整棵子对话树一起移，工作区随之互通。 */
    fun moveSubtree(context: Context, rootId: String, sessions: List<ChatStore.Session>, folderId: String?) {
        ChatFolders.move(context, rootId, folderId)
        descendants(context, rootId, sessions).forEach { child ->
            runCatching { ChatFolders.move(context, child.id, folderId) }
            prefs(context).edit().putBoolean(INTEROP + child.id, folderId != null).apply()
        }
    }
}
