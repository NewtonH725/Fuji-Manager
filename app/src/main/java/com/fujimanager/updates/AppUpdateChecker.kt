package com.fujimanager.updates

import androidx.compose.runtime.Immutable
import com.fujimanager.BuildConfig
import com.fujimanager.diagnostics.SessionLogBuffer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

@Immutable
data class ReleaseUpdateInfo(
    val tagName: String,
    val versionName: String,
    val releaseTitle: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?,
    val apkAssetName: String?,
    val apkSizeBytes: Long
) {
    val preferredDownloadUrl: String
        get() = apkDownloadUrl ?: htmlUrl
}

interface UpdateCheckGateway {
    suspend fun checkForUpdate(
        currentVersionName: String = BuildConfig.VERSION_NAME
    ): ReleaseUpdateInfo?
}

/**
 * Confronto deterministico di versioni semantiche (es. `v0.2.0` vs `0.1.0`).
 */
object SemanticVersion {

    private data class ParsedSemVer(
        val coreParts: List<Int>,
        val preRelease: String?
    )

    fun normalizeVersion(raw: String): String {
        return raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('+')
            .trim()
    }

    fun isNewer(candidateRaw: String, currentRaw: String): Boolean {
        val candidate = parse(candidateRaw) ?: return false
        val current = parse(currentRaw) ?: return false

        val maxLen = maxOf(candidate.coreParts.size, current.coreParts.size)
        for (i in 0 until maxLen) {
            val candPart = candidate.coreParts.getOrElse(i) { 0 }
            val currPart = current.coreParts.getOrElse(i) { 0 }
            if (candPart != currPart) {
                return candPart > currPart
            }
        }

        // A parità di parte numerica: una release stabile è più recente di una pre-release.
        return when {
            candidate.preRelease == null && current.preRelease != null -> true
            candidate.preRelease != null && current.preRelease == null -> false
            candidate.preRelease != null && current.preRelease != null ->
                comparePreRelease(candidate.preRelease, current.preRelease) > 0
            else -> false
        }
    }

    private fun parse(raw: String): ParsedSemVer? {
        val cleaned = normalizeVersion(raw)
        if (cleaned.isEmpty()) return null

        val dashIndex = cleaned.indexOf('-')
        val coreStr = if (dashIndex >= 0) cleaned.substring(0, dashIndex) else cleaned
        val preRelease = if (dashIndex >= 0) {
            cleaned.substring(dashIndex + 1).takeIf { it.isNotBlank() }
        } else {
            null
        }

        val parts = coreStr.split('.')
        if (parts.isEmpty()) return null

        val numericParts = ArrayList<Int>(parts.size)
        for (part in parts) {
            val num = part.toIntOrNull() ?: return null
            if (num < 0) return null
            numericParts.add(num)
        }
        return ParsedSemVer(coreParts = numericParts, preRelease = preRelease)
    }

