/*
 * LOCAL BOOT TEST ONLY. NEVER SHIPS. NOT A STEAM STUB.
 *
 * Answers the few Steamworks entry points a game calls first exactly as Valve's library does on a machine where
 * the Steam client is not running: Steam is not running, initialisation fails. It never reports success, never
 * hands out an interface, a user, an app id, ownership, a ticket or DLC, so a game cannot get past its own
 * "Steam failed to initialise" handling with it. Every call is printed.
 *
 * Its only use: on a desktop where the real Steam client is running under the owner's account (so Valve's
 * library must not be loaded by a test), show that the Direct folder is where the runtime finds the Steamworks
 * library, and what the game does when Steam is absent. The real answer on the phone is squad D3's proxy shim in
 * front of Valve's own library and the real client. tools/direct/engine/compose.py never places this file by
 * itself; proof/run_local.sh passes it by hand, and nothing under app/ or any workflow artifact includes it.
 */
#include <stdbool.h>
#include <stdio.h>
#include <string.h>

#define SAY(name) fprintf(stderr, "[steam-absent test shim, never ships] %s -> Steam is not running\n", name)

__attribute__((visibility("default"))) bool SteamAPI_IsSteamRunning(void) {
	SAY("SteamAPI_IsSteamRunning");
	return false;
}

__attribute__((visibility("default"))) bool SteamAPI_Init(void) {
	SAY("SteamAPI_Init");
	return false;
}

__attribute__((visibility("default"))) bool SteamAPI_InitSafe(void) {
	SAY("SteamAPI_InitSafe");
	return false;
}

/* ESteamAPIInitResult: 2 = k_ESteamAPIInitResult_NoSteamClient. */
__attribute__((visibility("default"))) int SteamAPI_InitFlat(char *error_message) {
	SAY("SteamAPI_InitFlat");
	if (error_message) {
		strncpy(error_message, "No Steam client (Lanner Direct local boot test shim; never ships)", 1023);
		error_message[1023] = 0;
	}
	return 2;
}

__attribute__((visibility("default"))) int SteamInternal_SteamAPI_Init(const char *versions, char *error_message) {
	(void)versions;
	SAY("SteamInternal_SteamAPI_Init");
	if (error_message) {
		strncpy(error_message, "No Steam client (Lanner Direct local boot test shim; never ships)", 1023);
		error_message[1023] = 0;
	}
	return 2;
}

__attribute__((visibility("default"))) void SteamAPI_Shutdown(void) {
	SAY("SteamAPI_Shutdown");
}
