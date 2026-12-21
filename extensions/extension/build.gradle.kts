extension {
    name = "extensions/extension.mpe"
}

android {
    namespace = "app.lsm.extension"
}

dependencies {
    // Compile-only stubs for official MorpheApp/morphe-patches runtime classes.
    // Never bundled into extension.mpe so there are zero duplicate DEX classes.
    compileOnly(project(":morphe-stubs"))
}
