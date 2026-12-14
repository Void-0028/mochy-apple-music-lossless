package com.mochyy.mochymusic.module.applemusiclossless

/**
 * Clone of [AppleMusicLosslessModule] without separate sign-in.
 * Shares authentication with the head [AppleMusicLosslessModule] via [AppleTokenBridge],
 * while keeping its own independent priority order and settings in Mochy Music.
 */
class AppleMusicCloneModule : AppleMusicLosslessModule(
    moduleId = "applemusic-clone",
    moduleName = "Apple Music Clone",
    isHead = false,
)
