"""What steam_api.json does not say: which pointer goes with which length.

Valve's json annotates about 60 of the ~330 pointer parameters. The rest are classified by rule in model.py
(a buffer followed by its size, a typed array followed by a count; `steamgen.py --dump-params` prints the
result) and corrected here, one entry per parameter the rules get wrong or cannot know. Each entry below was
checked against the method's declaration and comment in the SDK 1.60 headers.

COUNT[(flat function, parameter)] = C expression for the element count (a parameter name, an SDK constant or
a number), or None for "one object, not an array".
DIRECTION[(flat function, parameter)] = "in" | "out" | "inout" where the default (const = in, json out_* =
out, anything else = inout) costs a needless copy of a large buffer.
UNSUPPORTED[flat function] = reason: the shim exports it, logs once and returns zero.
SPECIAL[flat function] = why its marshalling is written by hand in src/ instead.
"""

COUNT = {
    # the count comes before the array
    ("SteamAPI_ISteamNetworkingSockets_GetConnectionRealTimeStatus", "pStatus"): None,
    ("SteamAPI_ISteamNetworkingSockets_GetConnectionRealTimeStatus", "pLanes"): "nLanes",
    ("SteamAPI_ISteamNetworkingSockets_ConfigureConnectionLanes", "pLanePriorities"): "nNumLanes",
    ("SteamAPI_ISteamNetworkingSockets_ConfigureConnectionLanes", "pLaneWeights"): "nNumLanes",
    ("SteamAPI_ISteamNetworkingSockets_GetCertificateRequest", "pBlob"): "pcbBlob",
    ("SteamAPI_ISteamNetworkingSockets_GetGameCoordinatorServerLogin", "pBlob"): "pcbSignedBlob",
    # the count's name does not look like one
    ("SteamAPI_ISteamNetworkingUtils_GetPOPList", "list"): "nListSz",
    # the json names a parameter that does not exist (punOutBufferSize)
    ("SteamAPI_ISteamInventory_DeserializeResult", "pBuffer"): "unBufferSize",
    # the json's count is the buffer's size in bytes, per the header comment
    ("SteamAPI_ISteamUserStats_GetGlobalStatHistoryInt64", "pData"): "cubData / sizeof(int64)",
    ("SteamAPI_ISteamUserStats_GetGlobalStatHistoryDouble", "pData"): "cubData / sizeof(double)",
    # an in6_addr: the inline body copies 16 bytes
    ("SteamAPI_SteamNetworkingIPAddr_SetIPv6", "ipv6"): "16",
}

DIRECTION = {
    ("SteamAPI_ISteamRemoteStorage_FileRead", "pvData"): "out",
    ("SteamAPI_ISteamRemoteStorage_FileReadAsyncComplete", "pvBuffer"): "out",
    ("SteamAPI_ISteamRemoteStorage_UGCRead", "pvData"): "out",
    ("SteamAPI_ISteamUser_GetAuthSessionTicket", "pTicket"): "out",
    ("SteamAPI_ISteamUser_GetEncryptedAppTicket", "pTicket"): "out",
    ("SteamAPI_ISteamGameServer_GetAuthSessionTicket", "pTicket"): "out",
    ("SteamAPI_ISteamUtils_GetImageRGBA", "pubDest"): "out",
    ("SteamAPI_ISteamUtils_GetAPICallResult", "pCallback"): "out",
    ("SteamAPI_ISteamHTTP_GetHTTPResponseBodyData", "pBodyDataBuffer"): "out",
    ("SteamAPI_ISteamHTTP_GetHTTPStreamingResponseBodyData", "pBodyDataBuffer"): "out",
    ("SteamAPI_ISteamNetworking_ReadP2PPacket", "pubDest"): "out",
    ("SteamAPI_ISteamUGC_GetSubscribedItems", "pvecPublishedFileID"): "out",
    ("SteamAPI_ISteamUserStats_GetDownloadedLeaderboardEntry", "pLeaderboardEntry"): "out",
    ("SteamAPI_ISteamUserStats_GetDownloadedLeaderboardEntry", "pDetails"): "out",
    ("SteamAPI_ISteamScreenshots_WriteScreenshot", "pubRGB"): "in",
    ("SteamAPI_ISteamUser_RequestEncryptedAppTicket", "pDataToInclude"): "in",
}

