package com.nodehost.packages

import org.junit.Assert.*
import org.junit.Test

class PackageRequestTest {
    @Test
    fun buildsScopedInstallWithExplicitArguments() {
        val request = OperationRequest.parse(PackageAction.INSTALL, mapOf(
            "packages" to listOf(mapOf("name" to "@types/node", "version" to "~24.0.0",
                "dependencyType" to "DEVELOPMENT", "saveStrategy" to "EXACT")),
            "networkMode" to "OFFLINE",
        ))
        assertEquals(listOf("install", "--save-dev", "--save-exact", "--", "@types/node@~24.0.0"), request.arguments())
        assertEquals("--offline", request.network.flag)
        assertFalse(request.scripts)
        assertFalse(request.stop)
        assertFalse(request.restart)
    }

    @Test
    fun blocksCommandOptionsAndNonRegistrySpecifications() {
        for (name in listOf("--global", "../nested", "file:foo", "@scope/a/extra", "a@latest", "a\nb")) {
            assertEquals("PACKAGE_SPEC_INVALID", assertThrows(PackageFailure::class.java) { PackageSpec.name(name) }.code)
        }
        for (version in listOf("https://example.org/a.tgz", "file:../local", "--force", "git+https://example.org", "1.0.0;sh")) {
            assertThrows(PackageFailure::class.java) { PackageSpec.version(version) }
        }
        assertEquals("^4.0.0 || ~5.2.0", PackageSpec.version("^4.0.0 || ~5.2.0"))
    }

    @Test
    fun normalizesRegistryAndRejectsCredentialBearingOrAmbiguousUrls() {
        assertEquals("https://example.org/npm/", RegistryUrl.parse("https://EXAMPLE.org:443/npm").url)
        assertEquals("//example.org:8443/npm/", RegistryUrl.parse("https://example.org:8443/npm/").authKey)
        for (value in listOf("http://example.org", "https://name:token@example.org/", "https://example.org.//",
                "https://example.org/npm?token=123", "https://example.org/x/%2e%2e", "https://example.org/npm#path")) {
            assertThrows(PackageFailure::class.java) { RegistryUrl.parse(value) }
        }
    }

    @Test
    fun disallowsUnexpectedBulkFlagsAndInvalidTypes() {
        assertThrows(PackageFailure::class.java) { OperationRequest.parse(PackageAction.INSTALL, mapOf(
            "packages" to listOf(mapOf("name" to "express"),
                mapOf("name" to "cors", "dependencyType" to "PEER")),
        )) }
        assertThrows(PackageFailure::class.java) { OperationRequest.parse(PackageAction.DEDUPE,
            mapOf("allowLifecycleScripts" to "false")) }
        assertThrows(PackageFailure::class.java) { OperationRequest.parse(PackageAction.CLEAN_INSTALL,
            mapOf("timeoutSeconds" to 901)) }
        assertEquals(listOf("cache", "clean", "--force"),
            OperationRequest.parse(PackageAction.CACHE_CLEAR, emptyMap<String, Any>()).arguments())
    }
}
