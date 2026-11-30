// Lanner Direct pre-init. GPLv3, ours; contains no game code.
//
// The .NET runtime looks for exactly this: a type named StartupHook, in no namespace, with a static parameterless
// Initialize(), in every assembly named by the STARTUP_HOOKS runtime property. Mono calls it at the end of runtime
// start-up (mono_runtime_run_startup_hooks), before the engine asks for any managed entry point.
internal static class StartupHook
{
    public static void Initialize()
    {
        Lanner.Direct.PreInit.Entry.Start();
    }
}