UNSUPPORTED = {
    "SteamAPI_ISteamClient_SetWarningMessageHook": "function pointer parameter pFunction",
    "SteamAPI_ISteamUtils_SetWarningMessageHook": "function pointer parameter pFunction",
    "SteamAPI_ISteamClient_Set_SteamAPI_CCheckCallbackRegisteredInProcess": "function pointer parameter func",
    "SteamAPI_ISteamNetworkingUtils_SetConfigValueStruct": "the config value may carry a pointer",
    "SteamAPI_ISteamNetworkingUtils_SetGlobalConfigValuePtr": "stores a pointer in the library",
    "SteamAPI_SteamNetworkingIdentity_GetGenericBytes": "returns a pointer into the caller's struct",
    "SteamAPI_SteamNetworkingIdentity_GetIPAddr": "returns a pointer into the caller's struct",
    "SteamAPI_SteamNetworkingIdentity_GetGenericString": "returns a pointer into the caller's struct",
    "SteamAPI_SteamNetworkingIdentity_GetPSNID": None,
}
UNSUPPORTED = {k: v for k, v in UNSUPPORTED.items() if v}

# Game-implemented callback objects: their flat functions call into an object in the game, never into Steam.
GAME_OBJECT_INTERFACES = {"ISteamMatchmakingServerListResponse", "ISteamMatchmakingPingResponse",
                          "ISteamMatchmakingPlayersResponse", "ISteamMatchmakingRulesResponse",
                          "ISteamNetworkingConnectionSignaling", "ISteamNetworkingSignalingRecvContext"}

SPECIAL = {
    "SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnConnection": "message objects are copied out and released on the proxy",
    "SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnPollGroup": "message objects are copied out and released on the proxy",
    "SteamAPI_ISteamNetworkingMessages_ReceiveMessagesOnChannel": "message objects are copied out and released on the proxy",
    "SteamAPI_SteamNetworkingMessage_t_Release": "frees the shim's own copy of a received message",
}


# ---- what the shim does itself, and why (docs/direct/steam-3.md) ---------------------------------------------

# Answered in the game process, never sent to Steam. Every entry is about a capability of THIS process (the one
# that has no Steam overlay, because the overlay hooks a process's renderer and the game's renderer is an
# Android process nothing can hook), not about the account: nothing here touches ownership, licences, DLC, tickets,
# auth, stats, achievements, cloud or rich presence. function -> (C++ value returned, or None for void; reason).
# Adding a line here is a deliberate act: tests/test_main.cpp keeps the same list and fails on a difference.
OVERLAY = "the Steam overlay cannot exist in this process (it hooks the game's own renderer, and the renderer is an Android process)"
LOCAL_ANSWERS = {
    "SteamAPI_ISteamUtils_IsOverlayEnabled": ("false", OVERLAY),
    "SteamAPI_ISteamUtils_BOverlayNeedsPresent": ("false", OVERLAY),
    "SteamAPI_ISteamUtils_SetOverlayNotificationPosition": (None, OVERLAY),
    "SteamAPI_ISteamUtils_SetOverlayNotificationInset": (None, OVERLAY),
    "SteamAPI_ISteamFriends_ActivateGameOverlay": (None, OVERLAY),
    "SteamAPI_ISteamFriends_ActivateGameOverlayToUser": (None, OVERLAY),
    "SteamAPI_ISteamFriends_ActivateGameOverlayToWebPage": (None, OVERLAY),
    "SteamAPI_ISteamFriends_ActivateGameOverlayToStore": (None, OVERLAY),
    "SteamAPI_ISteamFriends_ActivateGameOverlayInviteDialog": (None, OVERLAY),
    "SteamAPI_ISteamFriends_ActivateGameOverlayInviteDialogConnectString": (None, OVERLAY),
    "SteamAPI_ISteamFriends_ActivateGameOverlayRemotePlayTogetherInviteDialog": (None, OVERLAY),
    # the on-screen keyboards are drawn by the overlay of the process that asks
    "SteamAPI_ISteamUtils_ShowGamepadTextInput": ("false", "Steam's gamepad keyboard is an overlay panel of the calling process"),
    "SteamAPI_ISteamUtils_ShowFloatingGamepadTextInput": ("false", "Steam's floating keyboard is an overlay panel of the calling process"),
    "SteamAPI_ISteamUtils_DismissGamepadTextInput": ("false", "no Steam keyboard can be showing in this process"),
    "SteamAPI_ISteamUtils_DismissFloatingGamepadTextInput": ("false", "no Steam keyboard can be showing in this process"),
}

# Answered in the game process ONLY when a switch says so; by default they go to Steam like everything else
# (docs/direct/input-2.md). function -> (shim switch, C++ value returned, reason logged at the first local answer).
#   kSwitchInputNone: LANNER_STEAM_INPUT=none. Lanner's pad reaches the Direct game as an engine joypad, not through
#   Steam Input. The only controller the container's Steam can list is Lanner's own virtual one, which nothing feeds
#   while Direct runs; with it listed the game would poll that silent device ~27 times a frame through the socket and
#   stop reading the sticks and triggers of the pad that works.
SWITCHED_LOCAL = {
    "SteamAPI_ISteamInput_GetConnectedControllers": (
        "kSwitchInputNone", "0",
        "LANNER_STEAM_INPUT=none: this process takes its pad from the engine, not from Steam Input, so it reports no Steam Input controller"),
}

