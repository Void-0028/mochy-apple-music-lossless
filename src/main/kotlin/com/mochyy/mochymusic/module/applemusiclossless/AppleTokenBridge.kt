package com.mochyy.mochymusic.module.applemusiclossless

import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.ModuleHost
import java.io.File

internal object AppleTokenBridge {
    @Volatile
    var userToken: String = ""

    @Volatile
    var devToken: String = ""

    @Volatile
    var wrapperAuth: String = ""

    @Volatile
    var wrapperUrl: String = ""

    private fun sharedFile(host: ModuleHost, name: String): File =
        File(host.folder.parentFile ?: host.folder, name)

    private fun writeDisk(host: ModuleHost, name: String, value: String) {
        if (value.isBlank()) return
        runCatching { sharedFile(host, name).writeText(value.trim()) }
    }

    private fun readDisk(host: ModuleHost, name: String): String =
        runCatching {
            val f = sharedFile(host, name)
            if (f.isFile) f.readText().trim() else ""
        }.getOrDefault("")

    fun saveUserToken(host: ModuleHost, token: String) {
        if (token.isBlank()) return
        userToken = token.trim()
        writeDisk(host, "apple_shared_user_token.txt", userToken)
    }

    fun loadUserToken(host: ModuleHost): String {
        if (userToken.isNotBlank()) return userToken
        val fromDisk = readDisk(host, "apple_shared_user_token.txt")
        if (fromDisk.isNotBlank()) userToken = fromDisk
        return userToken
    }

    fun saveWrapperAuth(host: ModuleHost, auth: String) {
        if (auth.isBlank()) return
        wrapperAuth = auth.trim()
        writeDisk(host, "apple_shared_wrapper_auth.txt", wrapperAuth)
    }

    fun clearWrapperAuth(host: ModuleHost) {
        wrapperAuth = ""
        runCatching { sharedFile(host, "apple_shared_wrapper_auth.txt").delete() }
    }

    fun loadWrapperAuth(host: ModuleHost): String {
        if (wrapperAuth.isNotBlank()) return wrapperAuth
        val fromDisk = readDisk(host, "apple_shared_wrapper_auth.txt")
        if (fromDisk.isNotBlank()) wrapperAuth = fromDisk
        return wrapperAuth
    }

    fun saveWrapperUrl(host: ModuleHost, url: String) {
        if (url.isBlank()) return
        wrapperUrl = url.trim().trimEnd('/')
        writeDisk(host, "apple_shared_wrapper_url.txt", wrapperUrl)
    }

    fun loadWrapperUrl(host: ModuleHost): String {
        if (wrapperUrl.isNotBlank()) return wrapperUrl
        val fromDisk = readDisk(host, "apple_shared_wrapper_url.txt")
        if (fromDisk.isNotBlank()) wrapperUrl = fromDisk
        return wrapperUrl
    }

    fun getDevToken(host: ModuleHost): String {
        if (devToken.isNotBlank()) return devToken
        // Fast path: fetch cached dev-token from Cloudflare Worker (avoids 5 MB JS bundle on phone)
        val workerJson = runCatching {
            host.http(HttpRequest(url = "${AppleMusicLosslessModule.DEFAULT_WRAPPER_URL}/dev-token")).text
        }.getOrNull()
        if (!workerJson.isNullOrBlank()) {
            val match = Regex(""""token"\s*:\s*"([^"]+)"""").find(workerJson)
            val t = match?.groupValues?.getOrNull(1)?.trim()
            if (!t.isNullOrBlank()) {
                devToken = t
                return t
            }
        }
        val html = runCatching {
            host.http(HttpRequest(url = "https://music.apple.com/us/browse")).text
        }.getOrNull() ?: return ""
        val scripts = Regex("""/assets/index(?:-legacy)?[~-][A-Za-z0-9_-]+\.js""")
            .findAll(html)
            .map { it.value }
            .distinct()
        val jwtRegex = Regex("""eyJ[A-Za-z0-9_-]+\.eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""")
        for (jsPath in scripts) {
            val js = runCatching {
                host.http(HttpRequest(url = "https://music.apple.com$jsPath")).text
            }.getOrNull() ?: continue
            val token = jwtRegex.find(js)?.value
            if (!token.isNullOrBlank()) {
                devToken = token
                return token
            }
        }
        return ""
    }
}
