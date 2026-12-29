package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreToolchainSpecTest {

    @Test
    fun `probe list covers the full workspace and scratch toolchain contract`() {
        assertEquals(
            listOf("sh", "bash", "rg", "fd", "jq", "git", "ssh", "curl", "zip", "node", "npm", "python3", "pip3", "python", "pip", "uv"),
            CoreToolchainSpec.PROBE_BINARIES,
        )
        assertEquals(listOf("uv"), CoreToolchainSpec.MANUAL_ONLY_BINARIES)
    }

    @Test
    fun `alpine and debian package mappings preserve expected package names`() {
        assertEquals(listOf("ca-certificates", "npm", "py3-pip"), CoreToolchainSpec.alpinePackagesFor(listOf("npm", "pip3")))
        assertEquals(listOf("ca-certificates", "npm", "python3-pip"), CoreToolchainSpec.debianPackagesFor(listOf("npm", "pip3")))
        assertEquals(
            listOf("ca-certificates", "bash", "fd", "nodejs"),
            CoreToolchainSpec.alpinePackagesFor(listOf("bash", "fd", "node")),
        )
        assertEquals(
            listOf("ca-certificates", "ripgrep", "openssh-client", "python3"),
            CoreToolchainSpec.alpinePackagesFor(listOf("rg", "ssh", "python3")),
        )
        assertEquals(
            listOf("ca-certificates", "fd-find", "git", "curl"),
            CoreToolchainSpec.debianPackagesFor(listOf("fd", "git", "curl")),
        )
    }

    @Test
    fun `every installable toolchain binary has both package mappings`() {
        for (bin in CoreToolchainSpec.PROBE_BINARIES.filterNot { it == "sh" || it in CoreToolchainSpec.MANUAL_ONLY_BINARIES }) {
            val source = CoreToolchainSpec.COMMAND_ALIASES[bin] ?: bin
            val alpine = CoreToolchainSpec.alpinePackagesFor(listOf(source))
            val debian = CoreToolchainSpec.debianPackagesFor(listOf(source))
            assertTrue("missing Alpine package mapping for $bin", alpine.size == 2)
            assertTrue("missing Debian package mapping for $bin", debian.size == 2)
        }
    }
}
