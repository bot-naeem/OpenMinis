package com.minis.core

import kotlinx.serialization.encodeToString
import java.io.File

/**
 * Append-only JSONL session store + atomic JSON config/schedule store.
 * Zero database migrations, zero dual-write drift, human-readable on disk.
 */
class SessionStore(private val rootDir: File) {

    private val configFile = File(rootDir, "config.json")
    private val schedulesFile = File(rootDir, "schedules.json")
    private val sessionsDir = File(rootDir, "sessions")

    init {
        rootDir.mkdirs()
        sessionsDir.mkdirs()
    }

    @Synchronized
    fun loadConfig(): NanoConfig {
        if (!configFile.exists()) return NanoConfig()
        return runCatching {
            SafeJson.codec.decodeFromString<NanoConfig>(configFile.readText(Charsets.UTF_8))
        }.getOrDefault(NanoConfig())
    }

    @Synchronized
    fun saveConfig(config: NanoConfig) {
        writeAtomic(configFile, SafeJson.codec.encodeToString(config))
    }

    @Synchronized
    fun loadSchedules(): List<ScheduledJob> {
        if (!schedulesFile.exists()) return emptyList()
        return runCatching {
            SafeJson.codec.decodeFromString<List<ScheduledJob>>(schedulesFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveSchedules(jobs: List<ScheduledJob>) {
        writeAtomic(schedulesFile, SafeJson.codec.encodeToString(jobs))
    }

    @Synchronized
    fun appendMessage(sessionId: String, message: ChatMessage) {
        val file = sessionFile(sessionId)
        val line = SafeJson.codec.encodeToString(message) + "\n"
        file.appendText(line, Charsets.UTF_8)
    }

    @Synchronized
    fun loadMessages(sessionId: String): List<ChatMessage> {
        val file = sessionFile(sessionId)
        if (!file.exists()) return emptyList()
        val out = ArrayList<ChatMessage>()
        file.forEachLine(Charsets.UTF_8) { raw ->
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) {
                runCatching {
                    SafeJson.codec.decodeFromString<ChatMessage>(trimmed)
                }.getOrNull()?.let { out.add(it) }
            }
        }
        return out
    }

    @Synchronized
    fun listSessions(): List<SessionMeta> {
        val files = sessionsDir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") } ?: return emptyList()
        return files.mapNotNull { file ->
            val id = file.name.removeSuffix(".jsonl")
            val msgs = loadMessages(id)
            if (msgs.isEmpty()) return@mapNotNull null
            val firstUser = msgs.firstOrNull { it.role == "user" && it.content.isNotBlank() }?.content
            val title = firstUser?.lineSequence()?.firstOrNull()?.trim()?.take(28) ?: "新对话"
            val updated = msgs.lastOrNull()?.timestampMs ?: file.lastModified()
            SessionMeta(id = id, title = title, updatedAtMs = updated)
        }.sortedByDescending { it.updatedAtMs }
    }

    @Synchronized
    fun deleteSession(sessionId: String): Boolean {
        return sessionFile(sessionId).delete()
    }

    private fun sessionFile(sessionId: String): File {
        val safeId = sessionId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return File(sessionsDir, "$safeId.jsonl")
    }

    private fun writeAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
