package com.minis.core

/**
 * Hard circuit-breaker for Root shell commands.
 * Prevents bricking the phone by blocking raw block devices, partition wiping,
 * system remounting, and destructive root wipes even under LLM hallucination.
 */
object ShellGuard {

    sealed interface Decision {
        data object Allow : Decision
        data class Block(val reason: String) : Decision
    }

    private val blockedRules: List<Pair<Regex, String>> = listOf(
        Regex("""/dev/block/""", RegexOption.IGNORE_CASE) to "raw block device access is forbidden",
        Regex("""\bdd\b.*\bof\s*=""", RegexOption.IGNORE_CASE) to "raw disk write via dd is forbidden",
        Regex("""\b(mkfs|mke2fs|wipefs|fdisk|gdisk|parted|sfdisk)\b""", RegexOption.IGNORE_CASE) to "filesystem/partition modification is forbidden",
        Regex("""\b(flash_image|fastboot|nvram)\b""", RegexOption.IGNORE_CASE) to "partition flashing is forbidden",
        Regex("""\brm\s+-[a-zA-Z]*r[a-zA-Z]*f[a-zA-Z]*\s+(/|/\*|/system|/vendor|/data|/product)\s*($|[;&|])""") to "destructive root/system wipe is forbidden",
        Regex("""\brm\s+-[a-zA-Z]*f[a-zA-Z]*r[a-zA-Z]*\s+(/|/\*|/system|/vendor|/data|/product)\s*($|[;&|])""") to "destructive root/system wipe is forbidden",
        Regex("""\bmount\b.*remount.*rw""", RegexOption.IGNORE_CASE) to "remounting system partitions read-write is forbidden",
        Regex("""\bmknod\b""", RegexOption.IGNORE_CASE) to "creating raw device nodes via mknod is forbidden",
        Regex("""\b(reboot|shutdown|poweroff|halt)\b""", RegexOption.IGNORE_CASE) to "device reboot/shutdown is forbidden",
        Regex("""\bsetprop\s+sys\.powerctl\b""", RegexOption.IGNORE_CASE) to "powerctl trigger is forbidden",
        Regex("""\bfactory_reset\b|\bmaster_clear\b""", RegexOption.IGNORE_CASE) to "factory reset is forbidden",
    )

    fun check(command: String): Decision {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return Decision.Block("empty command")
        for ((pattern, reason) in blockedRules) {
            if (pattern.containsMatchIn(trimmed)) {
                return Decision.Block("Blocked by ShellGuard: $reason")
            }
        }
        return Decision.Allow
    }
}
