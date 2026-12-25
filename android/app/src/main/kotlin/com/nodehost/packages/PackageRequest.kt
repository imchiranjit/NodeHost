package com.nodehost.packages

import java.net.URI

internal class PackageFailure(val code: String, message: String) : Exception(message)
internal fun packageError(code: String, message: String): Nothing = throw PackageFailure(code, message)

internal enum class DependencyType(val section: String, val flag: String) {
    PRODUCTION("dependencies", "--save-prod"),
    DEVELOPMENT("devDependencies", "--save-dev"),
    OPTIONAL("optionalDependencies", "--save-optional"),
    PEER("peerDependencies", "--save-peer"),
}

internal enum class SaveStrategy(val flag: String?) {
    DEFAULT(null), EXACT("--save-exact"), CARET("--save-prefix=^"), TILDE("--save-prefix=~"),
}

internal enum class NetworkMode(val flag: String?) {
    ONLINE(null), PREFER_CACHED("--prefer-offline"), OFFLINE("--offline"),
}

internal enum class PackageAction(val command: String, val mutates: Boolean) {
    INSTALL("install", true), UNINSTALL("uninstall", true), UPDATE("update", true),
    INSTALL_ALL("install", true), CLEAN_INSTALL("ci", true), DEDUPE("dedupe", true),
    RESTORE("", true), AUDIT("audit", false), CACHE_VERIFY("cache", false), CACHE_CLEAR("cache", false),
}

internal data class PackageSpec(val name: String, val version: String?, val type: DependencyType, val save: SaveStrategy) {
    val argument get() = if (version == null) name else "$name@$version"

    companion object {
        private val names = Regex("(?:@[a-z0-9][a-z0-9._-]*/)?[a-z0-9][a-z0-9._-]*")
        private val versionCharacters = Regex("[a-zA-Z0-9._^~<>=*|+ -]+")

        fun name(value: Any?): String {
            if (value !is String || value.length !in 1..214 || !names.matches(value) ||
                value in setOf("node_modules", "favicon.ico"))
                packageError("PACKAGE_SPEC_INVALID", "Enter a valid npm package name.")
            return value
        }

        fun version(value: Any?): String? {
            if (value == null) return null
            if (value !is String || value.length !in 1..128 || !versionCharacters.matches(value) ||
                value.startsWith('-') || value != value.trim())
                packageError("PACKAGE_SPEC_INVALID", "Use an exact version, semantic-version range or distribution tag.")
            return value
        }
    }
}

internal fun Map<*, *>.bool(key: String): Boolean = when (val value = this[key]) {
    null -> false
    is Boolean -> value
    else -> packageError("PACKAGE_SPEC_INVALID", "Expected a boolean for $key.")
}

internal inline fun <reified T : Enum<T>> Map<*, *>.choice(key: String, default: T): T {
    if (this[key] == null) return default
    return enumValues<T>().firstOrNull { it.name == this[key] }
        ?: packageError("PACKAGE_SPEC_INVALID", "Invalid $key.")
}

