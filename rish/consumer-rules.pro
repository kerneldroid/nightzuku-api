# JNI_OnLoad resolves rikka/rish/RishHost and rikka/rish/RishTerminal by name at runtime.
-keep class rikka.rish.RishHost {
    native <methods>;
}

-keep class rikka.rish.RishTerminal {
    native <methods>;
}