# Callbacks the shim does not hand to the game by default (src/shim_core.cpp, drop_callback; the suite keeps the same
# list). callback struct -> (environment switch that passes it on, reason).
#   GameOverlayActivated_t: Steam says "your overlay is open" about the proxy process, which has no window; the game then
#   ignores every controller and hotkey (lab 7). The overlay cannot exist in the game's own process (see LOCAL_ANSWERS).
DROPPED_CALLBACKS = {
    "GameOverlayActivated_t": ("LANNER_STEAM_OVERLAY_NOTICES=pass",
                               "Steam's overlay state is about the proxy process in the container; this process has no Steam overlay"),
}

# Calls whose answer cannot change for a while, kept in the shim (src/shim_core.cpp, cache_*). name -> slot.
# Why each is correct is in docs/direct/steam-3.md; the invalidation (new init, shutdown, lost proxy) is in the shim.
CACHED = {
    "SteamAPI_IsSteamRunning": "kCacheIsSteamRunning",
    "SteamAPI_GetHSteamPipe": "kCacheHSteamPipe",
}

# Paths. Steam answers with, and the game hands Steam, paths as the container sees them; the game process is an Android
# process that sees the same files under another prefix. The shim translates (src/paths.h).
#   PATH_IN: strings the game gives Steam that name a file or folder in the game's world: android -> container
#   PATH_OUT: buffers Steam fills with a path: container -> android (in place, truncated like Steam does if too long)
#   PATH_RET: functions returning a path: container -> android
# What is NOT here and why is in docs/direct/steam-3.md (remote-storage file names are names in Steam's cloud, not paths).
PATH_IN = {
    ("SteamAPI_ISteamInput_SetInputActionManifestFilePath", "pchInputActionManifestAbsolutePath"),
    ("SteamAPI_ISteamScreenshots_AddScreenshotToLibrary", "pchFilename"),
    ("SteamAPI_ISteamScreenshots_AddScreenshotToLibrary", "pchThumbnailFilename"),
    ("SteamAPI_ISteamScreenshots_AddVRScreenshotToLibrary", "pchFilename"),
    ("SteamAPI_ISteamScreenshots_AddVRScreenshotToLibrary", "pchVRFilename"),
    ("SteamAPI_ISteamRemoteStorage_UGCDownloadToLocation", "pchLocation"),
    ("SteamAPI_ISteamUGC_SetItemContent", "pszContentFolder"),
    ("SteamAPI_ISteamUGC_SetItemPreview", "pszPreviewFile"),
    ("SteamAPI_ISteamUGC_AddItemPreviewFile", "pszPreviewFile"),
    ("SteamAPI_ISteamUGC_UpdateItemPreviewFile", "pszPreviewFile"),
    ("SteamAPI_ISteamUGC_BInitWorkshopForGameServer", "pszFolder"),
}
PATH_OUT = {
    ("SteamAPI_ISteamUGC_GetItemInstallInfo", "pchFolder"),
    ("SteamAPI_ISteamApps_GetAppInstallDir", "pchFolder"),
    ("SteamAPI_ISteamUser_GetUserDataFolder", "pchBuffer"),
}
PATH_RET = {
    "SteamAPI_ISteamInput_GetGlyphPNGForActionOrigin",
    "SteamAPI_ISteamInput_GetGlyphSVGForActionOrigin",
    "SteamAPI_ISteamInput_GetGlyphForActionOrigin_Legacy",
    "SteamAPI_ISteamInput_GetGlyphForXboxOrigin",
    "SteamAPI_ISteamController_GetGlyphForActionOrigin",
    "SteamAPI_ISteamController_GetGlyphForXboxOrigin",
    "SteamAPI_GetSteamInstallPath",
}

# SDK skew: the library the proxy loads (1.65) takes arguments the game's SDK (1.60) does not have. The proxy passes
# them with the value that keeps the old meaning, so the library never reads an undefined register.
# function -> [(C type, name, C++ value, why)]
TRAILING_ARGS = {
    "SteamAPI_ISteamUGC_GetNumSubscribedItems": [("bool", "bIncludeLocallyDisabled", "false",
                                                  "false is the 1.65 header's default (items the user switched off in Steam are not listed), i.e. what a 1.65 build of the game gets unless it asks otherwise")],
    "SteamAPI_ISteamUGC_GetSubscribedItems": [("bool", "bIncludeLocallyDisabled", "false",
                                               "as GetNumSubscribedItems: the same list, counted the same way")],
}
