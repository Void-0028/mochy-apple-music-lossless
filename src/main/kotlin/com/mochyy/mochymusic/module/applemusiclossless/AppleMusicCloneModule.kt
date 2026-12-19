package com.mochyy.mochymusic.module.applemusiclossless

/**
 * Second instance of [AppleMusicLosslessModule] without separate sign-in.
 * Shares authentication with the head [AppleMusicLosslessModule] via [AppleTokenBridge],
 * while keeping its own independent priority order and settings in Mochy Music.
 */
class AppleMusicCloneModule : AppleMusicLosslessModule(
    moduleId = "applemusic-clone",
    moduleName = "Apple Music 2",
    isHead = false,
    iconUrl = "$ICON_BASE/apple-music-2.png",
)

/**
 * Third instance of [AppleMusicLosslessModule] without separate sign-in.
 * Shares authentication with the head [AppleMusicLosslessModule] via [AppleTokenBridge],
 * while keeping its own independent priority order and settings in Mochy Music.
 */
class AppleMusic3Module : AppleMusicLosslessModule(
    moduleId = "applemusic-3",
    moduleName = "Apple Music 3",
    isHead = false,
    iconUrl = "$ICON_BASE/apple-music-3.png",
)