    private fun comparePreRelease(a: String, b: String): Int {
        val aParts = a.split('.')
        val bParts = b.split('.')
        val max = maxOf(aParts.size, bParts.size)
        for (i in 0 until max) {
            val left = aParts.getOrNull(i) ?: return -1
            val right = bParts.getOrNull(i) ?: return 1
            val leftInt = left.toIntOrNull()
            val rightInt = right.toIntOrNull()
            val cmp = when {
                leftInt != null && rightInt != null -> leftInt.compareTo(rightInt)
                leftInt != null -> -1
                rightInt != null -> 1
                else -> left.compareTo(right)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }
}

internal data class ParsedGitHubAsset(
    val name: String,
    val browserDownloadUrl: String,
    val sizeBytes: Long
)

internal data class ParsedGitHubRelease(
    val tagName: String,
    val name: String,
    val body: String,
    val htmlUrl: String,
    val draft: Boolean,
    val prerelease: Boolean,
    val assets: List<ParsedGitHubAsset>
)

/**
 * Parser JSON minimale puro Kotlin (senza `org.json`) per funzionare in modo
 * deterministico sia su Android sia negli unit test JVM (`isReturnDefaultValues = true`).
 */
internal object GitHubReleaseJsonParser {

    fun parseLatestRelease(json: String): ParsedGitHubRelease? {
        val root = runCatching { MiniJsonReader(json).readValue() as? Map<*, *> }.getOrNull()
            ?: return null

        val draft = root["draft"] as? Boolean ?: false
        val prerelease = root["prerelease"] as? Boolean ?: false
        if (draft || prerelease) return null

        val tagName = (root["tag_name"] as? String)?.trim().orEmpty()
        val htmlUrl = (root["html_url"] as? String)?.trim().orEmpty()
        if (tagName.isEmpty() || htmlUrl.isEmpty()) return null

        val title = (root["name"] as? String)?.trim().takeUnless { it.isNullOrEmpty() } ?: tagName
        val body = (root["body"] as? String).orEmpty()

        val rawAssets = (root["assets"] as? List<*>).orEmpty()
        val assets = rawAssets.mapNotNull { item ->
            val assetMap = item as? Map<*, *> ?: return@mapNotNull null
            val assetName = (assetMap["name"] as? String)?.trim().orEmpty()
            val downloadUrl = (assetMap["browser_download_url"] as? String)?.trim().orEmpty()
            val size = (assetMap["size"] as? Number)?.toLong() ?: 0L
            if (assetName.isEmpty() || downloadUrl.isEmpty()) return@mapNotNull null
            ParsedGitHubAsset(
                name = assetName,
                browserDownloadUrl = downloadUrl,
                sizeBytes = size
            )
        }

        return ParsedGitHubRelease(
            tagName = tagName,
            name = title,
            body = body,
            htmlUrl = htmlUrl,
            draft = false,
            prerelease = false,
            assets = assets
        )
    }

    fun pickPreferredApkAsset(assets: List<ParsedGitHubAsset>): ParsedGitHubAsset? {
        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        if (apks.isEmpty()) return null
        return apks.firstOrNull {
            it.name.contains("FujiManager", ignoreCase = true) ||
                it.name.contains("release", ignoreCase = true)
        } ?: apks.first()
    }

    private class MiniJsonReader(private val input: String) {
        private var pos = 0

        fun readValue(): Any? {
            skipWhitespace()
            if (pos >= input.length) return null
            return when (val ch = input[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> error("Unexpected JSON char '$ch' at $pos")
            }
        }

        private fun readObject(): Map<String, Any?> {
            pos++ // '{'
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (pos < input.length) {
                skipWhitespace()
                val key = readString()
                skipWhitespace()
                require(pos < input.length && input[pos] == ':') { "Expected ':' at $pos" }
                pos++
                val value = readValue()
                map[key] = value
                skipWhitespace()
                if (pos < input.length && input[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < input.length && input[pos] == '}') {
                    pos++
                    return map
                }
                error("Malformed JSON object at $pos")
            }
            error("Unterminated JSON object")
        }

        private fun readArray(): List<Any?> {
            pos++ // '['
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (pos < input.length) {
                list.add(readValue())
                skipWhitespace()
                if (pos < input.length && input[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < input.length && input[pos] == ']') {
                    pos++
                    return list
                }
                error("Malformed JSON array at $pos")
            }
            error("Unterminated JSON array")
        }

        private fun readString(): String {
            require(pos < input.length && input[pos] == '"') { "Expected '\"' at $pos" }
            pos++
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= input.length) error("Unterminated escape")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) error("Invalid unicode escape")
                                val code = input.substring(pos, pos + 4).toInt(16)
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            error("Unterminated JSON string")
        }

        private fun readLiteral(expected: String, result: Any?): Any? {
            if (!input.startsWith(expected, pos)) {
                error("Expected '$expected' at $pos")
            }
            pos += expected.length
            return result
        }

        private fun readNumber(): Number {
            val start = pos
            while (pos < input.length && input[pos] in "0123456789+-.eE") {
                pos++
            }
            val token = input.substring(start, pos)
            return if (token.contains('.') || token.contains('e', ignoreCase = true)) {
                token.toDouble()
            } else {
                token.toLong()
            }
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos] in " \t\r\n") {
                pos++
            }
        }
    }
}

/**
 * Monitora le nuove release pubblicate sul repository GitHub di FujiManager.
 * Fallisce in modo silenzioso (`null`) quando non c'è connettività Internet (es. Wi-Fi fotocamera).
 */
class GitHubReleaseUpdateChecker(
    private val repoOwner: String = BuildConfig.GITHUB_REPO_OWNER,
    private val repoName: String = BuildConfig.GITHUB_REPO_NAME,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val logBuffer: SessionLogBuffer? = null,
    private val isNetworkAvailable: () -> Boolean = { true },
    private val fetchLatestReleaseJson: (String) -> String? = ::defaultHttpGetJson
) : UpdateCheckGateway {

    override suspend fun checkForUpdate(currentVersionName: String): ReleaseUpdateInfo? {
        if (!isNetworkAvailable()) {
            logBuffer?.log("UPD", "Offline: skipping update check")
            return null
        }
        val url = "https://api.github.com/repos/$repoOwner/$repoName/releases/latest"
        return withContext(ioDispatcher) {
            val json = runCatching { fetchLatestReleaseJson(url) }
                .onFailure { err ->
                    logBuffer?.log("UPD", "Check skipped/failed: ${err.message}")
                }
                .getOrNull()
                ?: return@withContext null

            val parsed = GitHubReleaseJsonParser.parseLatestRelease(json) ?: return@withContext null
            val newer = SemanticVersion.isNewer(parsed.tagName, currentVersionName)
            logBuffer?.log(
                "UPD",
                "Remote=${parsed.tagName} Local=v${SemanticVersion.normalizeVersion(currentVersionName)} newer=$newer"
            )
            if (!newer) return@withContext null

            val apkAsset = GitHubReleaseJsonParser.pickPreferredApkAsset(parsed.assets)
            ReleaseUpdateInfo(
                tagName = parsed.tagName,
                versionName = SemanticVersion.normalizeVersion(parsed.tagName),
                releaseTitle = parsed.name,
                releaseNotes = parsed.body.ifBlank { "Nessuna nota di rilascio specificata." },
                htmlUrl = parsed.htmlUrl,
                apkDownloadUrl = apkAsset?.browserDownloadUrl,
                apkAssetName = apkAsset?.name,
                apkSizeBytes = apkAsset?.sizeBytes ?: 0L
            )
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val READ_TIMEOUT_MS = 8_000

        private fun defaultHttpGetJson(endpointUrl: String): String? {
            val connection = (URL(endpointUrl).openConnection() as? HttpURLConnection) ?: return null
            return try {
                connection.requestMethod = "GET"
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                connection.setRequestProperty("User-Agent", "FujiManager-Android/${BuildConfig.VERSION_NAME}")

                val code = connection.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    return null
                }
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                connection.disconnect()
            }
        }
    }
}
