package io.github.androidimdad.agypocket.update

/**
 * A semantic version: `MAJOR.MINOR.PATCH`, an optional pre-release (`-rc.1`) and optional
 * build metadata (`+abc`, ignored). A leading `v` is accepted. Compared by Semantic
 * Versioning 2.0.0 precedence: a pre-release sorts before its release.
 */
data class SemVer(
    val major: Long,
    val minor: Long,
    val patch: Long,
    val pre: List<String> = emptyList(),
) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int {
        compareValues(major, other.major).let { if (it != 0) return it }
        compareValues(minor, other.minor).let { if (it != 0) return it }
        compareValues(patch, other.patch).let { if (it != 0) return it }
        if (pre.isEmpty() && other.pre.isEmpty()) return 0
        if (pre.isEmpty()) return 1
        if (other.pre.isEmpty()) return -1
        for ((a, b) in pre.zip(other.pre)) {
            val c = comparePreId(a, b)
            if (c != 0) return c
        }
        return compareValues(pre.size, other.pre.size)
    }

    /** A pre-release, such as `0.3.0-rc.1`: a test build. */
    val isPreRelease: Boolean get() = pre.isNotEmpty()

    override fun toString(): String =
        "$major.$minor.$patch" + if (pre.isEmpty()) "" else pre.joinToString(".", prefix = "-")

    companion object {
        private val DIGITS = Regex("[0-9]+")
        private val IDENTIFIER = Regex("[0-9A-Za-z-]+")

        fun parse(text: String): SemVer? {
            var s = text.trim().removePrefix("v")
            s = s.substringBefore('+')
            val core = s.substringBefore('-')
            val pre = if ('-' in s) s.substringAfter('-') else null
            val parts = core.split('.')
            if (parts.size != 3 || parts.any { !DIGITS.matches(it) }) return null
            val numbers = parts.map { it.toLongOrNull() ?: return null }
            val ids = when (pre) {
                null -> emptyList()
                else -> pre.split('.').also { ids -> if (ids.any { !IDENTIFIER.matches(it) }) return null }
            }
            return SemVer(numbers[0], numbers[1], numbers[2], ids)
        }

        private fun comparePreId(a: String, b: String): Int {
            val aNum = DIGITS.matches(a)
            val bNum = DIGITS.matches(b)
            return when {
                // By value, without overflowing on long digit strings.
                aNum && bNum -> {
                    val x = a.trimStart('0')
                    val y = b.trimStart('0')
                    if (x.length != y.length) compareValues(x.length, y.length) else x.compareTo(y)
                }
                aNum -> -1
                bNum -> 1
                else -> a.compareTo(b)
            }
        }
    }
}
