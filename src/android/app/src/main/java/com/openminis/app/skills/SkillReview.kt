package com.openminis.app.skills

import android.content.Context
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.provider.LLMProvider
import com.openminis.app.tools.SkillTools
import org.json.JSONObject
import org.json.JSONTokener

/**
 * [T-skill-learning-loop] End-of-turn skill review — the Android port of the
 * decision half of Hermes' `background_review`, rebuilt for a phone.
 *
 * Two deliberate departures from Hermes:
 *
 * 1. **Counter trigger, never "success".** A model saying it finished does not
 *    mean it learnt anything, so a review fires on how much work happened
 *    ([MIN_TOOL_CALLS] tool calls this run), how long since the last review
 *    ([MIN_INTERVAL_MS]), or an explicit user request ("记住…" / "from now on").
 *    Nothing in this gate reads the model's own claim of completion.
 * 2. **No fork / no transcript replay.** Replaying this history into a second
 *    agent would re-send the whole context — on-device that is the expensive
 *    part. Instead: one short completion call whose input is a compact digest
 *    plus the skill catalog (with bodies for the few skills it may patch),
 *    whose output is a single JSON object. One call, no tools, no streaming.
 *
 * The review runs off the loop's critical path (the caller launches it in its
 * own coroutine) and every failure is swallowed: a failed review must never
 * surface as an error in a conversation that already answered.
 */
object SkillReview {

    private const val PREFS = "agent_skill_review"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_AT = "last_review_at"

    /** Tool calls in one run before a review is worth its cost. */
    const val MIN_TOOL_CALLS = 6

    /** Never review more often than this, whatever the counters say. */
    const val MIN_INTERVAL_MS = 10 * 60 * 1000L

    /** Catalog cap and per-body cap; together they bound the prompt size. */
    private const val CATALOG_LIMIT = 8
    private const val BODY_LIMIT = 3_000
    private const val BODY_SKILL_LIMIT = 3
    private const val DIGEST_LIMIT = 10
    private const val DIGEST_CHARS_PER_MSG = 400

    private val REMEMBER_PHRASES = listOf(
        "记住", "记下", "以后都这样", "以后就这样", "以后别再", "下次注意", "保存下来",
        "remember this", "remember that", "from now on", "always do this", "never do this",
    )

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** True when the user's message asks the assistant to remember a behaviour. */
    fun userAskedToRemember(text: String): Boolean {
        val lower = text.lowercase()
        return REMEMBER_PHRASES.any { lower.contains(it) }
    }

    fun shouldReview(context: Context, toolCallsThisRun: Int, forced: Boolean): Boolean {
        if (!isEnabled(context)) return false
        if (forced) return true
        if (toolCallsThisRun < MIN_TOOL_CALLS) return false
        val last = prefs(context).getLong(KEY_LAST_AT, 0L)
        return System.currentTimeMillis() - last >= MIN_INTERVAL_MS
    }

    private fun markReviewed(context: Context) =
        prefs(context).edit().putLong(KEY_LAST_AT, System.currentTimeMillis()).apply()

    /**
     * Compact stand-in for the transcript: roles, text, and which tools ran.
     * Truncated per message so one giant tool result cannot eat the budget.
     */
    fun digestFrom(messages: List<LLMMessage>, toolNames: List<String>): String =
        buildString {
            if (toolNames.isNotEmpty()) {
                append("Tools executed this run: ")
                append(toolNames.distinct().joinToString(", "))
                append("\n\n")
            }
            for (m in messages.takeLast(DIGEST_LIMIT)) {
                append(if (m.role == LLMMessage.Role.USER) "User: " else "Assistant: ")
                append(m.content.replace('\n', ' ').take(DIGEST_CHARS_PER_MSG))
                if (m.content.length > DIGEST_CHARS_PER_MSG) append("…")
                append('\n')
            }
        }

    private const val SYSTEM_PROMPT = """You maintain a small library of reusable procedures ("skills") for a phone assistant that runs the same kinds of tasks repeatedly.

Input: a digest of the turn that just ended, and the skill catalog. For at most 3 skills you also get the full body, which is the ONLY set you may patch.

Decide whether this turn produced a procedure worth keeping, or exposed a mistake in an existing skill.

Rules:
- The bar is REPETITION, not completion. Most turns deserve "none". Save only when the same procedure will plausibly be needed again.
- Priority: fix a skill used in this turn, then extend an existing broader skill, then create a new one. Never create a near-duplicate of a skill already in the catalog.
- A body is an ordered procedure. Each pitfall = one reusable rule plus a short why, attached to the step it belongs to.
- Never store: secrets, API keys, PR/issue numbers, dates, user quotations, one-off task narration, or environment-only failures (missing binary, missing key). Never assert that a tool "is broken".
- Never record a path that ended in failure unless you also have the working approach. A dead end is worse than nothing.
- Descriptions: 60 characters max, stating WHEN to use the skill.
- Patch with an exact old_string that appears exactly once in the body you were given, and its new_string. You cannot patch a skill whose body you were not given — answer "none" instead.

Output ONLY one JSON object. No prose, no code fences.

{"action":"none","reason":"..."}
{"action":"create","name":"...","description":"...","body":"markdown","reason":"..."}
{"action":"patch","skill":"<id>","old_string":"...","new_string":"...","reason":"..."}"""