internal data class OperationRequest(
    val action: PackageAction, val specs: List<PackageSpec>, val network: NetworkMode, val timeout: Long,
    val scripts: Boolean, val stop: Boolean, val restart: Boolean, val warningsAccepted: Boolean,
    val recoveryId: String?, val auditRegistry: String?,
) {
    fun arguments(): List<String> = buildList {
        add(action.command)
        when (action) {
            PackageAction.INSTALL -> {
                add(specs.first().type.flag)
                specs.first().save.flag?.let(::add)
                add("--")
                addAll(specs.map(PackageSpec::argument))
            }
            PackageAction.UPDATE, PackageAction.UNINSTALL -> {
                add("--")
                addAll(specs.map(PackageSpec::name))
            }
            PackageAction.CACHE_VERIFY -> add("verify")
            PackageAction.CACHE_CLEAR -> addAll(listOf("clean", "--force"))
            else -> Unit
        }
    }

    companion object {
        fun parse(action: PackageAction, args: Map<*, *>): OperationRequest {
            val raw = args["packages"]
            if (raw != null && (raw !is List<*> || raw.size > 50))
                packageError("PACKAGE_SPEC_INVALID", "Select at most 50 packages.")
            val specs = (raw as? List<*>).orEmpty().map {
                val item = it as? Map<*, *> ?: packageError("PACKAGE_SPEC_INVALID", "Invalid package selection.")
                PackageSpec(PackageSpec.name(item["name"]), PackageSpec.version(item["version"]),
                    item.choice("dependencyType", DependencyType.PRODUCTION), item.choice("saveStrategy", SaveStrategy.DEFAULT))
            }
            if (specs.map { it.name }.distinct().size != specs.size ||
                (action in setOf(PackageAction.INSTALL, PackageAction.UPDATE, PackageAction.UNINSTALL)) != specs.isNotEmpty() ||
                (action == PackageAction.INSTALL && specs.any { it.type != specs.first().type || it.save != specs.first().save }) ||
                (action != PackageAction.INSTALL && specs.any { it.version != null }))
                packageError("PACKAGE_SPEC_INVALID", "Invalid selection for this operation. Bulk installs must use one category and save strategy.")
            val timeout = args["timeoutSeconds"]?.toString()?.toLongOrNull() ?: if (args["timeoutSeconds"] == null) 300 else 0
            if (timeout !in 5..900) packageError("PACKAGE_SPEC_INVALID", "Choose a timeout from 5 to 900 seconds.")
            val recovery = args["recoveryId"] as? String
            if (action == PackageAction.RESTORE && (recovery == null || !recovery.matches(Regex("[a-f0-9-]{36}"))))
                packageError("PACKAGE_SPEC_INVALID", "Select an operation with a manifest recovery copy.")
            val auditRegistry = if (action == PackageAction.AUDIT) RegistryUrl.parse(args["auditRegistry"]).url else null
            return OperationRequest(action, specs, args.choice("networkMode", NetworkMode.ONLINE), timeout,
                args.bool("allowLifecycleScripts"), args.bool("stopRunningServer"), args.bool("restartAfterInstall"),
                args.bool("acceptCompatibilityWarnings"), recovery, auditRegistry)
        }
    }
}

internal data class RegistryUrl private constructor(val uri: URI) {
    val url get() = uri.toASCIIString()
    val authKey get() = "//${uri.rawAuthority}${uri.rawPath}"

    companion object {
        const val PUBLIC = "https://registry.npmjs.org/"
        fun parse(value: Any?): RegistryUrl {
            fun invalid(): Nothing = packageError("REGISTRY_CONFIG_INVALID", "Enter an HTTPS registry URL without credentials, query or fragment.")
            if (value !is String || value.length !in 9..512) invalid()
            val raw = runCatching { URI(value) }.getOrNull() ?: invalid()
            val host = raw.host?.lowercase() ?: invalid()
            if (!raw.scheme.equals("https", true) || raw.rawUserInfo != null || raw.rawQuery != null ||
                raw.rawFragment != null || raw.port !in -1..65535 || raw.port == 0 || host.endsWith('.') ||
                !Regex("(?:/[a-zA-Z0-9._~-]+)*/?").matches(raw.rawPath) ||
                raw.rawPath.split('/').any { it == "." || it == ".." }) invalid()
            val path = raw.rawPath.trimEnd('/') + "/"
            return RegistryUrl(URI("https", null, host, raw.port.takeUnless { it == 443 } ?: -1, path, null, null))
        }

        fun scope(value: Any?): String {
            if (value == null || value == "") return ""
            if (value !is String || !Regex("@[a-z0-9][a-z0-9._-]{0,99}").matches(value))
                packageError("REGISTRY_CONFIG_INVALID", "Enter an npm scope such as @example.")
            return value
        }
    }
}
