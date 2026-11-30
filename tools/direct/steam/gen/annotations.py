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
