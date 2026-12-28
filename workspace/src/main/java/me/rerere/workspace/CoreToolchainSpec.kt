package me.rerere.workspace

/**
 * Single source of truth for the core developer toolchain installed into the persistent
 * workspace rootfs and provided by the task scratch shell (which reuses that rootfs).
 *
 * Keeping probe names and Alpine/Debian package mappings here prevents the workspace
 * installer, probe checks, and scratch shell contract from drifting apart.
 */
object CoreToolchainSpec {
    /** Binaries probed after install (and verified with `command -v` inside PRoot). */
    val PROBE_BINARIES: List<String> = listOf(
        "sh", "bash", "rg", "fd", "jq", "git", "ssh", "curl", "zip", "node", "python3", "uv",
    )

    /** Binaries installed best-effort / manually rather than failing the auto install step. */
    val MANUAL_ONLY_BINARIES: List<String> = listOf("uv")

    private val ALPINE_PACKAGE_BY_BINARY: Map<String, String> = linkedMapOf(
        "bash" to "bash",
        "rg" to "ripgrep",
        "fd" to "fd",
        "jq" to "jq",
        "git" to "git",
        "ssh" to "openssh-client",
        "curl" to "curl",
        "zip" to "zip",
        "node" to "nodejs",
        "python3" to "python3",
    )

    private val DEBIAN_PACKAGE_BY_BINARY: Map<String, String> = linkedMapOf(
        "bash" to "bash",
        "rg" to "ripgrep",
        "fd" to "fd-find",
        "jq" to "jq",
        "git" to "git",
        "ssh" to "openssh-client",
        "curl" to "curl",
        "zip" to "zip",
        "node" to "nodejs",
        "python3" to "python3",
    )

    /** Package list for missing Alpine binaries, always including CA certificates. */
    fun alpinePackagesFor(missingBins: Collection<String>): List<String> = buildList {
        add("ca-certificates")
        val missing = missingBins.toSet()
        ALPINE_PACKAGE_BY_BINARY.forEach { (bin, pkg) ->
            if (bin in missing) add(pkg)
        }
    }

    /** Package list for missing Debian/Ubuntu binaries, always including CA certificates. */
    fun debianPackagesFor(missingBins: Collection<String>): List<String> = buildList {
        add("ca-certificates")
        val missing = missingBins.toSet()
        DEBIAN_PACKAGE_BY_BINARY.forEach { (bin, pkg) ->
            if (bin in missing) add(pkg)
        }
    }
}
