package app.lawnchair.folderhome

import org.json.JSONArray
import org.json.JSONObject

/** One app as named in a layout text document. */
data class LayoutAppRef(
    val label: String,
    val component: String?,
    val packageName: String?,
    val userSerial: Long,
    val category: String? = null,
)

/** One folder as named in a layout text document. */
data class LayoutFolder(
    val name: String,
    val color: String?,
    val apps: List<LayoutAppRef>,
)

/**
 * A whole folder-home layout as plain text (unit 16), so it can be handed
 * to an AI or a person, edited, and handed back. The Android category tag
 * is carried on unassigned apps as a hint only; placement decisions are
 * meant to come from the app names and the owner's habits, which the tag
 * cannot express.
 */
data class LayoutDocument(
    val dock: List<LayoutAppRef>,
    val folders: List<LayoutFolder>,
    val unassigned: List<LayoutAppRef> = emptyList(),
)

/** Serializes and parses [LayoutDocument] as indented JSON. */
object LayoutText {
    const val VERSION = 1

    fun toJson(document: LayoutDocument): String {
        val root = JSONObject()
        root.put("version", VERSION)
        root.put("dock", JSONArray().apply { document.dock.forEach { put(appJson(it)) } })
        root.put(
            "folders",
            JSONArray().apply {
                document.folders.forEach { folder ->
                    put(
                        JSONObject().apply {
                            put("name", folder.name)
                            folder.color?.let { put("color", it) }
                            put(
                                "apps",
                                JSONArray().apply { folder.apps.forEach { put(appJson(it)) } },
                            )
                        },
                    )
                }
            },
        )
        root.put(
            "unassigned",
            JSONArray().apply { document.unassigned.forEach { put(appJson(it)) } },
        )
        return root.toString(JSON_INDENT)
    }

    private fun appJson(app: LayoutAppRef): JSONObject =
        JSONObject().apply {
            put("label", app.label)
            app.component?.let { put("component", it) }
            app.packageName?.let { put("package", it) }
            put("user", app.userSerial)
            app.category?.let { put("category", it) }
        }

    /**
     * Parses layout text. Throws [IllegalArgumentException] with a short
     * reason when the text is not a usable layout. The unassigned list is
     * informational on the way out and ignored on the way in, so moving
     * an app out of it into a folder never counts as a duplicate.
     */
    fun parse(text: String): LayoutDocument {
        val root =
            try {
                JSONObject(text.trim())
            } catch (error: Exception) {
                throw IllegalArgumentException("not JSON: ${error.message}")
            }
        val version = root.optInt("version", -1)
        if (version != VERSION) {
            throw IllegalArgumentException("unsupported version: $version")
        }
        val foldersJson =
            root.optJSONArray("folders")
                ?: throw IllegalArgumentException("missing folders")
        val folders = ArrayList<LayoutFolder>()
        val seenNames = HashSet<String>()
        for (index in 0 until foldersJson.length()) {
            val folderJson =
                foldersJson.optJSONObject(index)
                    ?: throw IllegalArgumentException("folder ${index + 1} is not an object")
            val name = folderJson.optString("name").trim()
            if (name.isEmpty()) {
                throw IllegalArgumentException("folder ${index + 1} has no name")
            }
            if (!seenNames.add(name)) {
                throw IllegalArgumentException("duplicate folder name: $name")
            }
            folders.add(
                LayoutFolder(
                    name = name,
                    color = folderJson.optString("color").trim().ifEmpty { null },
                    apps = parseApps(folderJson.optJSONArray("apps")),
                ),
            )
        }
        return LayoutDocument(
            dock = parseApps(root.optJSONArray("dock")),
            folders = folders,
        )
    }

    private fun parseApps(appsJson: JSONArray?): List<LayoutAppRef> {
        if (appsJson == null) return emptyList()
        val apps = ArrayList<LayoutAppRef>()
        for (index in 0 until appsJson.length()) {
            when (val entry = appsJson.opt(index)) {
                is JSONObject -> {
                    apps.add(
                        LayoutAppRef(
                            label = entry.optString("label").trim(),
                            component = entry.optString("component").trim().ifEmpty { null },
                            packageName = entry.optString("package").trim().ifEmpty { null },
                            userSerial = entry.optLong("user", NO_USER_SERIAL),
                        ),
                    )
                }

                // A bare string is read as a package name, so a hand-edited
                // layout can stay terse.
                is String -> {
                    apps.add(
                        LayoutAppRef(
                            label = entry.trim(),
                            component = null,
                            packageName = entry.trim(),
                            userSerial = NO_USER_SERIAL,
                        ),
                    )
                }

                else -> {
                    throw IllegalArgumentException("app ${index + 1} is not an object")
                }
            }
        }
        return apps
    }

    const val NO_USER_SERIAL = -1L
    private const val JSON_INDENT = 2
}
