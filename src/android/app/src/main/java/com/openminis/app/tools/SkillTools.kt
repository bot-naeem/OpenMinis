package com.openminis.app.tools

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.data.repository.SkillRepository
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * The `skill` tool: read and write the reusable-procedure store.
 *
 * Why a dedicated tool instead of `write`: the skills live at
 * `/var/minis/skills/<id>/SKILL.md`, but every write has to also land in the
 * skills table (name, description, updated_at) and keep the on-disk copy in
 * sync — a bare `write` would desync the two, so the skill list and the prompt
 * fragment would advertise stale metadata. [SkillRepository] already owns that
 * invariant; this tool is a thin, validated front door to it.
 *
 * Read-before-write is enforced per session: `patch` refuses until the SAME
 * session has called `view` for that skill. Model memory of a SKILL.md from an
 * earlier turn is not evidence of what it says now — the file may have been
 * edited by `bash` or by the user in Settings — and a blind append is how a
 * skill grows two contradictory rules (the failure Hermes guards against with
 * the same rule).
 *
 * Size caps are HARD, not advisory: [SkillRepository.skillPromptFragment]
 * injects the name + description of every enabled skill into the system prompt
 * on every request, and `view` can return the whole body. On a phone that is
 * context budget, so a 60-character description and a 24k-character body are
 * the ceiling (the same numbers Hermes' advisory linter uses).
 */
object SkillTools {

    const val MAX_DESCRIPTION = 60
    const val MAX_BODY = 24_000
    const val MAX_LIST = 40
    private const val MAX_VIEW_BODY = 20_000

    /** sessionId → skill ids this session has already read. */
    private val viewed = ConcurrentHashMap<String, MutableSet<String>>()

    data class Result(
        val output: String,
        val success: Boolean,
        val toolTitle: String = "",
    )

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = ToolNames.SKILL,
        description = "Read and write reusable procedures (skills) that persist across sessions. " +
            "`action=list` shows the skills installed for this session (id, name, description); " +
            "`action=view` returns one SKILL.md in full and is REQUIRED before any patch; " +
            "`action=create` adds a new skill; `action=patch` edits an existing one. " +
            "A skill's description is what future turns see, so it must state WHEN to use the " +
            "procedure, not what it contains. Save only procedures that will repeat; never " +
            "secrets, dates, PR numbers, or narration of a one-off task.",
        parameters = mapOf(
            "tool_title" to AgentToolParam(
                "string",
                "A concise 5-10 word summary of what this tool call does, shown to the user. " +
                    "Use the same language as the user.",
            ),
            "action" to AgentToolParam(
                "string",
                "list: enumerate skills. view: read one SKILL.md (required before patch). " +
                    "create: add a new skill. patch: edit an existing skill.",
                enumValues = listOf("list", "view", "create", "patch"),
            ),
            "skill" to AgentToolParam(
                "string",
                "The skill id or name. Required for view and patch.",
            ),
            "name" to AgentToolParam(
                "string",
                "create only: the skill name, e.g. 'weekly-report'. The id is derived from it.",
            ),
            "description" to AgentToolParam(
                "string",
                "Short 60-character max description stating when to use this skill. " +
                    "Also accepted on patch to update it.",
            ),
            "body" to AgentToolParam(
                "string",
                "Markdown body of the skill (steps, pitfalls, verification). " +
                    "create: required. patch: replaces the whole body when old_string is absent.",
            ),
            "old_string" to AgentToolParam(
                "string",
                "patch only: exact existing text to replace. Must appear exactly once.",
            ),
            "new_string" to AgentToolParam(
                "string",
                "patch only: replacement text for old_string.",
            ),
        ),
        required = listOf("tool_title", "action"),
        propertyOrdering = listOf(
            "tool_title", "action", "skill", "name", "description", "body", "old_string", "new_string",
        ),
    )

    fun execute(argsJson: String, repo: SkillRepository, sessionId: String?): Result {
        val obj = runCatching { JSONObject(argsJson) }.getOrNull()
            ?: return Result("Error: arguments were not a JSON object", false)
        val action = obj.optString("action", "").trim().lowercase()
        val toolTitle = obj.optString("tool_title", "skill").ifBlank { "skill" }

        return when (action) {
            "list" -> list(repo, sessionId, toolTitle)
            "view" -> view(repo, sessionId, obj.optString("skill", ""), toolTitle)
            "create" -> create(repo, obj, toolTitle)
            "patch" -> patch(repo, sessionId, obj, toolTitle)
            "" -> Result("Error: missing required 'action' (list|view|create|patch)", false, toolTitle)
            else -> Result("Error: unknown action '$action' (list|view|create|patch)", false, toolTitle)
        }
    }

    // -- list ---------------------------------------------------------------

    private fun list(repo: SkillRepository, sessionId: String?, toolTitle: String): Result {
        val all = repo.skills.value
        val usable = if (sessionId != null) all.filter { repo.isEnabledForSession(it.id, sessionId) } else all
        if (usable.isEmpty()) {
            return Result(
                "No skills installed for this session. Use action=create to add one.",
                true,
                toolTitle,
            )
        }
        val shown = usable.sortedByDescending { it.updatedAt }.take(MAX_LIST)
        val text = buildString {
            append(shown.size).append(" skill(s):\n")
            for (s in shown) {
                append("- ").append(s.id)
                append(" | ").append(s.name)
                if (s.description.isNotBlank()) append(" | ").append(s.description)
                append('\n')
            }
            if (usable.size > shown.size) {
                append("(").append(usable.size - shown.size).append(" more not shown)\n")
            }
            append("Read one with action=view before patching it.")
        }
        return Result(text, true, toolTitle)
    }

    // -- view ---------------------------------------------------------------

    private fun view(repo: SkillRepository, sessionId: String?, key: String, toolTitle: String): Result {
        if (key.isBlank()) return Result("Error: 'skill' is required for view", false, toolTitle)
        val skill = resolve(repo, key)
            ?: return Result("Error: no skill matches '$key'. Call action=list first.", false, toolTitle)

        markViewed(sessionId, skill.id)
        repo.recordSkillUse(skill.id)

        val body = skill.body.ifBlank {
            repo.readSkillFile(skill.id, "SKILL.md")?.let { repo.parseSkillMdPublic(it)?.body }.orEmpty()
        }
        val truncated = body.length > MAX_VIEW_BODY
        val text = buildString {
            append("name: ").append(skill.name).append('\n')
            append("id: ").append(skill.id).append('\n')
            append("description: ").append(skill.description).append('\n')
            append("version: ").append(skill.version).append('\n')
            append("---\n")
            append(body.take(MAX_VIEW_BODY))
            if (truncated) append("\n\n[body truncated; read the file directly if you need the rest]")
        }
        return Result(text, true, toolTitle)
    }

    // -- create -------------------------------------------------------------

    private fun create(repo: SkillRepository, obj: JSONObject, toolTitle: String): Result {
        val name = obj.optString("name", "").trim()
        val description = obj.optString("description", "").trim()
        val body = obj.optString("body", "")

        if (name.isBlank()) return Result("Error: 'name' is required for create", false, toolTitle)
        if (description.isBlank()) {
            return Result(
                "Error: 'description' is required — it is what future turns see when deciding " +
                    "whether to load this skill.",
                false,
                toolTitle,
            )
        }
        if (description.length > MAX_DESCRIPTION) {
            return Result(
                "Error: description is ${description.length} chars; the limit is $MAX_DESCRIPTION. " +
                    "Keep it to when-to-use, then move detail into body.",
                false,
                toolTitle,
            )
        }
        if (body.isBlank()) return Result("Error: 'body' is required for create", false, toolTitle)
        if (body.length > MAX_BODY) {
            return Result(
                "Error: body is ${body.length} chars; the limit is $MAX_BODY. Move reference " +
                    "material into a separate file and keep SKILL.md the procedure.",
                false,
                toolTitle,
            )
        }
        if (repo.skills.value.any { it.name.equals(name, true) || it.id == name }) {
            return Result(
                "Error: a skill named '$name' already exists. Use action=patch on it instead of " +
                    "creating a narrower duplicate.",
                false,
                toolTitle,
            )
        }
        val added = repo.add(name = name, description = description, body = body)
            ?: return Result("Error: could not create skill '$name' (invalid name?)", false, toolTitle)
        return Result(
            "Created skill ${added.id} (${added.name}). It is enabled for this session from now on.",
            true,
            toolTitle,
        )
    }

    // -- patch --------------------------------------------------------------

    private fun patch(repo: SkillRepository, sessionId: String?, obj: JSONObject, toolTitle: String): Result {
        val key = obj.optString("skill", "").trim()
        if (key.isBlank()) return Result("Error: 'skill' is required for patch", false, toolTitle)
        val skill = resolve(repo, key)
            ?: return Result("Error: no skill matches '$key'. Call action=list first.", false, toolTitle)

        if (!isViewed(sessionId, skill.id)) {
            return Result(
                "Error: call action=view on ${skill.id} first. Patching a skill you have not read " +
                    "this session is how contradictory rules get appended.",
                false,
                toolTitle,
            )
        }

        val oldString = obj.optString("old_string", "")
        val newString = obj.optString("new_string", "")
        val bodyArg = obj.optString("body", "")
        val descriptionArg = obj.optString("description", "").trim()

        var body = skill.body
        when {
            oldString.isNotEmpty() -> {
                if (newString.isEmpty()) {
                    return Result("Error: 'new_string' is required with 'old_string'", false, toolTitle)
                }
                val occurrences = countOccurrences(body, oldString)
                when (occurrences) {
                    0 -> return Result(
                        "Error: old_string does not appear in ${skill.id}. Re-read it with action=view.",
                        false,
                        toolTitle,
                    )
                    1 -> body = body.replace(oldString, newString)
                    else -> return Result(
                        "Error: old_string appears $occurrences times — include more surrounding " +
                            "context so the edit targets one place.",
                        false,
                        toolTitle,
                    )
                }
            }
            bodyArg.isNotEmpty() -> body = bodyArg
            else -> return Result(
                "Error: nothing to patch — pass old_string+new_string, or body to replace it whole.",
                false,
                toolTitle,
            )
        }

        if (body.length > MAX_BODY) {
            return Result("Error: patched body would be ${body.length} chars; the limit is $MAX_BODY.", false, toolTitle)
        }
        if (descriptionArg.length > MAX_DESCRIPTION) {
            return Result("Error: description is ${descriptionArg.length} chars; the limit is $MAX_DESCRIPTION.", false, toolTitle)
        }

        val ok = repo.update(
            id = skill.id,
            description = descriptionArg.takeIf { it.isNotEmpty() },
            body = body,
        )
        if (!ok) return Result("Error: could not update ${skill.id}", false, toolTitle)

        // The body the model is holding is now current; keep it patchable.
        markViewed(sessionId, skill.id)
        return Result(
            "Patched ${skill.id} (body ${skill.body.length} → ${body.length} chars).",
            true,
            toolTitle,
        )
    }

    // -- helpers ------------------------------------------------------------

    private fun resolve(repo: SkillRepository, key: String): SkillRepository.Skill? =
        repo.skills.value.firstOrNull { it.id == key }
            ?: repo.skills.value.firstOrNull { it.name.equals(key, true) }
            ?: repo.skills.value.firstOrNull { it.id.equals(key, true) }

    private fun countOccurrences(haystack: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var index = haystack.indexOf(needle)
        while (index >= 0) {
            count++
            index = haystack.indexOf(needle, index + needle.length)
        }
        return count
    }

    private fun markViewed(sessionId: String?, skillId: String) {
        viewed.getOrPut(sessionId ?: "_global") { ConcurrentHashMap.newKeySet() }.add(skillId)
    }

    private fun isViewed(sessionId: String?, skillId: String): Boolean =
        viewed[sessionId ?: "_global"]?.contains(skillId) == true

    /**
     * The automated review call is handed a skill's full body in its prompt,
     * which is the same evidence [view] would have given it — so it may
     * legitimately patch afterwards. This is the only caller allowed to skip
     * the explicit `view` step.
     */
    fun noteViewedProgrammatically(sessionId: String?, skillId: String) = markViewed(sessionId, skillId)

    /** Called when a session ends, so the map cannot grow without bound. */
    fun clearSession(sessionId: String) {
        viewed.remove(sessionId)
    }
}
