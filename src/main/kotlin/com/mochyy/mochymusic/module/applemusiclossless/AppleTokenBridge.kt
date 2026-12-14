package com.mochyy.mochymusic.module.applemusiclossless

import com.mochyy.mochymusic.module.ModuleHost
import java.io.File

internal object AppleTokenBridge {
    @Volatile
    var userToken: String = ""

    @Volatile
    var devToken: String = ""

    fun saveUserToken(host: ModuleHost, token: String) {
        if (token.isBlank()) return
        userToken = token.trim()
        runCatching {
            val file = File(host.folder.parentFile ?: host.folder, "apple_shared_user_token.txt")
            file.writeText(userToken)
        }
    }

    fun loadUserToken(host: ModuleHost): String {
        if (userToken.isNotBlank()) return userToken
        val fromDisk = runCatching {
            val file = File(host.folder.parentFile ?: host.folder, "apple_shared_user_token.txt")
            if (file.isFile) file.readText().trim() else ""
        }.getOrDefault("")
        if (fromDisk.isNotBlank()) userToken = fromDisk
        return userToken
    }
}
