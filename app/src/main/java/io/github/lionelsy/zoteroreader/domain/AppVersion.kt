package io.github.lionelsy.zoteroreader.domain

/**
 * A `versionName`, in the shape `docs/releasing.md` §2.2 allows: `MAJOR.MINOR.PATCH`, with an
 * optional `-alpha.N`, `-beta.N` or `-rc.N` for a pre-release. A release tag is the same text
 * with a leading `v` (`release.yml` fails unless the tag is `v` + `versionName`), so [parse]
 * accepts either.
 *
 * Used by the manual update check to compare the installed app with the newest stable release.
 * It is not the thing Android upgrades by: that is `versionCode` plus the signing certificate.
 */
data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: PreRelease? = null
) : Comparable<AppVersion> {

    enum class Stage { ALPHA, BETA, RC }

    data class PreRelease(val stage: Stage, val number: Int)

    val isPreRelease: Boolean get() = preRelease != null

    override fun compareTo(other: AppVersion): Int {
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch }).let { if (it != 0) return it }
        return comparePreRelease(preRelease, other.preRelease)
    }

    /** The canonical text, `1.0.2` or `1.0.2-rc.1`; what a release tag names without its `v`. */
    override fun toString(): String = buildString {
        append(major).append('.').append(minor).append('.').append(patch)
        preRelease?.let { append('-').append(it.stage.name.lowercase()).append('.').append(it.number) }
    }

    companion object {
        private const val MAX_COMPONENT_DIGITS = 6
        private val PATTERN = Regex(
            "^(\\d{1,$MAX_COMPONENT_DIGITS})\\.(\\d{1,$MAX_COMPONENT_DIGITS})\\.(\\d{1,$MAX_COMPONENT_DIGITS})" +
                "(?:-(alpha|beta|rc)\\.(\\d{1,9}))?$"
        )

        /**
         * `1.0.2`, `v1.0.2` or `v1.0.2-rc.1`, or null for anything else: other separators, a
         * build-metadata suffix, an unknown pre-release name, leading or trailing text.
         */
        fun parse(text: String?): AppVersion? {
            if (text == null) return null
            val trimmed = text.trim()
            val body = trimmed.removePrefix("v")
            val match = PATTERN.matchEntire(body) ?: return null
            return AppVersion(
                major = match.groupValues[1].toInt(),
                minor = match.groupValues[2].toInt(),
                patch = match.groupValues[3].toInt(),
                preRelease = match.groupValues[4].takeIf { it.isNotEmpty() }?.let { stage ->
                    PreRelease(Stage.valueOf(stage.uppercase()), match.groupValues[5].toInt())
                }
            )
        }

        /** No pre-release sorts after every pre-release of the same triple: `1.0.2 > 1.0.2-rc.9`. */
        private fun comparePreRelease(a: PreRelease?, b: PreRelease?): Int = when {
            a == b -> 0
            a == null -> 1
            b == null -> -1
            else -> compareValuesBy(a, b, { it.stage.ordinal }, { it.number })
        }
    }
}