    private fun userPrompt(context: Context, repo: SkillRepository, sessionId: String?, digest: String): String {
        val enabled = repo.skills.value.filter { sessionId == null || repo.isEnabledForSession(it.id, sessionId) }
        val catalog = enabled.sortedWith(
            compareByDescending<SkillRepository.Skill> { it.updatedAt }
                .thenByDescending { it.useCount },
        ).take(CATALOG_LIMIT)
        val withBodies = catalog.take(BODY_SKILL_LIMIT)

        return buildString {
            append("## Turn digest\n\n").append(digest).append("\n\n")
            append("## Skill catalog\n\n")
            if (catalog.isEmpty()) {
                append("(empty)\n")
            } else {
                for (s in catalog) {
                    append("- ").append(s.id).append(" | ").append(s.name)
                    if (s.description.isNotBlank()) append(" | ").append(s.description)
                    append('\n')
                }
            }
            if (withBodies.isNotEmpty()) {
                append("\n## Bodies you may patch\n\n")
                for (s in withBodies) {
                    append("### ").append(s.id).append(" (").append(s.name).append(")\n")
                    append(s.body.take(BODY_LIMIT))
                    if (s.body.length > BODY_LIMIT) append("\n…[truncated]")
                    append("\n\n")
                }
            }
            append("Answer with the JSON object only.")
        }
    }

    /**
     * Runs one review. Returns a short human-readable outcome for the log, or
     * null when nothing changed. Never throws.
     */
    suspend fun review(
        context: Context,
        provider: LLMProvider,
        repo: SkillRepository,
        sessionId: String?,
        digest: String,
    ): String? = runCatching {
        val response = provider.sendMessage(
            messages = listOf(
                LLMMessage(role = LLMMessage.Role.USER, content = userPrompt(context, repo, sessionId, digest)),
            ),
            systemPrompt = SYSTEM_PROMPT,
            maxTokens = 1_200,
            temperature = 0.2,
        )
        val json = extractJsonObject(response.text) ?: return@runCatching null
        val action = json.optString("action", "none").trim().lowercase()
        markReviewed(context)
        when (action) {
            "create" -> {
                val args = JSONObject().apply {
                    put("tool_title", "Skill review: create")
                    put("action", "create")
                    put("name", json.optString("name"))
                    put("description", json.optString("description"))
                    put("body", json.optString("body"))
                }
                val result = SkillTools.execute(args.toString(), repo, sessionId)
                if (!result.success) return@runCatching "create rejected: ${result.output}"
                "created '${json.optString("name")}' — ${json.optString("reason")}"
            }
            "patch" -> {
                val skillId = json.optString("skill").trim()
                val known = repo.skills.value.any { it.id == skillId }
                if (!known) {
                    return@runCatching "patch rejected: unknown skill '$skillId'"
                }
                // The body was in this call's prompt, so read-before-write is satisfied.
                SkillTools.noteViewedProgrammatically(sessionId, skillId)
                val args = JSONObject().apply {
                    put("tool_title", "Skill review: patch")
                    put("action", "patch")
                    put("skill", skillId)
                    put("old_string", json.optString("old_string"))
                    put("new_string", json.optString("new_string"))
                }
                val result = SkillTools.execute(args.toString(), repo, sessionId)
                if (!result.success) return@runCatching "patch rejected: ${result.output}"
                "patched '$skillId' — ${json.optString("reason")}"
            }
            else -> {
                android.util.Log.i(TAG, "review: none — ${json.optString("reason").take(200)}")
                null
            }
        }
    }.getOrElse {
        android.util.Log.w(TAG, "review failed (ignored): ${it.message}")
        null
    }

    private fun extractJsonObject(text: String): JSONObject? {
        val trimmed = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```")
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONTokener(trimmed.substring(start, end + 1)).nextValue() as? JSONObject }
            .getOrNull()
    }

    private const val TAG = "SkillReview"
}
