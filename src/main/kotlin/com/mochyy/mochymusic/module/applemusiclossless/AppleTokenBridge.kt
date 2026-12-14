package com.mochyy.mochymusic.module.applemusiclossless

internal object AppleTokenBridge {
    @Volatile
    var userToken: String = ""

    @Volatile
    var devToken: String = ""
}
