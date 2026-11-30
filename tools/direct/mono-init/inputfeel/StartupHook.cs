// Lanner Direct input buffer. GPLv3, ours; contains no game code.
//
// The runtime calls StartupHook.Initialize() for every assembly named in STARTUP_HOOKS (see ../preinit/StartupHook.cs).
// The host names this one only when the input-buffer switch is on. This class names BCL types only: Mono resolves a
// hook's types before the engine's assemblies are there.
internal static class StartupHook
{
    public static void Initialize()
    {
        Lanner.Direct.InputFeel.Entry.Start();
    }
}
