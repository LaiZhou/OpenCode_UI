package ai.opencode.ide.jetbrains.api

/**
 * OpenCode server protocol families.
 *
 * V1 uses the flat server routes (`/event`, `/session`, `/global/health`, `/tui/append-prompt`).
 * V2 exposes its instance API under `/api` with explicit location parameters and a different
 * session/message/diff shape. The plugin keeps both implementations available at runtime.
 */
enum class ApiProtocol {
    V1,
    V2;

    val displayName: String
        get() = if (this == V2) "OpenCode V2" else "OpenCode V1"

    companion object {
        private val MAJOR_VERSION = Regex("""v?(\d+)\.""")
        private val DEV_BUILD = Regex("""v?0\.0\.0-dev""", RegexOption.IGNORE_CASE)

        /**
         * Resolve the protocol family from `opencode --version` output.
         *
         * V2 ships as 2.x releases but development builds report `v0.0.0-dev-<n>`;
         * both use the V2 CLI/API. Older 0.x/1.x releases remain on V1.
         */
        fun fromCliVersion(output: String): ApiProtocol {
            val major = MAJOR_VERSION.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val isDevBuild = DEV_BUILD.containsMatchIn(output)
            return if ((major != null && major >= 2) || isDevBuild) V2 else V1
        }
    }
}
